"""BookSync web server: library, book import, chapter/alignment/audio serving."""
from __future__ import annotations

import json
import re
import shutil
import time
import uuid
from contextlib import asynccontextmanager
from pathlib import Path

import hashlib
import io
import os
import secrets
import socket
import zipfile

from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile
from fastapi.responses import FileResponse, JSONResponse, Response
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from . import books, shelf, transcribe
from .transcribe import read_meta, update_meta, write_json

ROOT = Path(__file__).resolve().parent.parent
LIBRARY = ROOT / "library"
STATIC = Path(__file__).resolve().parent / "static"
AUDIO_EXT = {".mp3", ".m4a", ".m4b", ".aac", ".ogg", ".opus", ".flac", ".wav", ".mp4"}
BOOK_EXT = {".epub", ".txt"}
AUDIO_MIME = {".m4b": "audio/mp4", ".m4a": "audio/mp4", ".mp4": "audio/mp4", ".mp3": "audio/mpeg",
              ".aac": "audio/aac", ".ogg": "audio/ogg", ".opus": "audio/ogg", ".flac": "audio/flac",
              ".wav": "audio/wav"}

LIBRARY.mkdir(exist_ok=True)

# Phones on the Wi-Fi must send this pairing code; the PC's own browser doesn't need it.
KEY_FILE = LIBRARY / "pairing-code.txt"
if not KEY_FILE.exists():
    KEY_FILE.write_text("".join(secrets.choice("ABCDEFGHJKLMNPQRSTUVWXYZ23456789") for _ in range(8)))
PAIRING_CODE = KEY_FILE.read_text().strip()


def _natural_key(name: str):
    return [int(p) if p.isdigit() else p.lower() for p in re.split(r"(\d+)", name)]


def _book_dir(book_id: str) -> Path:
    if not re.fullmatch(r"[a-f0-9]{12}", book_id):
        raise HTTPException(404)
    d = LIBRARY / book_id
    if not (d / "meta.json").exists():
        raise HTTPException(404)
    return d


def _meta(book_id: str) -> dict:
    return read_meta(_book_dir(book_id) / "meta.json")


def _audio_info(path: Path) -> dict:
    """Duration plus the tags audiobook files usually carry (title/author/narrator)."""
    import av
    with av.open(str(path)) as c:
        if c.duration:
            duration = c.duration / 1_000_000
        else:
            s = c.streams.audio[0]
            duration = float(s.duration * s.time_base) if s.duration else 0.0
        tags = {k.lower(): str(v).strip() for k, v in (c.metadata or {}).items() if str(v).strip()}
    return {"duration": duration, "tags": tags}


def _clean_narrator(value: str) -> str:
    return re.sub(r"^\s*(?:narrated|read|performed)\s+by[:\s]+", "", value or "", flags=re.I).strip()


def _track_number(tags: dict) -> tuple[int, int] | None:
    """(disc, track) from tags like track="18/19", disc="1/2"; None if the file has no track number."""
    m = re.match(r"\s*(\d+)", tags.get("track", ""))
    if not m:
        return None
    d = re.match(r"\s*(\d+)", tags.get("disc", ""))
    return (int(d.group(1)) if d else 1, int(m.group(1)))


def _narrator_from_tags(tags: dict, author: str) -> str:
    for key in ("narrator", "narrated_by", "performer", "composer", "reader"):
        if tags.get(key):
            return _clean_narrator(tags[key])
    for key in ("comment", "description", "synopsis"):
        m = re.search(r"(?:narrated|read|performed)\s+by[:\s]+([^.;,\r\n]{3,60})", tags.get(key, ""), re.I)
        if m:
            return m.group(1).strip()
    for key in ("album_artist", "artist"):
        v = tags.get(key, "")
        if v and author and v.lower() != author.lower() and author.lower() not in v.lower():
            return v
    return ""


@asynccontextmanager
async def lifespan(_app):
    _startup()
    yield


def _startup():
    transcribe.start_worker(LIBRARY, on_change=lambda: None)
    shelf.start(LIBRARY, shelf.Hooks(add_from_disk, attach_text, attach_audio, _known_books),
                lambda p: _audio_info(p)["tags"], log=lambda m: print(m, flush=True))
    for d in sorted(LIBRARY.iterdir()):
        mp = d / "meta.json"
        if not mp.exists():
            continue
        try:
            _upgrade_book(d)
        except Exception as e:  # never let one odd book stop the server starting
            print(f"Could not upgrade {d.name}: {e}", flush=True)
        # resume anything unfinished, and retry anything that failed (finished tracks are kept)
        now = read_meta(mp)
        if now.get("narrator") and _clean_narrator(now["narrator"]) != now["narrator"]:
            update_meta(mp, narrator=_clean_narrator(now["narrator"]))
        if now.get("status") in ("queued", "transcribing", "aligning", "error") and not now.get("audio_released"):
            update_meta(mp, status="queued", message="Waiting to transcribe…")
            transcribe.enqueue(d.name)


def _known_books() -> list[dict]:
    """Every book in the library with its title keys and which halves it has, for the folder watch."""
    out = []
    for d in LIBRARY.iterdir():
        mp = d / "meta.json"
        if mp.exists():
            try:
                m = read_meta(mp)
                out.append({"id": m["id"], "keys": shelf.title_keys(m.get("title", "")),
                            "has_text": m.get("word_count", 0) > 0, "has_audio": bool(m.get("tracks"))})
            except Exception:
                pass
    return out


def _identical_audio(d: Path, tracks: list[dict]) -> list[dict]:
    """Tracks whose audio file is byte-for-byte the same as an earlier track's.

    A chapter that is in the folder twice would play twice, and it breaks the sync for
    that chapter because none of its sentences is unique in the audio any more.
    """
    import hashlib

    by_size: dict[int, list[dict]] = {}
    for t in tracks:
        p = d / "audio" / t["file"]
        if p.exists():
            by_size.setdefault(p.stat().st_size, []).append(t)
    dupes = []
    for group in by_size.values():
        if len(group) < 2:
            continue
        seen = set()
        for t in group:
            h = hashlib.sha1()
            with (d / "audio" / t["file"]).open("rb") as f:
                while chunk := f.read(1 << 20):
                    h.update(chunk)
            if h.digest() in seen:
                dupes.append(t)
            seen.add(h.digest())
    return dupes


def _upgrade_book(d: Path) -> None:
    """Bring a book imported by an older version up to date, and repair known import mistakes."""
    mp = d / "meta.json"
    m = read_meta(mp)
    changes: dict = {}
    tracks = m["tracks"]

    # 1. the same audio file stored twice (old import form sent "files" and "folder" together)
    seen, kept, dropped = set(), [], []
    for t in tracks:
        p = d / "audio" / t["file"]
        key = (t.get("source_name") or t["name"], t.get("size") or (p.stat().st_size if p.exists() else -1))
        (dropped if key in seen else kept).append(t)
        seen.add(key)
    for t in _identical_audio(d, kept):  # the same recording under two names ("R(10).mp3", "R(11).mp3")
        kept.remove(t)
        dropped.append(t)
    if dropped:
        for t in dropped:
            (d / "audio" / t["file"]).unlink(missing_ok=True)
            transcribe.transcript_path(d, t).unlink(missing_ok=True)
        (d / "alignment.json").unlink(missing_ok=True)
        tracks = kept
        changes.update(tracks=tracks, duration=sum(t["duration"] for t in tracks), coverage=0.0)
        if m.get("status") == "ready":
            changes["status"] = "queued"
        print(f"[{m['title'][:30]}] removed {len(dropped)} duplicate audio file(s)", flush=True)

    # 2. fields newer versions rely on
    if any("size" not in t or "source_name" not in t for t in tracks):
        for t in tracks:
            p = d / "audio" / t["file"]
            t.setdefault("size", p.stat().st_size if p.exists() else 0)
            t.setdefault("source_name", t["name"] + Path(t["file"]).suffix)
        changes["tracks"] = tracks
    if "narrator" not in m and tracks and (d / "audio" / tracks[0]["file"]).exists():
        tags = _audio_info(d / "audio" / tracks[0]["file"])["tags"]
        changes["narrator"] = _narrator_from_tags(tags, m.get("author", ""))
    if "toc" not in m or "cover" not in m:
        src = next(iter(d.glob("source.*")), None)
        if src:
            parsed = books.parse_book(src, d / "res", f"/api/books/{d.name}/res")
            if len(parsed["words"]) == m["word_count"]:  # same text as before: safe to reuse its contents list
                changes["toc"] = parsed["toc"]
                changes["cover"] = parsed["meta"].get("cover", "")
            else:
                changes.setdefault("cover", "")
    if changes:
        update_meta(mp, **changes)


app = FastAPI(title="BookSync", lifespan=lifespan)


@app.middleware("http")
async def require_pairing_code(request: Request, call_next):
    client = request.client.host if request.client else ""
    path = request.url.path
    if client not in ("127.0.0.1", "::1") and path.startswith("/api/") and path != "/api/login":
        given = (request.headers.get("x-booksync-code") or request.query_params.get("code")
                 or request.cookies.get(CODE_COOKIE) or "")
        if not _code_ok(given):
            return JSONResponse({"detail": "Wrong or missing pairing code"}, status_code=401)
    return await call_next(request)


CODE_COOKIE = "booksync_code"


def _code_ok(given: str) -> bool:
    return secrets.compare_digest(given.strip().upper().encode(), PAIRING_CODE.encode())


class Login(BaseModel):
    code: str


@app.post("/api/login")
def login(body: Login):
    """Browsers on other devices (phone, laptop) enter the pairing code once; a cookie remembers it."""
    if not _code_ok(body.code):
        time.sleep(1)  # slow down guessing
        raise HTTPException(401, "Wrong pairing code")
    resp = JSONResponse({"ok": True})
    resp.set_cookie(CODE_COOKIE, PAIRING_CODE, max_age=365 * 24 * 3600, httponly=True, samesite="strict")
    return resp


def _lan_addresses() -> list[str]:
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))  # no packet is sent; just picks the LAN interface
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    return sorted(ip for ip in ips if not ip.startswith(("127.", "169.254.")))


@app.get("/api/pairing")
def pairing(request: Request):
    if request.client and request.client.host not in ("127.0.0.1", "::1"):
        raise HTTPException(403)
    port = request.url.port or 8765
    return {"code": PAIRING_CODE, "urls": [f"http://{ip}:{port}" for ip in _lan_addresses()]}


# ----------------------------------------------------------------------------- the phone app
# The BookSync.apk lying beside the program is handed to phones, which update themselves from it
# when it is newer than what they run. To update the phones, put a newer BookSync.apk there.
APK = ROOT / "BookSync.apk"
_apk_seen: dict = {}


def _apk_info() -> dict | None:
    try:
        st = APK.stat()
    except OSError:
        return None
    key = (st.st_mtime_ns, st.st_size)
    if _apk_seen.get("key") != key:  # read it once, and again only when the file has changed
        h = hashlib.sha256()
        with APK.open("rb") as f:
            for block in iter(lambda: f.read(1 << 20), b""):
                h.update(block)
        _apk_seen.update(key=key, info={"size": st.st_size, "sha256": h.hexdigest()})
    return _apk_seen["info"]


@app.get("/api/app")
def phone_app():
    """Which phone app this computer holds: its size and checksum. The phone decides whether it is newer."""
    info = _apk_info()
    if not info:
        raise HTTPException(404, "There is no BookSync.apk beside the program")
    return info


@app.get("/api/app/apk")
def phone_app_file():
    if not APK.is_file():
        raise HTTPException(404, "There is no BookSync.apk beside the program")
    return FileResponse(APK, media_type="application/vnd.android.package-archive", filename="BookSync.apk",
                        headers={"Cache-Control": "no-store"})


@app.get("/api/books/{book_id}/bundle")
def bundle(book_id: str):
    """Everything the phone needs except the audio: meta, chapters, images, sync data."""
    d = _book_dir(book_id)
    meta = _meta(book_id)
    prefix = f"/api/books/{book_id}/res/"
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("meta.json", json.dumps(meta, ensure_ascii=False))
        for p in sorted((d / "chapters").glob("*.html")):
            z.writestr(f"chapters/{p.name}", p.read_text("utf-8").replace(prefix, "res/"))
        if (d / "alignment.json").exists():
            z.write(d / "alignment.json", "alignment.json")
        for p in sorted((d / "res").glob("*")) if (d / "res").exists() else []:
            z.write(p, f"res/{p.name}")
    return Response(buf.getvalue(), media_type="application/zip")


# ----------------------------------------------------------------------------- API
@app.get("/api/books")
def list_books():
    out = []
    for d in LIBRARY.iterdir():
        mp = d / "meta.json"
        if mp.exists():
            m = read_meta(mp)
            if (m.get("title") and not books.real(m["title"])) or (m.get("author") and not books.real(m["author"])):
                try:  # stored under a converter's stand-in ("Unknown"): name it properly, once
                    m = _name_properly(d, m)
                except Exception:
                    pass
            if "series" not in m:  # a book from before series were read: look once, and remember
                src = next(iter(sorted(d.glob("source.*"))), None)
                try:
                    m = update_meta(mp, **_series(src, m.get("title", "")))
                except Exception:
                    pass
            m.pop("tracks", None)
            m.pop("toc", None)
            out.append(m)
    out.sort(key=lambda m: m.get("opened_at") or m.get("created_at", 0), reverse=True)
    return out


def _audio_tracks(d: Path, placed: list[tuple[str, str]]) -> tuple[list[dict], dict]:
    """Track records for audio files already in d/audio, in playing order, plus the first file's tags.

    placed: (stored file name, original file name) for each file, in file-name order.
    """
    tracks, first_tags = [], {}
    for name, original in placed:
        p = d / "audio" / name
        info = _audio_info(p)
        first_tags = first_tags or info["tags"]
        tracks.append({"file": name, "name": Path(original).stem, "source_name": Path(original).name,
                       "size": p.stat().st_size, "tag_order": _track_number(info["tags"]),
                       "duration": info["duration"], "title_tag": info["tags"].get("title", "")})
    # Track-number tags beat file names ("R(1).mp3" can be chapter 18). The spoken-content
    # check after transcription still has the final say.
    for t in _identical_audio(d, tracks):  # same recording present under two file names
        (d / "audio" / t["file"]).unlink()
        tracks.remove(t)
    orders = [t.pop("tag_order") for t in tracks]
    if tracks and all(o is not None for o in orders) and len(set(map(tuple, orders))) == len(orders):
        tracks = [t for _, t in sorted(zip(orders, tracks), key=lambda x: x[0])]
    return tracks, first_tags


def _text_parts(book_id: str, d: Path, src: Path, name: str = "") -> dict:
    """Turn the ebook at src into reader pages and a word list in d. Returns what was parsed.
    `name` is what the file was called before it was copied here: a book that doesn't say its own
    title (or says "Unknown") is named from its title page or from that."""
    parsed = books.parse_book(src, d / "res", f"/api/books/{book_id}/res")
    if not parsed["words"]:
        raise HTTPException(400, "No text found in that ebook (is it DRM-protected or image-only?)")
    pmeta = parsed["meta"]
    if src.suffix.lower() != ".epub" and name:  # a text file has no title of its own, and src is our copy of it
        pmeta["title"] = books.clean_name(name)
    pmeta["title"] = books.real(pmeta.get("title")) or books.title_from_pages(parsed["chapters"], name)
    pmeta["author"] = books.real(pmeta.get("author")) or books.author_from_pages(parsed["chapters"])
    shutil.rmtree(d / "chapters", ignore_errors=True)
    (d / "chapters").mkdir()
    chapters = []
    for i, ch in enumerate(parsed["chapters"]):
        (d / "chapters" / f"{i:04d}.html").write_text(ch["html"], "utf-8")
        chapters.append({k: ch[k] for k in ("title", "start", "end")})
    write_json(d / "words.json", parsed["words"])
    parsed["chapter_list"] = chapters
    return parsed


def _name_properly(d: Path, m: dict) -> dict:
    """Replace a stand-in title or author ("Unknown") with the book's title page or file name."""
    pages = [{"html": p.read_text("utf-8")} for p in sorted((d / "chapters").glob("*.html"))[:8]]
    changes = {}
    if not books.real(m.get("title")):
        name = Path((m.get("shelf") or {}).get("ebook") or "").stem
        changes["title"] = books.title_from_pages(pages, name) or "Untitled"
        changes.update(_series(next(iter(sorted(d.glob("source.*"))), None), changes["title"]))
    if not books.real(m.get("author")):
        changes["author"] = books.author_from_pages(pages)
    return update_meta(d / "meta.json", **changes)


def _series(src: Path | None, title: str) -> dict:
    """The book's series and its place in it, for the phone to file it by ("" when it names none)."""
    name, index = books.series_of(src, title)
    return {"series": name, "series_index": index}


def _state_for(has_text: bool, has_audio: bool) -> dict:
    """A book with both halves waits to be transcribed; with one it is as ready as it can be."""
    if has_text and has_audio:
        return {"status": "queued", "progress": 0.0, "coverage": 0.0, "message": "Waiting to transcribe…"}
    return {"status": "ready", "progress": 1.0, "coverage": 0.0,
            "message": "Text only: no audiobook yet." if has_text else "Audio only: no ebook yet."}


def _build_book(book_id: str, d: Path, src: Path | None, placed: list[tuple[str, str]], title: str = "",
                narrator: str = "", fallback: str = "", extra: dict | None = None) -> bool:
    """Turn files that are in place (the ebook at src, audio in d/audio) into a library book.

    Either half may be missing: src None is an audiobook with no text yet, an empty `placed` is a
    text with no audiobook yet. Returns True when the book has both and is to be transcribed.
    """
    tracks, first_tags = _audio_tracks(d, placed)
    if src is not None:
        parsed = _text_parts(book_id, d, src, fallback)
        pmeta, chapters, words, toc = parsed["meta"], parsed["chapter_list"], len(parsed["words"]), parsed.get("toc", [])
    else:
        if not tracks:
            raise HTTPException(400, "Nothing to add: neither an ebook nor audio.")
        pmeta, chapters, words, toc = {"title": "", "author": "", "language": "", "cover": ""}, [], 0, []
        write_json(d / "words.json", [])
    author = pmeta["author"] or first_tags.get("artist", "") or first_tags.get("album_artist", "")
    meta = {
        "id": book_id,
        "title": title.strip() or pmeta["title"] or first_tags.get("album", "") or books.clean_name(fallback) or "Untitled",
        "author": author,
        "narrator": narrator.strip() or _narrator_from_tags(first_tags, author),
        "cover": pmeta.get("cover", ""),
        "language": pmeta["language"],
        **_series(src, pmeta.get("title", "") or title),
        "word_count": words,
        "chapters": chapters,
        "toc": toc,
        "tracks": tracks,
        "duration": sum(t["duration"] for t in tracks),
        **_state_for(words > 0, bool(tracks)),
        "created_at": time.time(),
        "position": {"word": 0, "time": 0.0, "source": "text", "at": time.time()},
    }
    meta.update(extra or {})
    write_json(d / "meta.json", meta)
    return words > 0 and bool(tracks)


@app.post("/api/books")
def import_book(ebook: UploadFile = File(...), audio: list[UploadFile] = File(default=[]),
                title: str = Form(""), narrator: str = Form("")):
    ext = Path(ebook.filename or "").suffix.lower()
    if ext not in BOOK_EXT:
        raise HTTPException(400, f"Ebook must be one of: {', '.join(sorted(BOOK_EXT))}")
    audio = [a for a in audio if Path(a.filename or "").suffix.lower() in AUDIO_EXT]
    seen, unique = set(), []
    for a in audio:  # the same file picked twice (files + folder picker) must not become two tracks
        key = (Path(a.filename).name, a.size)
        if key not in seen:
            seen.add(key)
            unique.append(a)
    audio = unique  # may be empty: a text-only book (the audiobook can be added later)

    book_id = uuid.uuid4().hex[:12]
    d = LIBRARY / book_id
    (d / "audio").mkdir(parents=True)
    try:
        src = d / f"source{ext}"
        with src.open("wb") as f:
            shutil.copyfileobj(ebook.file, f, 1 << 20)
        placed = []
        for i, a in enumerate(sorted(audio, key=lambda a: _natural_key(a.filename or ""))):
            name = f"{i:03d}{Path(a.filename).suffix.lower()}"
            with (d / "audio" / name).open("wb") as f:
                shutil.copyfileobj(a.file, f, 1 << 20)
            placed.append((name, a.filename))
        both = _build_book(book_id, d, src, placed, title, narrator, fallback=Path(ebook.filename).stem)
    except Exception:
        shutil.rmtree(d, ignore_errors=True)
        raise
    if both:
        transcribe.enqueue(book_id)
    return {"id": book_id}


def _link_audio(d: Path, audio: list[Path]) -> list[tuple[str, str]]:
    """Put audio files that live elsewhere on this machine into d/audio as links (no second copy)."""
    (d / "audio").mkdir(parents=True, exist_ok=True)
    start = len(list((d / "audio").iterdir()))
    placed = []
    for i, a in enumerate(sorted(audio, key=lambda a: _natural_key(a.name)), start):
        name = f"{i:03d}{a.suffix.lower()}"
        target = d / "audio" / name
        try:
            os.symlink(a.resolve(), target)
        except OSError:  # no links here (Windows without the privilege): fall back to a copy
            shutil.copyfile(a, target)
        placed.append((name, a.name))
    return placed


def add_from_disk(ebook: Path | None, audio: list[Path], origin: dict) -> str:
    """A book whose files are already on this machine (see shelf.py): an ebook, an audiobook, or
    both. The audio is used where it is, through links: the library holds no second copy."""
    book_id = uuid.uuid4().hex[:12]
    d = LIBRARY / book_id
    (d / "audio").mkdir(parents=True)
    try:
        src = None
        if ebook is not None:
            src = d / f"source{ebook.suffix.lower()}"
            shutil.copyfile(ebook, src)
        placed = _link_audio(d, audio)
        name = ebook.stem if ebook is not None else (audio[0].parent.name if len(audio) > 1 else audio[0].stem)
        both = _build_book(book_id, d, src, placed, fallback=re.sub(r"\s*\(\d{4}\)\s*$", "", name.split(" - ")[0]),
                           extra={"origin": "shelf", "shelf": origin})
    except Exception:
        shutil.rmtree(d, ignore_errors=True)
        raise
    if both:
        transcribe.enqueue(book_id)
    return book_id


def attach_audio(book_id: str, audio: list[Path]) -> None:
    """The audiobook for a book that so far only had its text has turned up."""
    d = _book_dir(book_id)
    m = read_meta(d / "meta.json")
    tracks, first_tags = _audio_tracks(d, _link_audio(d, audio))
    shelf_info = {**m.get("shelf", {}), "audio": [str(f) for f in audio]}
    update_meta(d / "meta.json", tracks=tracks, duration=sum(t["duration"] for t in tracks), audio_released=False,
                narrator=m.get("narrator") or _narrator_from_tags(first_tags, m.get("author", "")),
                shelf=shelf_info, **_state_for(m.get("word_count", 0) > 0, bool(tracks)))
    if m.get("word_count", 0) > 0 and tracks:
        transcribe.enqueue(book_id)


def attach_text(book_id: str, ebook: Path) -> None:
    """The ebook for a book that so far only had its audio has turned up."""
    d = _book_dir(book_id)
    m = read_meta(d / "meta.json")
    src = d / f"source{ebook.suffix.lower()}"
    shutil.copyfile(ebook, src)
    try:
        parsed = _text_parts(book_id, d, src, ebook.stem)
    except Exception:
        src.unlink(missing_ok=True)
        raise
    (d / "alignment.json").unlink(missing_ok=True)
    shelf_info = {**m.get("shelf", {}), "ebook": str(ebook)}
    update_meta(d / "meta.json", title=parsed["meta"]["title"] or m.get("title", ""),
                author=parsed["meta"]["author"] or m.get("author", ""), cover=parsed["meta"].get("cover", ""),
                language=parsed["meta"]["language"], word_count=len(parsed["words"]), chapters=parsed["chapter_list"],
                toc=parsed.get("toc", []), shelf=shelf_info, **_series(src, parsed["meta"]["title"] or m.get("title", "")),
                **_state_for(True, bool(m.get("tracks"))))
    if m.get("tracks"):
        transcribe.enqueue(book_id)


@app.get("/api/shelf")
def shelf_status():
    """What the folder watch has found: added, still waiting for its other half, or refused."""
    return shelf.status()


@app.get("/api/books/{book_id}")
def get_book(book_id: str):
    m = _meta(book_id)
    m["model"] = transcribe.model_description()
    return m


@app.get("/api/books/{book_id}/chapters/{n}")
def get_chapter(book_id: str, n: int):
    p = _book_dir(book_id) / "chapters" / f"{n:04d}.html"
    if not p.exists():
        raise HTTPException(404)
    return FileResponse(p, media_type="text/html; charset=utf-8")


@app.get("/api/books/{book_id}/alignment")
def get_alignment(book_id: str):
    p = _book_dir(book_id) / "alignment.json"
    if not p.exists():
        return JSONResponse({"times": [], "coverage": 0, "first": None, "last": None})
    return FileResponse(p, media_type="application/json", headers={"Cache-Control": "no-cache"})


@app.get("/api/books/{book_id}/audio/{n}")
def get_audio(book_id: str, n: int):
    m = _meta(book_id)
    if not 0 <= n < len(m["tracks"]):
        raise HTTPException(404)
    p = _book_dir(book_id) / "audio" / m["tracks"][n]["file"]
    if not p.exists():
        raise HTTPException(410, "This book's audio was handed over to your phone and is no longer on the PC.")
    return FileResponse(p, media_type=AUDIO_MIME.get(p.suffix, "application/octet-stream"))


@app.get("/api/books/{book_id}/audiofile/{name}")
def get_audio_by_name(book_id: str, name: str):
    """Audio by stored file name: stays correct when the track order is changed after import."""
    m = _meta(book_id)
    if name not in {t["file"] for t in m["tracks"]}:
        raise HTTPException(404)
    p = _book_dir(book_id) / "audio" / name
    if not p.exists():
        raise HTTPException(410, "This book's audio was handed over to your phone and is no longer on the PC.")
    return FileResponse(p, media_type=AUDIO_MIME.get(p.suffix, "application/octet-stream"))


class Release(BaseModel):
    files: dict[str, int]  # track file name -> size in bytes, as held by the phone


@app.post("/api/books/{book_id}/release")
def release_audio(book_id: str, body: Release):
    """The phone has every audio file: the PC drops its copy and keeps only the small sync data."""
    d = _book_dir(book_id)
    m = _meta(book_id)
    if m.get("status") != "ready":
        raise HTTPException(409, "Still transcribing: the PC needs the audio until that is done.")
    if m.get("origin") == "shelf":  # links to files that live on this machine anyway: nothing to free
        raise HTTPException(409, "This book's audio stays in the server's own folders; there is no copy to remove.")
    for t in m["tracks"]:
        p = d / "audio" / t["file"]
        if p.exists() and body.files.get(t["file"]) != p.stat().st_size:
            raise HTTPException(409, f"The phone's copy of {t['file']} doesn't match, so nothing was removed.")
    freed = 0
    for t in m["tracks"]:
        p = d / "audio" / t["file"]
        if p.exists():
            freed += p.stat().st_size
            p.unlink()
    update_meta(d / "meta.json", audio_released=True)
    return {"ok": True, "freed": freed}


@app.get("/api/books/{book_id}/res/{name}")
def get_res(book_id: str, name: str):
    if not re.fullmatch(r"[\w.\-]+", name):
        raise HTTPException(404)
    p = _book_dir(book_id) / "res" / name
    if not p.exists():
        raise HTTPException(404)
    return FileResponse(p)


class Position(BaseModel):
    word: int
    time: float
    source: str  # "text" or "audio": which one moved last


@app.put("/api/books/{book_id}/position")
def save_position(book_id: str, pos: Position):
    d = _book_dir(book_id)
    update_meta(d / "meta.json", position={**pos.model_dump(), "at": time.time()}, opened_at=time.time())
    return {"ok": True}


@app.post("/api/books/{book_id}/retranscribe")
def retranscribe(book_id: str):
    d = _book_dir(book_id)
    for p in d.glob("transcript_*.json"):
        p.unlink()
    update_meta(d / "meta.json", status="queued", progress=0.0, message="Waiting to transcribe…")
    transcribe.enqueue(book_id)
    return {"ok": True}


@app.delete("/api/books/{book_id}")
def delete_book(book_id: str):
    shutil.rmtree(_book_dir(book_id))
    return {"ok": True}


# ----------------------------------------------------------------------------- PC worker
# Only used when this server runs with BOOKSYNC_TRANSCRIBE=pc (see transcribe.REMOTE): the PC
# with the graphics card asks for the next audio file, downloads it with /audiofile/, and posts
# the transcript back. It sends the pairing code like the phone does.
_claims: dict[tuple[str, str], float] = {}
CLAIM_SECONDS = 180  # a worker that stops reporting (PC asleep or off) loses the file after this long


def _worker_track(book_id: str, file: str) -> tuple[Path, dict, int]:
    if not transcribe.REMOTE:
        raise HTTPException(409, "This server transcribes by itself.")
    d = _book_dir(book_id)
    m = read_meta(d / "meta.json")
    for i, t in enumerate(m["tracks"]):
        if t["file"] == file:
            return d, m, i
    raise HTTPException(404, "That audio file is no longer part of the book.")


def _done_seconds(d: Path, m: dict) -> float:
    return sum(t["duration"] for t in m["tracks"] if transcribe.transcript_path(d, t).exists())


@app.get("/api/worker/job")
def worker_job():
    """The next audio file that needs transcribing, or 204 when there is nothing to do."""
    if not transcribe.REMOTE:
        raise HTTPException(409, "This server transcribes by itself.")
    waiting = []
    for d in LIBRARY.iterdir():
        mp = d / "meta.json"
        if not mp.exists():
            continue
        m = read_meta(mp)
        if m.get("status") in ("queued", "transcribing") and not m.get("audio_released"):
            waiting.append((0 if m["status"] == "transcribing" else 1, m.get("created_at", 0), d.name, d, m))
    now = time.time()
    for _, _, _, d, m in sorted(waiting, key=lambda w: w[:3]):
        for i, t in enumerate(m["tracks"]):
            if transcribe.transcript_path(d, t).exists() or not (d / "audio" / t["file"]).exists():
                continue
            if now - _claims.get((d.name, t["file"]), 0) < CLAIM_SECONDS:
                continue
            _claims[(d.name, t["file"])] = now
            return {"book": d.name, "title": m["title"], "language": m.get("language", ""), "file": t["file"],
                    "index": i, "count": len(m["tracks"]), "duration": t["duration"], "size": t.get("size", 0)}
    return Response(status_code=204)


class WorkerProgress(BaseModel):
    book: str
    file: str
    seconds: float
    model: str = ""


@app.post("/api/worker/progress")
def worker_progress(body: WorkerProgress):
    d, m, i = _worker_track(body.book, body.file)
    _claims[(body.book, body.file)] = time.time()
    if body.model:
        transcribe.set_model_description(body.model)
    track = m["tracks"][i]
    total = sum(t["duration"] for t in m["tracks"]) or 1.0
    update_meta(d / "meta.json", status="transcribing",
                progress=round((_done_seconds(d, m) + min(body.seconds, track["duration"])) / total, 4),
                message=f"Transcribing track {i + 1}/{len(m['tracks'])} on your PC"
                        + (f" ({body.model})" if body.model else ""))
    return {"ok": True}


class WorkerTranscript(BaseModel):
    book: str
    file: str
    words: list[tuple[str, float, float]]  # [word, start, end] in seconds from the start of the file
    model: str = ""


@app.post("/api/worker/transcript")
def worker_transcript(body: WorkerTranscript):
    d, m, i = _worker_track(body.book, body.file)
    if body.model:
        transcribe.set_model_description(body.model)
    write_json(transcribe.transcript_path(d, m["tracks"][i]), [list(w) for w in body.words])
    _claims.pop((body.book, body.file), None)
    total = sum(t["duration"] for t in m["tracks"]) or 1.0
    left = sum(1 for t in m["tracks"] if not transcribe.transcript_path(d, t).exists())
    update_meta(d / "meta.json", progress=round(_done_seconds(d, m) / total, 4),
                message=transcribe.WAITING_FOR_PC if left else "Aligning transcript to text…")
    return {"ok": True, "left": left}


class WorkerFailed(BaseModel):
    book: str
    file: str
    reason: str = ""


@app.post("/api/worker/failed")
def worker_failed(body: WorkerFailed):
    """The PC tried this file several times and cannot transcribe it: stop offering it.

    The book stays usable (text and audio, unsynced) and is tried again when the server restarts.
    """
    d, m, i = _worker_track(body.book, body.file)
    _claims.pop((body.book, body.file), None)
    update_meta(d / "meta.json", status="error",
                message=f"Your PC could not transcribe {body.file}: {body.reason[:300] or 'unknown error'}")
    print(f"[{m['title'][:30]}] the PC gave up on {body.file}: {body.reason[:300]}", flush=True)
    return {"ok": True}


app.mount("/", StaticFiles(directory=STATIC, html=True), name="static")

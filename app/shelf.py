"""Books that turn up in folders on this machine join the library by themselves.

Set BOOKSYNC_SHELF_BOOKS and BOOKSYNC_SHELF_AUDIO to the folders where ebooks and audiobooks are
filed (by hand, or by a book manager). Every couple of minutes the folders are looked through;
an ebook and an audiobook with the same title are added as one book and queued for transcribing,
exactly as if the phone had sent them. The files are used where they are: nothing is copied or
moved, and nothing in those folders is ever changed or deleted.

A book goes in with whatever is there: both halves together when both are, or just the ebook
(to read) or just the audiobook (to listen to) once it has waited five minutes for the other.
When the missing half turns up later it is attached to the same book, which is then transcribed
and synced. The phone app fetches such books, and their later halves, by itself when it can
reach this server.
"""
from __future__ import annotations

import json
import os
import re
import threading
import time
import zipfile
from pathlib import Path

from . import books

BOOKS_DIR = os.environ.get("BOOKSYNC_SHELF_BOOKS", "").strip()
AUDIO_DIR = os.environ.get("BOOKSYNC_SHELF_AUDIO", "").strip()
ENABLED = bool(BOOKS_DIR and AUDIO_DIR)
SETTLE_SECONDS = 90      # files newer than this may still be being written
LONE_SECONDS = 5 * 60    # how long an ebook or audiobook waits for its other half before going in alone
EVERY_SECONDS = int(os.environ.get("BOOKSYNC_SHELF_EVERY", "120") or 120)
AUDIO_EXT = {".mp3", ".m4a", ".m4b", ".aac", ".ogg", ".opus", ".flac", ".wav", ".mp4"}

_state = {"last_scan": 0.0, "waiting_ebooks": [], "waiting_audio": [], "errors": {}, "added": []}
_lock = threading.Lock()


def title_key(title: str) -> str:
    """ "The Warrior-Prophet (Prince of Nothing, Book 2)" and "warrior prophet" are the same book."""
    t = re.sub(r"\s*[(\[][^)\]]*[)\]]\s*$", "", title or "").lower()
    t = re.sub(r"^(the|a|an)\s+", "", t.strip())
    return re.sub(r"[^a-z0-9]+", "", t)


def title_keys(*titles: str) -> set[str]:
    """Ways a title may be written: whole, and without a subtitle or series after ':' or ' - '."""
    keys = set()
    for t in titles:
        if not t:
            continue
        for part in (t, t.split(":")[0], t.split(" - ")[0]):
            k = title_key(part)
            if len(k) >= 3:
                keys.add(k)
    return keys


def _natural(name: str):
    return [int(p) if p.isdigit() else p.lower() for p in re.split(r"(\d+)", name)]


def _epub_title(path: Path) -> tuple[str, str]:
    try:
        with zipfile.ZipFile(path) as z:
            meta, _, _ = books._epub_meta_and_spine(z)
        return meta.get("title", ""), meta.get("author", "")
    except Exception:
        return "", ""


def find_ebooks(root: Path) -> list[dict]:
    out = []
    for p in sorted(root.rglob("*.epub")):
        if not p.is_file():
            continue
        title, author = _epub_title(p)
        out.append({"path": p, "name": p.name, "author": author, "mtime": p.stat().st_mtime,
                    "keys": title_keys(title, p.stem), "id": f"{p}|{p.stat().st_size}"})
    return out


def find_audiobooks(root: Path, audio_tags) -> list[dict]:
    """One audiobook per folder that holds audio files; a loose file in the root is its own."""
    groups: dict[Path, list[Path]] = {}
    for p in root.rglob("*"):
        if p.is_file() and p.suffix.lower() in AUDIO_EXT:
            groups.setdefault(p if p.parent == root else p.parent, []).append(p)
    out = []
    for where, files in sorted(groups.items()):
        files.sort(key=lambda f: _natural(f.name))
        try:
            tags = audio_tags(files[0])
        except Exception:
            tags = {}
        label = where.stem if where.is_file() else where.name
        out.append({"files": files, "name": label, "mtime": max(f.stat().st_mtime for f in files),
                    "keys": title_keys(label, tags.get("album", ""), tags.get("title", "") if len(files) == 1 else ""),
                    "id": f"{where}|{sum(f.stat().st_size for f in files)}"})
    return out


def pair(ebooks: list[dict], audiobooks: list[dict]) -> tuple[list[tuple[dict, dict]], list[dict], list[dict]]:
    """(pairs, ebooks without an audiobook, audiobooks without an ebook)."""
    pairs, used = [], set()
    lone = []
    for e in ebooks:
        match = next((a for a in audiobooks if a["id"] not in used and e["keys"] & a["keys"]), None)
        if match:
            used.add(match["id"])
            pairs.append((e, match))
        else:
            lone.append(e)
    return pairs, lone, [a for a in audiobooks if a["id"] not in used]


class Hooks:
    """What the folder watch asks of the library."""
    def __init__(self, add, attach_text, attach_audio, known):
        self.add, self.attach_text, self.attach_audio, self.known = add, attach_text, attach_audio, known


def scan_once(library: Path, hooks: Hooks, audio_tags, log=print) -> None:
    """Look through the two folders once.

    - An ebook and an audiobook with the same title are added together.
    - One that is there alone is added by itself after LONE_SECONDS, so it can be read (or
      listened to) straight away.
    - When the other half turns up later it is attached to that same book.
    - A second copy of something the library already has is passed over.
    """
    seen_file = library / "shelf-seen.json"
    try:
        seen = set(json.loads(seen_file.read_text("utf-8")))
    except Exception:
        seen = set()

    def remember(*ids):
        seen.update(ids)
        tmp = seen_file.with_suffix(".tmp")
        tmp.write_text(json.dumps(sorted(seen)), "utf-8")
        os.replace(tmp, seen_file)

    now = time.time()
    settled = lambda x: now - x["mtime"] >= SETTLE_SECONDS
    known = hooks.known()
    added, errors = [], {}

    def attempt(what, name, fn):
        try:
            book_id = fn()
            log(f"[shelf] {what} \"{name}\"" + (f" as {book_id}" if book_id else ""))
            added.append(f"{what}: {name}")
            return book_id or True
        except Exception as ex:  # an ebook with no text, a file that vanished: don't try it for ever
            log(f"[shelf] could not handle \"{name}\" ({what}): {ex}")
            errors[name] = str(ex)[:200]
            return None

    ebooks = [e for e in find_ebooks(Path(BOOKS_DIR)) if e["id"] not in seen]
    audiobooks = [a for a in find_audiobooks(Path(AUDIO_DIR), audio_tags) if a["id"] not in seen]

    # 1. halves of books the library already has: attach what was missing, pass over second copies
    fresh_e, fresh_a = [], []
    for x, kind, fresh in [(e, "text", fresh_e) for e in ebooks] + [(a, "audio", fresh_a) for a in audiobooks]:
        book = next((b for b in known if b["keys"] & x["keys"]), None)
        if book is None:
            fresh.append(x)
        elif book["has_" + kind]:
            remember(x["id"])  # another copy of what that book already has
        elif settled(x):
            if kind == "text":
                attempt("added the text to", x["name"], lambda: hooks.attach_text(book["id"], x["path"]))
            else:
                attempt("added the audio to", x["name"], lambda: hooks.attach_audio(book["id"], x["files"]))
            book["has_" + kind] = True
            remember(x["id"])

    # 2. new titles: both halves together when both are here, one alone once it has waited a little
    def new_book(e, a):
        keys = (e["keys"] if e else set()) | (a["keys"] if a else set())
        if any(b["keys"] & keys for b in known):  # its twin was added a moment ago, in this same pass
            remember(*[x["id"] for x in (e, a) if x])
            return
        origin = {"ebook": str(e["path"]) if e else "", "audio": [str(f) for f in a["files"]] if a else []}
        book_id = attempt("added", (e or a)["name"], lambda: hooks.add(e["path"] if e else None, a["files"] if a else [], origin))
        remember(*[x["id"] for x in (e, a) if x])
        if book_id:
            known.append({"id": book_id, "keys": keys, "has_text": bool(e), "has_audio": bool(a)})

    pairs, lone_e, lone_a = pair(fresh_e, fresh_a)
    for e, a in pairs:
        if settled(e) and settled(a):
            new_book(e, a)
    waiting_e, waiting_a = [], []
    for x, waiting in [(e, waiting_e) for e in lone_e] + [(a, waiting_a) for a in lone_a]:
        if now - x["mtime"] >= LONE_SECONDS:
            new_book(x if "path" in x else None, x if "files" in x else None)
        else:
            waiting.append(x["name"])
    with _lock:
        _state.update(last_scan=now, waiting_ebooks=sorted(set(waiting_e)), waiting_audio=sorted(set(waiting_a)))
        _state["errors"].update(errors)
        _state["added"] = (_state["added"] + added)[-50:]


def status() -> dict:
    with _lock:
        return {"enabled": ENABLED, "books_folder": BOOKS_DIR, "audio_folder": AUDIO_DIR, **_state}


def start(library: Path, hooks: Hooks, audio_tags, log=print) -> None:
    if not ENABLED:
        return
    log(f"[shelf] watching {BOOKS_DIR} and {AUDIO_DIR}")

    def run():
        time.sleep(5)
        while True:
            try:
                scan_once(library, hooks, audio_tags, log)
            except Exception as ex:
                log(f"[shelf] scan failed: {ex}")
            time.sleep(EVERY_SECONDS)
    threading.Thread(target=run, daemon=True, name="shelf").start()

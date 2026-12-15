"""Background transcription with faster-whisper (Whisper models from Hugging Face).

One worker thread processes books one at a time. Each audio track's transcript
is saved as soon as it finishes, so a restart resumes where it left off and the
book becomes partly syncable before the whole audiobook is done.
"""
from __future__ import annotations

import json
import os
import shutil
import queue
import sys
import threading
import time
import traceback
from pathlib import Path

from . import books

os.environ.setdefault("HF_HUB_DISABLE_SYMLINKS_WARNING", "1")
MODEL_NAME = os.environ.get("BOOKSYNC_MODEL", "")  # "" = pick automatically
# Processor threads Whisper may use when there is no graphics card. 0 = its own default (four).
CPU_THREADS = int(os.environ.get("BOOKSYNC_THREADS", "0").strip() or 0)
# BOOKSYNC_TRANSCRIBE=pc: this server never runs Whisper itself. It keeps the library and hands
# each audio file to a worker on the PC with the graphics card (app/worker.py), which sends the
# transcript back. Books simply wait while that PC is switched off.
REMOTE = os.environ.get("BOOKSYNC_TRANSCRIBE", "").strip().lower() in ("pc", "remote", "worker")
WAITING_FOR_PC = "Waiting for your PC to transcribe this (it does so whenever it is switched on)."
_jobs: "queue.Queue[str]" = queue.Queue()
_queued: set[str] = set()
_model = None
_model_desc = ""
_lock = threading.Lock()


def _add_cuda_dlls() -> None:
    """Make the pip-installed NVIDIA cuBLAS/cuDNN libraries findable (they are not on any system path)."""
    try:
        import nvidia  # namespace package from nvidia-cublas-cu12 / nvidia-cudnn-cu12
    except ImportError:
        return
    if sys.platform == "win32":
        for base in nvidia.__path__:
            for sub in ("cublas", "cudnn", "cuda_nvrtc", "cuda_runtime"):
                d = Path(base) / sub / "bin"
                if d.is_dir():
                    os.add_dll_directory(str(d))
                    os.environ["PATH"] = str(d) + os.pathsep + os.environ.get("PATH", "")
    elif sys.platform.startswith("linux"):
        # Linux only looks where LD_LIBRARY_PATH pointed when the program started, so load them
        # here by hand: a library that is already loaded is found by its name afterwards.
        import ctypes
        libs = [lib for base in nvidia.__path__ for sub in ("cublas", "cudnn")
                for lib in sorted((Path(base) / sub / "lib").glob("lib*.so.*"))]
        for _ in range(2):  # twice: some need another one loaded first
            for lib in libs:
                try:
                    ctypes.CDLL(str(lib), mode=ctypes.RTLD_GLOBAL)
                except OSError:
                    pass


def _load_model(log):
    global _model, _model_desc
    if _model is not None:
        return _model
    _add_cuda_dlls()
    from faster_whisper import WhisperModel, BatchedInferencePipeline
    import ctranslate2

    tries = []
    if ctranslate2.get_cuda_device_count() > 0:
        tries.append((MODEL_NAME or "large-v3-turbo", "cuda", "float16"))
    tries.append((MODEL_NAME or "small", "cpu", "int8"))
    last_err = None
    for name, device, compute in tries:
        try:
            log(f"Loading Whisper model '{name}' on {device} (first run downloads it from Hugging Face)…")
            m = WhisperModel(name, device=device, compute_type=compute, cpu_threads=CPU_THREADS)
            _model = (BatchedInferencePipeline(model=m), device)
            _model_desc = f"{name} on {device}"
            return _model
        except Exception as e:  # e.g. CUDA libraries missing -> fall back to CPU
            last_err = e
            log(f"Could not use {device}: {e}")
    raise RuntimeError(f"No Whisper model could be loaded: {last_err}")


def model_description() -> str:
    return _model_desc


def set_model_description(desc: str) -> None:
    """PC-worker mode: the worker says which model it used."""
    global _model_desc
    _model_desc = desc


def unload_model() -> None:
    """Give the graphics card's memory back (the PC worker does this when it has nothing to do)."""
    global _model
    if _model is not None:
        _model = None
        import gc
        gc.collect()


def enqueue(book_id: str) -> None:
    with _lock:
        if book_id in _queued:
            return
        _queued.add(book_id)
    _jobs.put(book_id)


def start_worker(library: Path, on_change) -> None:
    def run():
        while True:
            book_id = _jobs.get()
            waiting = False
            try:
                waiting = process_book(library / book_id, on_change) is False
            except Exception as e:
                traceback.print_exc()
                update_meta(library / book_id / "meta.json", status="error", message=str(e))
            finally:
                with _lock:
                    _queued.discard(book_id)
            if waiting:  # its transcripts are still to come from the PC: look again after the other books
                time.sleep(1)
                enqueue(book_id)
            else:
                _seen.pop(book_id, None)
    threading.Thread(target=run, daemon=True, name="transcriber").start()


META_LOCK = threading.Lock()


def _read_text(path: Path) -> str:
    """Read a file another thread may be replacing right now (Windows refuses for a moment)."""
    for attempt in range(100):
        try:
            return path.read_text("utf-8")
        except PermissionError:
            if attempt == 99:
                raise
            time.sleep(0.05)
    return ""


def read_meta(meta_path: Path) -> dict:
    with META_LOCK:
        return json.loads(_read_text(meta_path))


def update_meta(meta_path: Path, **kw) -> dict:
    """Read-modify-write meta.json so the worker and the web server never clobber each other."""
    with META_LOCK:
        if not meta_path.exists():
            return {}
        meta = json.loads(_read_text(meta_path))
        meta.update(kw)
        write_json(meta_path, meta)
        return meta


def write_json(path: Path, data) -> None:
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False, separators=(",", ":")), "utf-8")
    # On Windows the swap fails while anything (the web page polling, the phone, antivirus)
    # has the old file open. That lasts milliseconds, so wait and try again.
    for attempt in range(200):
        try:
            os.replace(tmp, path)
            return
        except PermissionError:
            if attempt == 199:
                raise
            time.sleep(0.05)


SAMPLE_RATE = 16000
CHUNK_SECONDS = 20 * 60


WINDOWS_DECODE = Path(__file__).with_name("windows_decode.ps1")
WAV_LIMIT_SECONDS = 30 * 3600  # a 16 kHz mono WAV file holds 37 hours; longer books go through AAC


def _ffmpeg_reads(path: Path) -> bool:
    """False for audio FFmpeg opens but cannot decode: xHE-AAC, which newer audiobooks come in."""
    import av

    with av.open(str(path)) as container:
        stream = container.streams.audio[0]
        try:
            for n, _ in enumerate(container.decode(stream)):
                if n >= 20:
                    break
        except av.error.PatchWelcomeError:
            return False
    return True


def _windows_copy(path: Path, seconds: float, log=print) -> Path:
    """A copy of the audio that FFmpeg can read, made by Windows' own decoder. The caller deletes its folder."""
    import subprocess
    import tempfile

    if os.name != "nt":
        raise RuntimeError(f"{path.name} is xHE-AAC audio, which this program can only read on a Windows 10/11 PC. "
                           "Transcribe it from one, or convert the file to MP3 or ordinary AAC.")
    kind = "wav" if seconds < WAV_LIMIT_SECONDS else "m4a"
    out = Path(tempfile.mkdtemp(prefix="booksync-audio-")) / f"audio.{kind}"
    log("This audio is xHE-AAC: converting it with Windows first (a minute or two)…")
    try:
        done = subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(WINDOWS_DECODE),
                               "-In", str(path), "-Out", str(out), "-Kind", kind],
                              capture_output=True, text=True, errors="replace",
                              creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if done.returncode != 0 or not out.exists() or out.stat().st_size < 1024:
            why = (done.stderr or done.stdout or "").strip().splitlines()
            raise RuntimeError(f"Windows could not convert {path.name}" + (f": {why[-1][:200]}" if why else ""))
    except Exception:
        shutil.rmtree(out.parent, ignore_errors=True)
        raise
    return out


def _audio_chunks(path: Path, log=print):
    """Yield (start_seconds, float32 mono 16 kHz numpy array) chunks of an audio file."""
    if _ffmpeg_reads(path):
        yield from _decode_chunks(path)
        return
    import av

    with av.open(str(path)) as container:
        seconds = (container.duration or 0) / 1_000_000
    copy = _windows_copy(path, seconds, log)
    try:
        yield from _decode_chunks(copy)
    finally:
        shutil.rmtree(copy.parent, ignore_errors=True)


def _decode_chunks(path: Path):
    import av
    import numpy as np

    resampler = av.AudioResampler(format="s16", layout="mono", rate=SAMPLE_RATE)
    per_chunk = SAMPLE_RATE * CHUNK_SECONDS
    buf, buffered, start = [], 0, 0.0

    def flush():
        data = np.concatenate(buf).astype(np.float32) / 32768.0
        return data

    with av.open(str(path)) as container:
        stream = container.streams.audio[0]
        for frame in container.decode(stream):
            frame.pts = None
            for out in resampler.resample(frame):
                arr = out.to_ndarray().reshape(-1)
                buf.append(arr)
                buffered += arr.shape[0]
            if buffered >= per_chunk:
                yield start, flush()
                start += buffered / SAMPLE_RATE
                buf, buffered = [], 0
        for out in resampler.resample(None):
            arr = out.to_ndarray().reshape(-1)
            buf.append(arr)
            buffered += arr.shape[0]
    if buffered:
        yield start, flush()


def transcribe_track(path: Path, lang: str | None, log=print, on_progress=lambda seconds: None):
    """One audio file -> ([[word, start, end], ...], language). Used here and by the PC worker."""
    model, device = _load_model(log)
    if lang and lang not in getattr(model, "model", model).supported_languages:  # an ebook may say "und" or "unknown": let Whisper listen
        lang = None
    words, last_report = [], 0.0
    # Decode ourselves in ~20-minute chunks: keeps memory flat for 20-hour .m4b files
    # and avoids faster-whisper's own decoder (incompatible with current PyAV).
    for offset, chunk in _audio_chunks(path, log):
        segments, info = model.transcribe(
            chunk, language=lang, word_timestamps=True,
            batch_size=16 if device == "cuda" else 4,
            vad_filter=True, condition_on_previous_text=False,
        )
        if not lang:
            lang = info.language
        for seg in segments:
            for w in seg.words or []:
                words.append([w.word.strip(), round(w.start + offset, 2), round(w.end + offset, 2)])
            if time.time() - last_report > 2:
                last_report = time.time()
                on_progress(seg.end + offset)
    return words, lang


def process_book(book_dir: Path, on_change=lambda: None) -> bool:
    """Transcribe (or collect the PC's transcripts for) one book and align it.

    False = the PC has not sent every transcript yet; the caller asks again later.
    """
    meta_path = book_dir / "meta.json"
    meta = read_meta(meta_path)

    def save(**kw):
        meta.update(kw)
        if not update_meta(meta_path, **kw):
            raise RuntimeError("book was deleted")
        on_change()

    def log(msg):
        print(f"[{meta['title'][:30]}] {msg}", flush=True)
        save(message=msg)

    tracks = meta["tracks"]
    if REMOTE:
        if meta.get("status") == "error":  # the PC gave up on a file (server.py, /api/worker/failed)
            return True
        if not _transcripts_in(book_dir, meta, save):
            return False
    else:
        lang = (meta.get("language") or "")[:2].lower() or None
        total = sum(t["duration"] for t in tracks) or 1.0
        done_secs = sum(t["duration"] for t in tracks if transcript_path(book_dir, t).exists())
        for i, track in enumerate(tracks):
            out = transcript_path(book_dir, track)
            if out.exists():
                continue
            _load_model(log)
            save(status="transcribing", message=f"Transcribing track {i + 1}/{len(tracks)} ({_model_desc})")
            started = time.time()
            words, lang = transcribe_track(
                book_dir / "audio" / track["file"], lang, log,
                lambda secs: save(progress=round((done_secs + min(secs, track["duration"])) / total, 4)))
            write_json(out, words)
            done_secs += track["duration"]
            elapsed = time.time() - started
            print(f"  track {i + 1}: {track['duration'] / 60:.1f} min of audio in {elapsed / 60:.1f} min", flush=True)
            save(progress=round(done_secs / total, 4))
            save(coverage=run_alignment(book_dir, meta))  # partial alignment: sync works before the end

    save(status="aligning", message="Checking the order of the audio files…")
    moved = reorder_tracks(book_dir, meta, save)
    save(message="Aligning transcript to text…")
    save(coverage=run_alignment(book_dir, meta))
    note = f" {moved} audio file(s) were out of order and were put in book order." if moved else ""
    save(status="ready", progress=1.0, message=synced_message(book_dir, meta) + note)
    return True


_seen: dict[str, int] = {}  # book -> transcripts it had the last time we looked


def _transcripts_in(book_dir: Path, meta: dict, save) -> bool:
    """PC-worker mode: the transcripts arrive over the network (server.py, /api/worker/...).

    True once every one is here. Until then this is called again every little while, and each
    transcript that has landed since is aligned straight away, so the book is partly synced
    before the end. It never blocks: one book the PC is slow with (or cannot do) must not keep
    the finished ones from being aligned.
    """
    tracks = meta["tracks"]
    have = sum(1 for t in tracks if transcript_path(book_dir, t).exists())
    if have >= len(tracks):
        return True
    before = _seen.get(book_dir.name)
    if before is None:
        if meta.get("status") != "transcribing":
            save(status="transcribing", message=WAITING_FOR_PC)
    elif have > before:
        save(coverage=run_alignment(book_dir, meta))
    _seen[book_dir.name] = have
    return False


def transcript_path(book_dir: Path, track: dict) -> Path:
    """Transcripts are keyed by the audio file, not by position, so tracks can be reordered."""
    return book_dir / f"transcript_{Path(track['file']).stem}.json"


def reorder_tracks(book_dir: Path, meta: dict, save) -> int:
    """Sort meta["tracks"] into book order from what is spoken in each file. Returns how many moved."""
    from .order import order_tracks

    tracks = meta["tracks"]
    raw = []
    for t in tracks:
        p = transcript_path(book_dir, t)
        raw.append([w[0] for w in json.loads(p.read_text("utf-8"))] if p.exists() else [])
    book_words = json.loads((book_dir / "words.json").read_text("utf-8"))
    result = order_tracks(book_words, raw)
    new_tracks = []
    for old in result["order"]:
        t = dict(tracks[old])
        t["spoken"] = result["labels"][old]
        new_tracks.append(t)
    if result["moved"]:
        print("  audio order corrected: " + ", ".join(t.get("source_name", t["file"]) for t in new_tracks), flush=True)
    save(tracks=new_tracks, reordered=result["moved"])
    return result["moved"]


def synced_message(book_dir: Path, meta: dict) -> str:
    """What a finished book says about its sync. The percentage is of the words the audio reads."""
    msg = f"Synced: {meta['coverage'] * 100:.1f}% of the narrated words matched exactly; the rest interpolated."
    try:
        narrated = json.loads((book_dir / "alignment.json").read_text("utf-8")).get("narrated", 1.0)
    except (OSError, ValueError):
        narrated = 1.0
    if narrated < 0.97:
        msg += f" The audiobook does not read {(1 - narrated) * 100:.0f}% of the ebook (such as notes or a preface)."
    return msg


def run_alignment(book_dir: Path, meta: dict) -> float:
    from .align import align

    book_words = json.loads((book_dir / "words.json").read_text("utf-8"))
    trans = []
    offset = 0.0
    for track in meta["tracks"]:
        p = transcript_path(book_dir, track)
        if p.exists():
            for text, s, e in json.loads(p.read_text("utf-8")):
                trans.append({"w": books.normalize(text), "s": s + offset, "e": e + offset})
        offset += track["duration"]
    result = align(book_words, trans)
    write_json(book_dir / "alignment.json", result)
    return result["coverage"]

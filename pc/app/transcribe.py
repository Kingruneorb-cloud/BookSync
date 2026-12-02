"""Background transcription with faster-whisper (Whisper models from Hugging Face).

One worker thread processes books one at a time. Each audio track's transcript
is saved as soon as it finishes, so a restart resumes where it left off and the
book becomes partly syncable before the whole audiobook is done.
"""
from __future__ import annotations

import json
import os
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
            try:
                process_book(library / book_id, on_change)
            except Exception as e:
                traceback.print_exc()
                update_meta(library / book_id / "meta.json", status="error", message=str(e))
            finally:
                with _lock:
                    _queued.discard(book_id)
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


def _audio_chunks(path: Path):
    """Yield (start_seconds, float32 mono 16 kHz numpy array) chunks of an audio file."""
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
    words, last_report = [], 0.0
    # Decode ourselves in ~20-minute chunks: keeps memory flat for 20-hour .m4b files
    # and avoids faster-whisper's own decoder (incompatible with current PyAV).
    for offset, chunk in _audio_chunks(path):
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


def process_book(book_dir: Path, on_change=lambda: None) -> None:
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
        _wait_for_worker(book_dir, meta, save)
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
    save(status="ready", progress=1.0,
         message=f"Synced: {meta['coverage'] * 100:.1f}% of words matched exactly; the rest interpolated.{note}")


def _wait_for_worker(book_dir: Path, meta: dict, save) -> None:
    """PC-worker mode: the transcripts arrive over the network (server.py, /api/worker/...).

    Each one that lands is aligned straight away, so the book is partly synced before the end.
    """
    tracks = meta["tracks"]

    def have() -> int:
        return sum(1 for t in tracks if transcript_path(book_dir, t).exists())

    seen = have()
    if seen < len(tracks):
        save(status="transcribing", message=WAITING_FOR_PC)
    while seen < len(tracks):
        time.sleep(2)
        if not (book_dir / "meta.json").exists():
            raise RuntimeError("book was deleted")
        now = have()
        if now > seen:
            save(coverage=run_alignment(book_dir, meta))
        seen = now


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

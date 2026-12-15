"""The PC's half of BookSync when the library lives on another machine.

The BookSync server (started there with BOOKSYNC_TRANSCRIBE=pc) keeps the books and talks to the
phone, but has no graphics card. This worker runs on the PC that has one: it asks the server for
the next audio file that needs transcribing, downloads it, runs Whisper, and posts the words back.
The server does the rest (aligning the words with the book's text).

    python -m app.worker                      settings from worker.json next to the app folder
    python -m app.worker --server http://192.168.1.50:8765 --code ABCD2345

worker.json: {"server": "http://192.168.1.50:8765", "code": "ABCD2345"}
"""
from __future__ import annotations

import argparse
import json
import shutil
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

from . import transcribe

ROOT = Path(__file__).resolve().parent.parent
TMP = ROOT / "worker-tmp"
IDLE_POLL = 20          # seconds between "anything to do?" when there is nothing to do
OFFLINE_POLL = 60       # ... and when the server can't be reached
UNLOAD_AFTER = 5 * 60   # give the graphics card's memory back after this long with no work
GIVE_UP_AFTER = 3       # failures in a row on one file before telling the server it cannot be done


def log(msg: str) -> None:
    print(time.strftime("%Y-%m-%d %H:%M:%S ") + msg, flush=True)


class Server:
    def __init__(self, base: str, code: str):
        self.base = base.rstrip("/")
        self.code = code

    def _open(self, path: str, data: dict | None = None, timeout: float = 30):
        req = urllib.request.Request(self.base + path, headers={"x-booksync-code": self.code})
        if data is not None:
            req.data = json.dumps(data).encode("utf-8")
            req.add_header("Content-Type", "application/json")
        return urllib.request.urlopen(req, timeout=timeout)

    def job(self) -> dict | None:
        with self._open("/api/worker/job") as r:
            return json.loads(r.read()) if r.status == 200 else None

    def download(self, job: dict, dest: Path) -> None:
        with self._open(f"/api/books/{job['book']}/audiofile/{job['file']}", timeout=120) as r, dest.open("wb") as f:
            shutil.copyfileobj(r, f, 1 << 20)

    def post(self, path: str, data: dict, timeout: float = 30) -> dict:
        with self._open(path, data, timeout) as r:
            return json.loads(r.read())


def gone(e: Exception) -> bool:
    """The server says this file is no longer wanted (book deleted, or it changed)."""
    return isinstance(e, urllib.error.HTTPError) and e.code in (404, 409, 410)


def explain(e: Exception) -> str:
    """Why a file failed, in words the phone can show."""
    if type(e).__name__ == "PatchWelcomeError":
        return "its audio format (probably xHE-AAC) is one this program's decoder cannot read"
    return f"{type(e).__name__}: {e}"


def do_job(server: Server, job: dict) -> None:
    label = f"\"{job['title'][:40]}\" track {job['index'] + 1}/{job['count']}"
    log(f"{label}: downloading {job['file']} ({job.get('size', 0) / 1e6:.0f} MB)")
    TMP.mkdir(exist_ok=True)
    path = TMP / (job["book"] + "_" + Path(job["file"]).name)
    try:
        server.download(job, path)
        started = time.time()

        def progress(seconds: float) -> None:
            try:
                server.post("/api/worker/progress", {"book": job["book"], "file": job["file"], "seconds": seconds,
                                                     "model": transcribe.model_description()})
            except Exception as e:  # a missed progress report doesn't matter, unless the book is gone
                if gone(e):
                    raise

        progress(0)
        lang = (job.get("language") or "")[:2].lower() or None
        words, _ = transcribe.transcribe_track(path, lang, log, progress)
        log(f"{label}: {job['duration'] / 60:.1f} min of audio in {(time.time() - started) / 60:.1f} min, sending")
        body = {"book": job["book"], "file": job["file"], "words": words, "model": transcribe.model_description()}
        # The transcript is the expensive part: keep trying to hand it over for an hour.
        for attempt in range(120):
            try:
                server.post("/api/worker/transcript", body, timeout=120)
                break
            except Exception as e:
                if gone(e) or attempt == 119:
                    raise
                time.sleep(30)
    finally:
        path.unlink(missing_ok=True)


def run(server: Server) -> None:
    shutil.rmtree(TMP, ignore_errors=True)  # leftovers from a run that was cut short
    log(f"BookSync worker: watching {server.base}")
    idle_since, was_offline = time.time(), False
    failures: dict[tuple[str, str], int] = {}
    while True:
        try:
            job = server.job()
            if was_offline:
                log("the server is back")
            was_offline = False
        except urllib.error.HTTPError as e:
            if e.code == 401:
                log("The server rejected the pairing code. Check worker.json.")
            elif e.code == 409:
                log("That server transcribes by itself, so it has no work for this PC "
                    "(it runs with BOOKSYNC_TRANSCRIBE=pc when a PC is to do it).")
            else:
                log(f"The server answered {e.code}.")
            time.sleep(OFFLINE_POLL)
            continue
        except Exception as e:
            if not was_offline:
                log(f"can't reach the server ({e}); trying again every minute")
            was_offline = True
            time.sleep(OFFLINE_POLL)
            continue
        if job is None:
            if time.time() - idle_since > UNLOAD_AFTER:
                transcribe.unload_model()
            time.sleep(IDLE_POLL)
            continue
        key = (job["book"], job["file"])
        try:
            do_job(server, job)
            failures.pop(key, None)
        except Exception as e:
            failures[key] = failures.get(key, 0) + 1
            # the server being away is not the file's fault (FFmpeg's own errors are OSErrors too, so name these)
            network = (isinstance(e, (urllib.error.URLError, ConnectionError, TimeoutError))
                       and not isinstance(e, urllib.error.HTTPError))
            if gone(e):
                failures.pop(key, None)
                log(f"that file was dropped: {e}")
            elif failures[key] >= GIVE_UP_AFTER and not network:
                failures.pop(key, None)
                log(f"that file failed {GIVE_UP_AFTER} times, giving up on it: {explain(e)}")
                try:
                    server.post("/api/worker/failed", {"book": job["book"], "file": job["file"], "reason": explain(e)})
                except Exception as e2:  # an older server has no such address: it will just offer the file again
                    log(f"could not tell the server ({e2})")
            else:
                log(f"that file failed and will be tried again: {e}")
            time.sleep(5 if gone(e) else OFFLINE_POLL)
        idle_since = time.time()


def main() -> None:
    ap = argparse.ArgumentParser(description="BookSync transcription worker for the PC with the graphics card")
    ap.add_argument("--server", help="address of the BookSync server, e.g. http://192.168.1.50:8765")
    ap.add_argument("--code", help="the server's pairing code")
    args = ap.parse_args()
    cfg = {}
    cfg_file = ROOT / "worker.json"
    if cfg_file.exists():
        cfg = json.loads(cfg_file.read_text("utf-8-sig"))
    base, code = args.server or cfg.get("server"), args.code or cfg.get("code")
    if not base or not code:
        sys.exit("Give --server and --code, or put them in worker.json (see the top of app/worker.py).")
    if "://" not in base:
        base = "http://" + base
    run(Server(base, code))


if __name__ == "__main__":
    main()

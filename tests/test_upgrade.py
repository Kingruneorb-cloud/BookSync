"""A book imported by the first version (every audio file stored twice, no contents list,
transcription interrupted) must repair itself and resume. Uses the sample book: run
tests/make_sample.py and import it once first. Usage: python tests/test_upgrade.py <book dir>"""
import json
import shutil
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from app import server, transcribe  # noqa: E402

src = Path(sys.argv[1])
work = Path(tempfile.mkdtemp()) / "aaaaaaaaaaaa"
shutil.copytree(src, work)
meta = json.loads((work / "meta.json").read_text("utf-8"))

# Rebuild the broken state: 000, 000 again, 001, 001 again; only the first pair transcribed.
old = meta["tracks"]
tracks = []
for i, t in enumerate(old):
    for copy in range(2):
        name = f"{2 * i + copy:03d}{Path(t['file']).suffix}"
        shutil.copy(src / "audio" / t["file"], work / "audio" / ("new_" + name))
        tracks.append({"file": name, "name": t["name"], "duration": t["duration"]})
for p in (work / "audio").glob("[0-9]*"):
    p.unlink()
for p in (work / "audio").glob("new_*"):
    p.rename(p.with_name(p.name[4:]))
first = json.loads(transcribe.transcript_path(src, old[0]).read_text("utf-8"))
for p in work.glob("transcript_*.json"):
    p.unlink()
for name in ("transcript_000.json", "transcript_001.json"):
    (work / name).write_text(json.dumps(first), "utf-8")
for key in ("toc", "cover", "narrator", "reordered"):
    meta.pop(key, None)
meta.update(tracks=tracks, duration=sum(t["duration"] for t in tracks), status="error",
            message="[WinError 5] Access is denied", progress=0.25)
(work / "meta.json").write_text(json.dumps(meta), "utf-8")

server._upgrade_book(work)
m = json.loads((work / "meta.json").read_text("utf-8"))
print("tracks after repair:", [(t["file"], t["source_name"], t["size"]) for t in m["tracks"]])
assert [t["file"] for t in m["tracks"]] == ["000.wav", "002.wav"], m["tracks"]
assert sorted(p.name for p in (work / "audio").iterdir()) == ["000.wav", "002.wav"]
assert (work / "transcript_000.json").exists() and not (work / "transcript_001.json").exists()
assert m["toc"] and abs(m["duration"] - sum(t["duration"] for t in old)) < 0.01

transcribe.process_book(work)  # resumes: only 002 still needs transcribing
m = json.loads((work / "meta.json").read_text("utf-8"))
a = json.loads((work / "alignment.json").read_text("utf-8"))
print(m["status"], "|", m["message"])
assert m["status"] == "ready" and a["coverage"] > 0.85, a["coverage"]
shutil.rmtree(work.parent)
print("ok")

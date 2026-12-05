"""Build the copy of BookSync that can be given to someone else: dist/BookSync-<version>-standalone.zip.

It holds what a PC and a phone need and nothing of this installation: no library, no pairing
code, no worker or home-server parts. Run it again after any change:

    python make-standalone.py
"""
import re
import shutil
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).parent
DIST = ROOT / "dist"
OUT = DIST / "BookSync"

# the parts that only make sense with a second machine
LEFT_OUT = {"worker.py"}


def private_strings() -> list[str]:
    """This installation's own server address and pairing codes: none may be in the package."""
    found = []
    try:
        import json
        w = json.loads((ROOT / "worker.json").read_text("utf-8"))
        found += [re.sub(r"^https?://|:\d+$", "", w.get("server", "")), w.get("code", "")]
    except (OSError, ValueError):
        pass
    try:
        found.append((ROOT / "library/pairing-code.txt").read_text("utf-8").strip())
    except OSError:
        pass
    return [f for f in found if len(f) >= 6]


def add_licence(out: Path) -> None:
    """The licence and the list of third-party software, in every download."""
    for name in ("LICENSE", "THIRD-PARTY.md"):
        body = (ROOT / name).read_text("utf-8").replace("\r\n", "\n")
        (out / name).write_text(body, "utf-8", newline="")


def main() -> None:
    version = re.search(r'versionName\s*=\s*"([^"]+)"', (ROOT / "android/app/build.gradle.kts").read_text("utf-8")).group(1)
    shutil.rmtree(OUT, ignore_errors=True)
    OUT.mkdir(parents=True)

    shutil.copytree(ROOT / "app", OUT / "app",
                    ignore=lambda d, names: [n for n in names if n == "__pycache__" or n in LEFT_OUT])
    shutil.copytree(ROOT / "sample", OUT / "sample")
    shutil.copyfile(ROOT / "BookSync.apk", OUT / "BookSync.apk")
    reqs = (ROOT / "requirements.txt").read_text("utf-8-sig").replace("\r\n", "\n").replace("\n", "\r\n")
    (OUT / "requirements.txt").write_text(reqs, "ascii", newline="")  # no byte-order mark in front
    # a batch file with bare line feeds can lose its way at a "goto"
    bat = (ROOT / "standalone/start.bat").read_text("utf-8").replace("\r\n", "\n").replace("\n", "\r\n")
    (OUT / "start.bat").write_text(bat, "ascii", newline="")
    guide = (ROOT / "standalone/Start here.html").read_text("utf-8").replace("{{VERSION}}", version)
    (OUT / "Start here.html").write_text(guide, "utf-8", newline="")
    add_licence(OUT)

    # nothing of this installation may be in there
    secrets = private_strings()
    for p in OUT.rglob("*"):
        if p.is_file() and p.suffix != ".apk" and p.suffix != ".wav":
            text = p.read_bytes().decode("utf-8", errors="replace")
            for sec in secrets:
                if sec in text:
                    sys.exit(f"{p.relative_to(OUT)} holds this installation's {sec!r}: not packaging")
    if (OUT / "library").exists() or list(OUT.rglob("worker*")):
        sys.exit("library or worker files found in the package")

    z_path = DIST / f"BookSync-{version}-standalone.zip"
    z_path.unlink(missing_ok=True)
    with zipfile.ZipFile(z_path, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for p in sorted(OUT.rglob("*")):
            if p.is_file():
                z.write(p, Path("BookSync") / p.relative_to(OUT))
    files = sum(1 for p in OUT.rglob("*") if p.is_file())
    print(f"{z_path}  ({z_path.stat().st_size / 1e6:.1f} MB, {files} files)")


if __name__ == "__main__":
    main()

"""Build the home-server copy of BookSync for other people: dist/BookSync-<version>-homeserver.zip.

Three machines: a Linux server that keeps the library (server/), a Windows PC that transcribes
(pc/), and the phone (BookSync.apk). It holds nothing of this installation: no library, no
pairing code, no server address, none of the folders this server watches. Its installer, service
file, launcher and guide are kept in homeserver/. Run it again after any change:

    python make-homeserver.py
"""
import importlib.util
import re
import shutil
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).parent
DIST = ROOT / "dist"
OUT = DIST / "BookSync-homeserver"
KIT = ROOT / "homeserver"

_spec = importlib.util.spec_from_file_location("standalone", ROOT / "make-standalone.py")
standalone = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(standalone)


def text(src: Path, dest: Path, ending: str, version: str = "") -> None:
    """Copy a text file with the line endings its machine wants."""
    body = src.read_text("utf-8-sig").replace("\r\n", "\n").replace("{{VERSION}}", version)
    dest.write_text(body.replace("\n", ending), "utf-8", newline="")


def main() -> None:
    version = re.search(r'versionName\s*=\s*"([^"]+)"', (ROOT / "android/app/build.gradle.kts").read_text("utf-8")).group(1)
    shutil.rmtree(OUT, ignore_errors=True)
    (OUT / "server").mkdir(parents=True)
    (OUT / "pc").mkdir()
    no_cache = shutil.ignore_patterns("__pycache__")

    # the Linux machine: everything with line feeds only, or sh and systemd trip over it
    shutil.copytree(ROOT / "app", OUT / "server/app", ignore=no_cache)
    for name in ("install.sh", "booksync.service", "booksync.env",
                 "requirements-transcribe.txt", "requirements-gpu.txt"):
        text(KIT / name, OUT / "server" / name, "\n")
    text(ROOT / "requirements-server.txt", OUT / "server/requirements-server.txt", "\n")

    # the Windows PC
    shutil.copytree(ROOT / "app", OUT / "pc/app", ignore=no_cache)
    text(KIT / "start-worker.bat", OUT / "pc/start-worker.bat", "\r\n")
    text(KIT / "worker.example.json", OUT / "pc/worker.example.json", "\r\n")
    text(ROOT / "requirements.txt", OUT / "pc/requirements.txt", "\r\n")

    shutil.copyfile(ROOT / "BookSync.apk", OUT / "BookSync.apk")
    shutil.copytree(ROOT / "sample", OUT / "sample")
    text(KIT / "README.md", OUT / "README.md", "\n", version)
    standalone.add_licence(OUT)

    # nothing of this installation may be in there
    secrets = standalone.private_strings()
    shelf = re.findall(r"BOOKSYNC_SHELF_\w+=(\S+)", (ROOT / "deploy/booksync.service").read_text("utf-8")) \
        if (ROOT / "deploy/booksync.service").exists() else []
    secrets += [s for s in shelf if not s.isdigit()]
    for p in OUT.rglob("*"):
        if p.is_file() and p.suffix not in (".apk", ".wav"):
            body = p.read_bytes().decode("utf-8", errors="replace")
            for sec in secrets:
                if sec in body:
                    sys.exit(f"{p.relative_to(OUT)} holds this installation's {sec!r}: not packaging")
    if list(OUT.rglob("library")) or list(OUT.rglob("worker.json")) or list(OUT.rglob("pairing-code*")):
        sys.exit("library, worker.json or a pairing code found in the package")

    z_path = DIST / f"BookSync-{version}-homeserver.zip"
    z_path.unlink(missing_ok=True)
    with zipfile.ZipFile(z_path, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for p in sorted(OUT.rglob("*")):
            if p.is_file():
                z.write(p, Path("BookSync-homeserver") / p.relative_to(OUT))
    files = sum(1 for p in OUT.rglob("*") if p.is_file())
    print(f"{z_path}  ({z_path.stat().st_size / 1e6:.1f} MB, {files} files)")


if __name__ == "__main__":
    main()

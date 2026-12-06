#!/bin/sh
# Installs or updates the BookSync server on a Debian or Ubuntu machine.
#
#   sudo sh install.sh             asks who does the transcribing (an update keeps the earlier answer)
#   sudo sh install.sh --with-pc   a Windows PC does it; this server only keeps the library
#   sudo sh install.sh --no-pc     this server does it itself; no PC is needed
#
# Run it from the folder it is in (which holds app/, the requirements files, booksync.service
# and booksync.env). Nothing outside /opt/booksync and /etc/systemd/system/booksync.service is
# touched, apart from installing the python3-venv package and adding the "booksync" service
# account. Running it again updates the program; the library and your settings are kept.
set -eu
SRC="$(cd "$(dirname "$0")" && pwd)"
DEST=/opt/booksync
SETTINGS="$DEST/booksync.env"

usage() {
  sed -n '2,6p' "$0" | sed 's/^# \{0,1\}//'
}

MODE=""
for arg in "$@"; do
  case "$arg" in
    --with-pc) MODE=pc ;;
    --no-pc) MODE=server ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $arg" >&2; usage >&2; exit 2 ;;
  esac
done

if [ "$(id -u)" -ne 0 ]; then
  echo "This needs root. Run:  sudo sh $0 $*" >&2
  exit 1
fi

# An update keeps the choice that was made before.
if [ -z "$MODE" ] && [ -f "$SETTINGS" ]; then
  MODE="$(sed -n 's/^BOOKSYNC_TRANSCRIBE=//p' "$SETTINGS" | tail -n 1)"
  case "$MODE" in pc|server) ;; *) MODE="" ;; esac
fi
if [ -z "$MODE" ]; then
  if [ -t 0 ]; then
    echo
    echo "Each audiobook has to be listened to once, to work out when every word is spoken."
    echo "Which machine should do that?"
    echo "  1) A Windows PC, whenever it is switched on (fast with a graphics card)"
    echo "  2) This server, by itself (no PC needed; slower without a graphics card)"
    printf "Type 1 or 2, then Enter [1]: "
    read -r answer || answer=""
    case "$answer" in 2) MODE=server ;; *) MODE=pc ;; esac
  else
    MODE=pc
  fi
fi

if ! dpkg -s python3-venv >/dev/null 2>&1; then
  apt-get update
  apt-get install -y --no-install-recommends python3-venv
fi
id booksync >/dev/null 2>&1 || useradd --system --home-dir "$DEST" --shell /usr/sbin/nologin booksync

systemctl stop booksync 2>/dev/null || true
mkdir -p "$DEST/library"
rm -rf "$DEST/app"
cp -r "$SRC/app" "$DEST/app"
cp "$SRC"/requirements-*.txt "$DEST/"
# the phone app that came in the same download: phones update themselves from it
if [ -f "$SRC/../BookSync.apk" ]; then cp "$SRC/../BookSync.apk" "$DEST/BookSync.apk"; fi

# Your settings: made once, and only the line that says who transcribes is ever changed.
[ -f "$SETTINGS" ] || cp "$SRC/booksync.env" "$SETTINGS"
if grep -q '^BOOKSYNC_TRANSCRIBE=' "$SETTINGS"; then
  sed -i "s/^BOOKSYNC_TRANSCRIBE=.*/BOOKSYNC_TRANSCRIBE=$MODE/" "$SETTINGS"
else
  printf '\n# Who transcribes: "pc" or "server". Set by install.sh.\nBOOKSYNC_TRANSCRIBE=%s\n' "$MODE" >> "$SETTINGS"
fi

[ -x "$DEST/.venv/bin/python" ] || python3 -m venv "$DEST/.venv"
"$DEST/.venv/bin/pip" install --quiet --upgrade pip
echo "Installing the server's packages..."
"$DEST/.venv/bin/pip" install --quiet -r "$DEST/requirements-server.txt"
GPU=no
if [ "$MODE" = server ]; then
  echo "Installing the speech recognition packages (about 300 MB)..."
  "$DEST/.venv/bin/pip" install --quiet -r "$DEST/requirements-transcribe.txt"
  if command -v nvidia-smi >/dev/null 2>&1 && nvidia-smi >/dev/null 2>&1; then
    echo "An NVIDIA graphics card was found: installing its libraries (about 1.5 GB)..."
    if "$DEST/.venv/bin/pip" install --quiet -r "$DEST/requirements-gpu.txt"; then
      GPU=yes
    else
      echo "Those could not be installed. BookSync will use the processor instead."
    fi
  fi
fi
chown -R booksync:booksync "$DEST"

cp "$SRC/booksync.service" /etc/systemd/system/booksync.service
systemctl daemon-reload
systemctl enable booksync
systemctl restart booksync
sleep 3
systemctl --no-pager --lines=15 status booksync || true

echo
echo "BookSync is at:   http://$(hostname -I 2>/dev/null | awk '{print $1}'):8765"
echo "Pairing code:     $(cat "$DEST/library/pairing-code.txt" 2>/dev/null || echo "not made yet: sudo cat $DEST/library/pairing-code.txt")"
if [ "$MODE" = pc ]; then
  echo "Transcribing:     a Windows PC does it. Set up the pc folder there next (see README.md)."
elif [ "$GPU" = yes ]; then
  echo "Transcribing:     this server does it, on its NVIDIA graphics card. No PC is needed."
else
  echo "Transcribing:     this server does it, on its processor. No PC is needed."
fi
echo "To change that later, run this script again with --with-pc or --no-pc."

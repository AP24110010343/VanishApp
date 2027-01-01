#!/data/data/com.termux/files/usr/bin/bash
# Prints only the link, and copies it. Turns the server on first if it is off.
APP_DIR="$HOME/vanish-server"
if ! pgrep -f -- "$APP_DIR/run.sh" >/dev/null 2>&1; then
  if ! OUT="$("$APP_DIR/start.sh" 2>&1)"; then echo "$OUT" >&2; exit 1; fi
fi
for _ in $(seq 1 "${URL_WAIT:-30}"); do
  if [ -s "$APP_DIR/link" ]; then
    LINK="$(cat "$APP_DIR/link")"
    echo "$LINK"
    if command -v termux-clipboard-set >/dev/null 2>&1; then
      timeout 5 termux-clipboard-set "$LINK" >/dev/null 2>&1
    fi
    exit 0
  fi
  sleep 1
done
echo "No link yet. Check the internet on this phone, then type url again." >&2
exit 1

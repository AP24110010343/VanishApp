#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

APP_DIR="$HOME/vanish-server"
PID_FILE="$APP_DIR/.vanish.pids"
export PORT="${PORT:-3000}"

# Stop any stale instance cleanly before starting. Always: an interrupted start leaves no PID file,
# but its relay still holds the port.
"$APP_DIR/stop.sh" >/dev/null 2>&1 || true
cd "$APP_DIR"

# Without this Android puts the phone to sleep and nobody can reach the relay. Only held while the server is ON.
if command -v termux-wake-lock >/dev/null 2>&1; then
  termux-wake-lock || true
fi

umask 077
: > server.log
: > tunnel.log
rm -f link
nohup "$BASH" "$APP_DIR/run.sh" >/dev/null 2>&1 &
echo "$!" > "$PID_FILE"

ON=0
for _ in $(seq 1 60); do # a phone that is just starting up can be slow
  if curl -fsS -m 2 "http://127.0.0.1:$PORT/health" >/dev/null 2>&1; then ON=1; break; fi
  sleep 1
done
if [ "$ON" -eq 0 ]; then
  echo "ERROR: Relay server failed to start:"
  tail -n 5 server.log
  "$APP_DIR/stop.sh" >/dev/null 2>&1 || true
  exit 1
fi
echo "Server ON. It restarts by itself if it ever stops."

echo "Getting your link..."
for _ in $(seq 1 25); do
  if [ -s link ]; then break; fi
  sleep 1
done
"$APP_DIR/link.sh" || true
if [ ! -f ngrok.yml ]; then
  echo "If Wi-Fi drops, the server reconnects by itself. If the link ever changes, you get a notification."
fi
echo "See the link again: vanish-link"
echo "To stop completely (zero background): vanish-off"

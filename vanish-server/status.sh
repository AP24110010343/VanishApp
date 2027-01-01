#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

APP_DIR="$HOME/vanish-server"
PORT="${PORT:-3000}"

if ! pgrep -f -- "$APP_DIR/run.sh" >/dev/null 2>&1; then
  echo "Status: OFF"
  exit 0
fi
URL="$(cat "$APP_DIR/link" 2>/dev/null || true)"
curl -fsS -m 3 "http://127.0.0.1:$PORT/health" >/dev/null 2>&1 && RELAY="ON" || RELAY="starting again"
echo "Server: $RELAY"
echo "URL: ${URL:-not ready yet}"
if [ -n "$URL" ]; then
  if curl -fsS -m 8 "$URL/health" 2>/dev/null | grep -q '"status":"ok"'; then
    echo "Internet: reachable"
  else
    echo "Internet: NOT reachable. It connects by itself once the internet is back. Last messages:"
    tail -n 3 "$APP_DIR/tunnel.log"
  fi
fi

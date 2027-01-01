#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

APP_DIR="$HOME/vanish-server"
PID_FILE="$APP_DIR/.vanish.pids"

# Matched by command line, never by a stored number: after a reboot that may belong to another program.
# run.sh goes first, or it would start the others again.
PATTERNS=("$APP_DIR/run.sh" "$APP_DIR/server.js" "$APP_DIR/ngrok start" "cloudflared tunnel --no-autoupdate --url http://127.0.0.1")
running() {
  local p
  for p in "${PATTERNS[@]}"; do pgrep -f -- "$p" >/dev/null 2>&1 && return 0; done
  return 1
}
for p in "${PATTERNS[@]}"; do pkill -f -- "$p" 2>/dev/null || true; done
for _ in 1 2 3 4 5 6 7 8 9 10 11 12; do running || break; sleep 0.5; done # lets the relay save and free its port
if running; then
  for p in "${PATTERNS[@]}"; do pkill -9 -f -- "$p" 2>/dev/null || true; done
fi
rm -f "$PID_FILE" "$APP_DIR/link" "$APP_DIR/.tunnel.pipe"

# Release wake-lock and clear ongoing notification
if command -v termux-wake-unlock >/dev/null 2>&1; then
  termux-wake-unlock || true
fi
if command -v termux-notification-remove >/dev/null 2>&1; then
  timeout 5 termux-notification-remove 7701 >/dev/null 2>&1 || true # waits forever without the Termux:API app
fi

echo "Server OFF (stopped completely — nothing running in background)."

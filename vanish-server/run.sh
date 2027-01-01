#!/data/data/com.termux/files/usr/bin/bash
# Keeps the relay and its tunnel running. Started by start.sh, ended by stop.sh.
# It sleeps until one of them stops or says something, so watching costs no battery.
set -u

APP_DIR="$HOME/vanish-server"
PORT="${PORT:-3000}"
RETRY_MAX="${RETRY_MAX:-60}"   # longest pause between two attempts, in seconds
MAX_LOG_BYTES=1000000

trim() { if [ "$(wc -c < "$1" 2>/dev/null || echo 0)" -gt "$MAX_LOG_BYTES" ]; then : > "$1"; fi; }

# These commands wait forever when the Termux:API app is missing, so they get a time limit and never hold up the server.
phone() { if command -v "$1" >/dev/null 2>&1; then timeout 15 "$@" >/dev/null 2>&1 & fi; }

# Hands a new link to the user: saved for vanish-link, copied, and shown as a notification with a Copy button.
announce() {
  [ "$(cat "$APP_DIR/link" 2>/dev/null)" = "$1" ] && return
  printf "%s" "$1" > "$APP_DIR/link"
  phone termux-clipboard-set "$1"
  phone termux-notification --id 7701 --ongoing --title "Vanish: paste this link in the app" --content "$1" \
    --button1 "Copy link" --button1-action "termux-clipboard-set $1"
}

child=""
quit() { if [ -n "$child" ]; then kill "$child" 2>/dev/null; wait "$child" 2>/dev/null; fi; exit 0; }

# rest LOG STARTED: waits before the next attempt, longer each time it keeps failing.
pause=2
rest() {
  if [ $(( $(date +%s) - $2 )) -ge 60 ]; then pause=2; fi
  echo "$(date '+%F %T') stopped, starting again in ${pause}s" >> "$1"
  sleep "$pause" &
  child=$!
  wait "$child"
  pause=$(( pause * 2 > RETRY_MAX ? RETRY_MAX : pause * 2 ))
}

keep_relay() {
  local log="$APP_DIR/server.log" started
  trap quit TERM INT
  while :; do
    trim "$log"
    started=$(date +%s)
    node "$APP_DIR/server.js" >> "$log" 2>&1 &
    child=$!
    wait "$child"
    rest "$log" "$started"
  done
}

keep_tunnel() {
  local log="$APP_DIR/tunnel.log" pipe="$APP_DIR/.tunnel.pipe" started line lines refused
  trap quit TERM INT
  rm -f "$pipe"
  mkfifo "$pipe"
  while :; do
    started=$(date +%s)
    lines=0
    refused=0
    trim "$log"
    "${TUNNEL[@]}" > "$pipe" 2>&1 &
    child=$!
    while IFS= read -r line; do
      printf '%s\n' "$line" >> "$log"
      lines=$(( lines + 1 ))
      if [ $(( lines % 1000 )) -eq 0 ]; then trim "$log"; fi
      if [[ "$line" =~ https://([a-z0-9-]+)\.trycloudflare\.com ]] && [ "${BASH_REMATCH[1]}" != "api" ]; then
        announce "${BASH_REMATCH[0]}"
      fi
      case "$line" in
        *"Registered tunnel connection"*) refused=0 ;;
        # Cloudflare has dropped this link for good. Trying it again can't work, so get a new one.
        *Unauthorized*|*"unnel not found"*)
          refused=$(( refused + 1 ))
          if [ "$refused" -eq 3 ]; then kill "$child" 2>/dev/null; fi ;;
      esac
    done < "$pipe"
    wait "$child"
    rest "$log" "$started"
  done
}

umask 077
# The relay only listens on this phone itself; the tunnel is the one way in.
export HOST="127.0.0.1" PORT
if [ -f "$APP_DIR/ngrok.yml" ]; then
  # Only the last address in this header is used: the one the tunnel itself saw.
  export CLIENT_IP_HEADER="x-forwarded-for"
  TUNNEL=("$APP_DIR/ngrok" start --all --config "$APP_DIR/ngrok.yml")
  announce "https://$(cat "$APP_DIR/address")"
else
  export CLIENT_IP_HEADER="cf-connecting-ip"
  # http2: the default (quic) sends a ping every second, which never lets the Wi-Fi rest.
  # retries 2: keeps trying forever with the same link, but at most about 45 s apart instead of 5 minutes.
  TUNNEL=(cloudflared tunnel --no-autoupdate --url "http://127.0.0.1:$PORT" --protocol http2 --retries 2)
fi

RELAY_KEEPER=""
TUNNEL_KEEPER=""
trap 'kill $RELAY_KEEPER $TUNNEL_KEEPER 2>/dev/null; wait; exit 0' TERM INT
keep_relay &
RELAY_KEEPER=$!
keep_tunnel &
TUNNEL_KEEPER=$!
wait

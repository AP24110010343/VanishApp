#!/data/data/com.termux/files/usr/bin/bash
# Gives the relay a permanent free address. Run once, on the server phone.
set -euo pipefail

APP_DIR="$HOME/vanish-server"
PORT="${PORT:-3000}"
DOWNLOAD="https://bin.equinox.io/c/bNyj1mQVY4c/ngrok-v3-stable-linux-arm64.tgz" # ngrok's official download
umask 077
cd "$APP_DIR"

echo "You need a free ngrok account (no card): https://dashboard.ngrok.com"
echo ""
read -r -p "1. Your ngrok domain (dashboard -> Domains): " DOMAIN
DOMAIN="$(printf "%s" "$DOMAIN" | tr -d '[:space:]' | tr 'A-Z' 'a-z' | sed -e 's#^https\{0,1\}://##' -e 's#/.*$##')"
if ! [[ "$DOMAIN" =~ ^[a-z0-9-]+(\.[a-z0-9-]+)+$ ]]; then echo "That is not a domain."; exit 1; fi

echo "2. Your ngrok authtoken (dashboard -> Your Authtoken)."
read -r -s -p "   Paste it here. It stays hidden, and only on this phone: " TOKEN
echo ""
TOKEN="$(printf "%s" "$TOKEN" | tr -d '[:space:]')"
if ! [[ "$TOKEN" =~ ^[A-Za-z0-9_-]{20,200}$ ]]; then echo "That is not an authtoken."; exit 1; fi

if [ ! -x ngrok ]; then
  echo "Downloading ngrok..."
  curl -fL --proto '=https' --proto-redir '=https' -o ngrok.tgz "$DOWNLOAD"
  tar -xzf ngrok.tgz ngrok
  rm -f ngrok.tgz
  chmod 700 ngrok
fi
if ! ./ngrok version; then echo "ERROR: ngrok does not run on this phone. Nothing was changed."; exit 1; fi

# Android has no DNS settings file, so ngrok is told which servers to ask.
# Its web panel, traffic recording and remote control are off: safer, and less work for the phone.
cat > ngrok.yml.new <<CONFIG
version: 3
agent:
  authtoken: $TOKEN
  web_addr: false
  inspect_db_size: -1
  remote_management: false
  update_check: false
  console_ui: false
  dns_resolver_ips: ["1.1.1.1", "8.8.8.8"]
  heartbeat_interval: 45s
  heartbeat_tolerance: 20s
  log: stdout
  log_level: warn
  log_format: logfmt
endpoints:
  - name: vanish
    url: https://$DOMAIN
    upstream:
      url: http://127.0.0.1:$PORT
CONFIG
unset TOKEN
if ! ./ngrok config check --config "$APP_DIR/ngrok.yml.new"; then rm -f ngrok.yml.new; echo "ERROR: ngrok refused these settings. Nothing was changed."; exit 1; fi
printf "%s" "$DOMAIN" > address
mv ngrok.yml.new ngrok.yml

"$APP_DIR/start.sh"
echo "Checking the address from the internet..."
for _ in $(seq 1 15); do
  if curl -fsS -m 5 "https://$DOMAIN/health" 2>/dev/null | grep -q '"status":"ok"'; then
    echo "WORKING: https://$DOMAIN"
    exit 0
  fi
  sleep 2
done
echo "NOT reachable yet. ngrok says:"
tail -n 8 tunnel.log
exit 1

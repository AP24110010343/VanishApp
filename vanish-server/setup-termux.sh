#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

APP_DIR="$HOME/vanish-server"
SRC_DIR="$(cd "$(dirname "$0")" && pwd)"

echo "=== Setting up Vanish Zero-Knowledge Relay Server v2 ==="
# Installs only what is missing, so a working server keeps the versions it has.
MISSING=()
command -v node >/dev/null 2>&1 || MISSING+=(nodejs-lts)
command -v cloudflared >/dev/null 2>&1 || MISSING+=(cloudflared)
command -v curl >/dev/null 2>&1 || MISSING+=(curl)
command -v pkill >/dev/null 2>&1 || MISSING+=(procps)
if [ "${#MISSING[@]}" -gt 0 ]; then
  pkg update -y
  pkg install -y "${MISSING[@]}"
fi

mkdir -p "$APP_DIR"
HAS_LIBRARIES=0
if [ -d "$APP_DIR/node_modules/socket.io" ]; then HAS_LIBRARIES=1; fi
# Run from the install folder itself there is nothing to copy (cp would fail on identical files)
if [ "$SRC_DIR" != "$(cd "$APP_DIR" && pwd)" ]; then
  if [ -f "$APP_DIR/server.js" ]; then
    OLD="$APP_DIR/backup-$(date +%Y%m%d-%H%M%S)"
    mkdir -p "$OLD"
    cp "$APP_DIR"/*.js "$APP_DIR"/*.sh "$APP_DIR"/package*.json "$OLD/" 2>/dev/null || true
    echo "The previous version is kept in $OLD"
  fi
  # The data folder (known users) is never touched.
  cp "$SRC_DIR/server.js" "$SRC_DIR"/{run,start,stop,status,link,url,setup-ngrok}.sh "$APP_DIR/"
  if [ "$HAS_LIBRARIES" -eq 0 ]; then cp "$SRC_DIR"/package*.json "$APP_DIR/"; fi
fi
chmod +x "$APP_DIR"/{run,start,stop,status,link,url,setup-ngrok}.sh

cd "$APP_DIR"
# Infected npm packages spread by running code while they are installed. Nothing here needs that.
export npm_config_ignore_scripts=true npm_config_fund=false
if [ "$HAS_LIBRARIES" -eq 0 ]; then
  # ci = exactly the versions and checksums in package-lock.json
  npm ci --omit=dev
elif ! node "$SRC_DIR/check-libraries.js" "$APP_DIR"; then
  echo "Updating libraries with known security holes..."
  # Push notifications may have been added by hand. Listed in package.json, npm keeps them.
  if [ -f node_modules/firebase-admin/package.json ]; then
    npm pkg set "dependencies.firebase-admin=^$(node -p "require('./node_modules/firebase-admin/package.json').version")"
  fi
  npm update --omit=dev || true
  node "$SRC_DIR/check-libraries.js" "$APP_DIR" || echo "WARNING: not updated. Connect to the internet and run this setup again."
fi

# Convenient 1-word commands in Termux: vanish-on / vanish-off / vanish-status
BIN_DIR="$PREFIX/bin"
ln -sf "$APP_DIR/start.sh" "$BIN_DIR/vanish-on"
ln -sf "$APP_DIR/stop.sh" "$BIN_DIR/vanish-off"
ln -sf "$APP_DIR/status.sh" "$BIN_DIR/vanish-status"
ln -sf "$APP_DIR/url.sh" "$BIN_DIR/url"
ln -sf "$APP_DIR/link.sh" "$BIN_DIR/vanish-link"
ln -sf "$APP_DIR/setup-ngrok.sh" "$BIN_DIR/setup-ngrok"

# Turns the server on when the phone starts. Needs the free Termux:Boot app, opened once.
mkdir -p "$HOME/.termux/boot"
cat > "$HOME/.termux/boot/vanish-server.sh" << 'EOF'
#!/data/data/com.termux/files/usr/bin/bash
"$HOME/vanish-server/start.sh"
EOF
chmod +x "$HOME/.termux/boot/vanish-server.sh"

# Optional home-screen shortcuts if Termux:Widget is installed
SHORTCUTS="$HOME/.shortcuts"
mkdir -p "$SHORTCUTS"
cat > "$SHORTCUTS/Server-ON.sh" << 'EOF'
#!/data/data/com.termux/files/usr/bin/bash
"$HOME/vanish-server/start.sh"
EOF
cat > "$SHORTCUTS/Server-OFF.sh" << 'EOF'
#!/data/data/com.termux/files/usr/bin/bash
"$HOME/vanish-server/stop.sh"
EOF
chmod +x "$SHORTCUTS/Server-ON.sh" "$SHORTCUTS/Server-OFF.sh"

# Only for the notification and copying the link, so the server must install without it, even with no internet.
if ! command -v termux-notification >/dev/null 2>&1; then
  pkg install -y termux-api >/dev/null 2>&1 || echo "Note: link notifications need 'pkg install termux-api' later."
fi

echo ""
echo "=== Setup complete! ==="
echo "Turn ON:     vanish-on"
echo "Turn OFF:    vanish-off   (kills server + tunnel + wake-lock completely)"
echo "Check state: vanish-status"
echo "Only the link: url          (turns the server on if it is off)"
echo "Permanent free address: setup-ngrok"

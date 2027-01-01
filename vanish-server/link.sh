#!/data/data/com.termux/files/usr/bin/bash
# Shows the link to paste in the app, and copies it.
LINK="$(cat "$HOME/vanish-server/link" 2>/dev/null)"
if [ -z "$LINK" ]; then
  echo "No link yet. If the server is on, it appears as soon as there is internet. If it is off: vanish-on"
  exit 1
fi
echo ""
echo "Paste this in Vanish on BOTH phones (tap the server bars -> Edit URL):"
echo ""
echo "   $LINK"
echo ""
if command -v termux-clipboard-set >/dev/null 2>&1; then
  timeout 5 termux-clipboard-set "$LINK" >/dev/null 2>&1 && echo "(Copied)"
fi
exit 0

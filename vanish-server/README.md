# Vanish Zero-Knowledge Relay Server (Protocol v2)

Minimal Node.js relay using only built-in `http` + `crypto` and `socket.io`. No database, no Express, and no plaintext logging.

## Termux + Cloudflare Tunnel Setup

1. Install dependencies in Termux:
   ```sh
   pkg update && pkg install -y nodejs cloudflared
   ```
2. Start the relay (binds to `127.0.0.1:3000` by default):
   ```sh
   cd vanish-server
   npm start
   # or: node server.js
   ```
3. Verify locally:
   ```sh
   curl http://127.0.0.1:3000/health
   # {"status":"ok","protocol":2}
   ```
4. Expose over HTTPS via Cloudflare Tunnel (in a second Termux session):
   ```sh
   cloudflared tunnel --url http://127.0.0.1:3000
   ```
   Copy the generated `https://*.trycloudflare.com` URL into the Vanish app's server URL setting.

## Automatic Restart and Links

`vanish-on` starts `run.sh`, which restarts the relay or the tunnel whenever one stops. After Wi-Fi loss `cloudflared` keeps
retrying with the same link. When Cloudflare has dropped that link, or after a restart, a new one is requested, copied and shown as a
notification (needs the Termux:API app). `url` prints only the link, starting the server first if it is off. The tunnel uses HTTP/2, because QUIC pings every second.

## Permanent Free Address (ngrok)

Quick Tunnels get a new address on every start. For one that never changes, run `setup-ngrok` once on the server phone.
It asks for the domain and authtoken of a free ngrok account and stores them only there (`ngrok.yml`, mode `0600`).

- `vanish-on` starts `run.sh`, which restarts the relay or the tunnel whenever one of them stops. ngrok itself reconnects after internet loss.
- With the Termux:Boot app installed and opened once, the server also starts when the phone does.
- Free plan: 1 GB out and 20,000 HTTP requests per month. ngrok sees the same as Cloudflare does: encrypted envelopes and connection metadata.

## Permanent URL Option — Tailscale Funnel (₹0, no domain, no card)

For a stable HTTPS URL without buying a domain or adding a payment card:

- Run the static ARM64 `tailscaled` binary in userspace mode (`--tun=userspace-networking`).
- Tailscale Funnel exposes public ports `443`, `8443`, or `10000` only (proxy to `http://127.0.0.1:3000`).
- Pick a random, boring node name — **never** use `"vanish"` or your real name (Let's Encrypt Certificate Transparency logs are public).
- Disable **key expiry** once for the node in the Tailscale admin console (default expiry is ~180 days).
- Expect **2–10 minutes** for day-1 DNS/certificate propagation.
- **Keep `~/.local/share/tailscale` intact** across OFF/ON cycles so TLS cert rate limits aren't tripped.
- Funnel throttles high bandwidth, which is fine for encrypted text messaging.

## Cloudflare Named Tunnel

- Hides your home IP on a free tunnel, but requires a domain with **full DNS delegation** to Cloudflare (free Dynamic DNS like DuckDNS alone won't work).

## Termux Reliability

- Android Settings → Apps → Termux → Battery saver → **No restrictions**.

## Environment Variables

| Variable | Default | Description |
| --- | --- | --- |
| `PORT` | `3000` | TCP port to listen on. |
| `HOST` | `127.0.0.1` | Bind address. Keep `127.0.0.1` behind Cloudflare Tunnel or Tailscale Funnel; set `0.0.0.0` only on a trusted LAN. |
| `PINNED_KEYS_FILE` | `data/pinned_keys.json` | Atomic JSON store for `userId -> ed25519PublicKeyB64` pins **only**. Set to `memory` to disable disk persistence. |
| `CLIENT_IP_HEADER` | unset | Header holding the real client IP: `cf-connecting-ip` behind Cloudflare Tunnel (`start.sh` sets it), `x-forwarded-for` behind ngrok (also set automatically) or Tailscale Funnel. Turns on per-IP limits. Set it only to a header your proxy always overwrites or appends to; otherwise clients can forge it. |

## Verification

```sh
node test_server.js
```

Runs unit checks for Ed25519 identity bundle/auth/delete verification and pinned-key persistence, plus live HTTP `/health`, `/i/:lookupId`, and Socket.IO WebSocket integration tests (including auth challenge-response, duplicate-socket replacement, cross-restart key-hijack rejection, FIFO offline queue flush, one-time invites, and graceful `SIGTERM` shutdown). Tests use `PINNED_KEYS_FILE=memory` or temp directories so `data/pinned_keys.json` is never polluted.

## Wake Modes

- **Ghost Mode (default):** Zero Google pings; messages arrive when the relay connection is open.
- **Normal Mode (future):** Optional FCM blank wake-up ping sent only when the recipient is sleeping/offline (never contains message content or sender identity).

## Security & Operational Notes

- **Zero-knowledge routing:** Only Double Ratchet v2 envelopes (≤ 128 KiB) are accepted. Messages, keys, IDs, and routing graphs are never logged.
- **Ed25519 authentication:** Every connection must sign a per-connection challenge nonce and present a valid self-signed `IdentityBundle` (v2). Existing `userId`s are pinned to their Ed25519 public key.
- **Public key persistence:** `PINNED_KEYS_FILE` stores public Ed25519 keys **only** (atomic temp-file + `0600` chmod + rename, parent dir `0700`; flushed on new user pin and `SIGINT`/`SIGTERM`). Set `PINNED_KEYS_FILE=memory` to keep pins purely in RAM. Invalid entries are skipped. A file that cannot be read at all is kept as `*.corrupt-<time>` and the relay starts empty; restore it quickly, because until then any `userId` can be claimed by a new key.
- **Ephemeral RAM state:** Chats, messages, offline queues, identity bundles, and invites are **never** written to disk (capped at `10,000` users, `100` offline messages per user, `5,000` and 64 MiB globally, 7-day TTL). Connected devices re-authenticate and re-upload signed identity bundles on reconnect.
- **Abuse controls:** Per-user sliding-window rate limiting (`40` events / `10s`, kept across reconnects), at most `1,000` connections and `300` new identities per hour, per-IP limits when `CLIENT_IP_HEADER` is set (`100` connections, `240` connection attempts per minute, `20` new identities per hour), JSON-only packets with bounded nesting, superseded sockets disconnected cleanly when a user re-authenticates, and graceful `SIGINT`/`SIGTERM` shutdown.

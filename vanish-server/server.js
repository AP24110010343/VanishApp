/**
 * Vanish Zero-Knowledge Relay Server (Protocol v2)
 *
 * Security upgrades over v1:
 *  - ZERO extra npm dependencies (uses Node built-in http + crypto + socket.io).
 *  - Ed25519 challenge-response auth on EVERY socket connection:
 *      prevents impersonating another userId or stealing offline queues.
 *  - Pins each userId to their Ed25519 public key (rejects unauthorized key hijacking).
 *  - Hard cap on registered users (MAX_USERS) to prevent unbounded memory DoS.
 *  - Cleanly disconnects superseded sockets when a user re-authenticates.
 *  - Verifies self-signed X25519+Ed25519 IdentityBundle signatures on upload.
 *  - Verifies Ed25519 signatures on remote delete_message requests.
 *  - Blocks spoofed senderId (enforces envelope sender === authenticated socket userId).
 *  - Strict payload size limits, per-socket sliding-window rate limiting, and TTL expiry.
 *  - Graceful SIGINT/SIGTERM shutdown for Termux + Cloudflare Tunnel deployments.
 *  - Zero-knowledge logging: never logs message contents, keys, or routing graphs.
 */
const fs = require("fs");
const http = require("http");
const net = require("net");
const path = require("path");
const crypto = require("crypto");
const { Server } = require("socket.io");
// Resolved through socket.io so it is always the exact copy the server itself uses.
const socketIoParser = require(require.resolve("socket.io-parser", { paths: [require.resolve("socket.io")] }));

const PORT = Number(process.env.PORT || 3000);
const HOST = process.env.HOST || "127.0.0.1";
const PINNED_KEYS_FILE =
    process.env.PINNED_KEYS_FILE === "memory"
        ? "memory"
        : process.env.PINNED_KEYS_FILE || path.join(__dirname, "data", "pinned_keys.json");
const MAX_PAYLOAD_BYTES = 128 * 1024;           // 128 KiB hard wire cap
const MAX_USERS = 10000;                        // Hard cap on pinned users/bundles
const MAX_OFFLINE_PER_USER = 100;               // Offline queue cap per user
const MAX_OFFLINE_PER_SENDER_PER_RECEIVER = 25; // Per-sender cap in one recipient's queue
const MAX_OFFLINE_TOTAL_PER_SENDER = 200;       // Global per-sender offline cap
const MAX_TOTAL_OFFLINE = 5000;                 // Global entry cap
const MAX_TOTAL_OFFLINE_BYTES = 64 * 1024 * 1024;      // Global offline memory budget
const MAX_OFFLINE_BYTES_PER_SENDER = 16 * 1024 * 1024; // One sender's share of that budget
const RETRY_FLUSH_BASE_MS = 5000;               // First re-delivery to a connected but silent client
const RETRY_FLUSH_MAX_MS = 60 * 1000;           // Re-delivery backoff ceiling
const MAX_PENDING_DELETES_PER_USER = 50;        // Signed deletes held for a briefly offline recipient
const MAX_TOTAL_PENDING_DELETES = 2000;
const CALL_REDELIVERY_MS = 35 * 1000;            // As long as a call rings
const MAX_RECENT_SIGNALS_PER_PAIR = 60;         // Signals kept from one caller to one recipient
const MAX_RECENT_SIGNALS_PER_USER = 240;
const MAX_RECENT_SIGNAL_BYTES = 40 * 1024;
const MAX_TOTAL_RECENT_SIGNAL_BYTES = 16 * 1024 * 1024;
const MAX_JSON_DEPTH = 12;                      // Deeper packets overflow socket.io's recursive encoder
const MAX_CONNECTIONS = 1000;                   // Global concurrent connection cap
const MAX_CONNECTIONS_PER_IP = 100;             // Generous: mobile carriers put many users behind one IP
const MAX_HANDSHAKES_PER_IP_PER_MIN = 240;
const MAX_NEW_PINS_PER_IP_PER_HOUR = 20;        // New identities one address may register
const MAX_NEW_PINS_PER_HOUR = 300;              // New identities the whole relay accepts
const MAX_TRACKED_IPS = 20000;
// Header holding the real client IP. Set ONLY to a header the proxy in front always overwrites.
// Unset = per-IP limits off (behind a tunnel every socket otherwise looks like 127.0.0.1).
const CLIENT_IP_HEADER = ["cf-connecting-ip", "x-forwarded-for"].includes(
    (process.env.CLIENT_IP_HEADER || "").toLowerCase()
)
    ? process.env.CLIENT_IP_HEADER.toLowerCase()
    : null;
const OFFLINE_TTL_MS = 7 * 24 * 60 * 60 * 1000; // 7-day auto-expiry
const DELIVERY_ACK_TIMEOUT_MS = 3000;           // 3s live delivery ACK timeout
const CHALLENGE_TTL_MS = 60 * 1000;             // 60s auth challenge window
const UNAUTH_TIMEOUT_MS = 15 * 1000;            // 15s idle auth timeout
const MAX_AUTH_FAILURES = 5;                    // Disconnect after 5 failed auth attempts
const DELETE_MAX_SKEW_MS = 5 * 60 * 1000;       // ±5m window for delete_message timestamp
const RATE_LIMIT_WINDOW_MS = 10 * 1000;         // 10s sliding window
const RATE_LIMIT_MAX_EVENTS = 40;               // max 40 send/delete/invite events per 10s
const RATE_LIMIT_MAX_ICE_EVENTS = 60;           // higher burst allowance for trickle ICE candidates per 10s
const CALL_ID_REGEX = /^[a-zA-Z0-9_-]{8,48}$/;
const MAX_SDP_BYTES = 32 * 1024;                // 32 KiB cap for SDP offers/answers
const MAX_ICE_BYTES = 4 * 1024;                 // 4 KiB cap for ICE candidates
const CALL_SIGNAL_MAX_SKEW_MS = 5 * 60 * 1000;  // ±5m window for call signal timestamps
const ALLOWED_MEDIA_TYPES = new Set(["audio", "video"]);
const ALLOWED_CALL_ACTIONS = new Set(["reject", "busy", "cancel", "end"]);
const LOOKUP_ID_REGEX = /^[A-Za-z0-9]{8,24}$/;
const MAX_INVITE_BLOB_BYTES = 16 * 1024;        // 16 KiB hard cap for invite blobs
const MIN_INVITE_TTL_MS = 10 * 1000;            // 10s min invite TTL
const MAX_INVITE_TTL_MS = 24 * 60 * 60 * 1000 + 60 * 1000; // 24h + 60s max invite TTL
const MAX_ACTIVE_INVITES_PER_CREATOR = 10;      // Max active invites per creator
const MAX_INVITE_RECORDS_PER_CREATOR = 50;      // Same, but counting used tombstones too
const MAX_INVITE_PIN_FAILURES = 5;              // Wrong PINs before an invite is destroyed
const MAX_TOTAL_INVITES = 2000;                 // Global invite store cap
const USED_INVITE_TOMBSTONE_MS = 10 * 60 * 1000; // Keep used tombstone for 10 min
const MAX_PENDING_ACCEPTED_PER_USER = 50;       // Offline queue cap for invite_accepted per user
const MAX_TOTAL_PENDING_ACCEPTED = 2000;        // Global offline queue cap for invite_accepted
const NEUTRAL_INVITE_HTML =
    "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">" +
    "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
    "<meta name=\"robots\" content=\"noindex,nofollow\">" +
    "<title>Invite</title></head>" +
    "<body><p>Open this code in your app.</p></body></html>";
const ED25519_SPKI_PREFIX = Buffer.from("302a300506032b6570032100", "hex");
const CANONICAL_B64_REGEX = /^[A-Za-z0-9+/]*={0,2}$/;

const server = http.createServer((req, res) => {
    const reqPath = (req.url || "/").split("?")[0];
    if (reqPath === "/health") {
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ status: "ok", protocol: 2 }));
        return;
    }
    if ((req.method === "GET" || req.method === "HEAD") && /^\/i\/[^/]+$/.test(reqPath)) {
        res.writeHead(200, {
            "Content-Type": "text/html; charset=utf-8",
            "Cache-Control": "no-store",
            "X-Content-Type-Options": "nosniff",
            "X-Robots-Tag": "noindex, nofollow",
            "Referrer-Policy": "no-referrer",
            "Content-Security-Policy": "default-src 'none'"
        });
        res.end(req.method === "HEAD" ? undefined : NEUTRAL_INVITE_HTML);
        return;
    }
    res.writeHead(404);
    res.end();
});

function exceedsDepth(value, maxDepth) {
    if (value === null || typeof value !== "object") return false;
    if (maxDepth <= 0) return true;
    for (const key of Object.keys(value)) {
        if (exceedsDepth(value[key], maxDepth - 1)) return true;
    }
    return false;
}

/**
 * The protocol is JSON text only. The stock decoder buffers binary attachments without any limit,
 * even before authentication, and passes on nesting deep enough to overflow the stack when relayed.
 * Throwing here makes socket.io close that one connection.
 */
class JsonOnlyDecoder extends socketIoParser.Decoder {
    add(obj) {
        if (typeof obj !== "string") throw new Error("binary frames are not supported");
        super.add(obj);
    }

    decodeString(str) {
        const type = Number(str.charAt(0));
        if (type === socketIoParser.PacketType.BINARY_EVENT || type === socketIoParser.PacketType.BINARY_ACK) {
            throw new Error("binary packets are not supported");
        }
        const packet = super.decodeString(str);
        if (exceedsDepth(packet.data, MAX_JSON_DEPTH)) throw new Error("packet nested too deeply");
        return packet;
    }
}

// Per-client-IP counters (memory only, never logged): ip -> { connections, minuteStart, handshakes, hourStart, pins }
const ipStats = new Map();
let pinHourStart = 0;
let pinsThisHour = 0;

function clientIpOf(req) {
    if (!CLIENT_IP_HEADER || !req) return null;
    const raw = req.headers[CLIENT_IP_HEADER];
    if (typeof raw !== "string") return null;
    // The nearest proxy appends the address it saw, so only the last entry can be trusted.
    const ip = raw.split(",").pop().trim().replace(/^::ffff:(?=\d+\.)/i, "");
    const version = net.isIP(ip);
    if (version === 0) return null;
    if (version === 4) return ip;
    // One IPv6 subscriber owns a whole /64, so count the network rather than the address.
    const [head, tail] = ip.toLowerCase().split("%")[0].split("::");
    const groups = head ? head.split(":") : [];
    if (tail !== undefined) {
        const tailGroups = tail ? tail.split(":") : [];
        while (groups.length + tailGroups.length < 8) groups.push("0");
        groups.push(...tailGroups);
    }
    return groups.slice(0, 4).map((g) => g.replace(/^0+(?=.)/, "")).join(":") + "::/64";
}

function sweepIpStats(now = Date.now()) {
    for (const [ip, stats] of ipStats) {
        if (stats.connections <= 0 && now - stats.minuteStart > 60 * 1000 && now - stats.hourStart > 60 * 60 * 1000) {
            ipStats.delete(ip);
        }
    }
}

function ipStatsFor(ip, now = Date.now()) {
    let stats = ipStats.get(ip);
    if (!stats) {
        if (ipStats.size >= MAX_TRACKED_IPS) ipStats.delete(ipStats.keys().next().value);
        stats = { connections: 0, minuteStart: now, handshakes: 0, hourStart: 0, pins: 0 };
        ipStats.set(ip, stats);
    }
    if (now - stats.minuteStart > 60 * 1000) {
        stats.minuteStart = now;
        stats.handshakes = 0;
    }
    if (now - stats.hourStart > 60 * 60 * 1000) stats.pins = 0;
    return stats;
}

function allowHandshake(req, callback) {
    if (io.engine.clientsCount >= MAX_CONNECTIONS) return callback("busy", false);
    const ip = clientIpOf(req);
    if (ip) {
        const stats = ipStatsFor(ip);
        stats.handshakes += 1;
        if (stats.connections >= MAX_CONNECTIONS_PER_IP || stats.handshakes > MAX_HANDSHAKES_PER_IP_PER_MIN) {
            return callback("busy", false);
        }
    }
    callback(null, true);
}

/** Registering identities is free, so without a limit one client can fill MAX_USERS for good. */
function allowNewPin(req, now = Date.now()) {
    if (now - pinHourStart > 60 * 60 * 1000) {
        pinHourStart = now;
        pinsThisHour = 0;
    }
    if (pinsThisHour >= MAX_NEW_PINS_PER_HOUR) return false;
    const ip = clientIpOf(req);
    if (ip) {
        const stats = ipStatsFor(ip, now);
        if (stats.pins >= MAX_NEW_PINS_PER_IP_PER_HOUR) return false;
        if (stats.pins === 0) stats.hourStart = now;
        stats.pins += 1;
    }
    pinsThisHour += 1;
    return true;
}

const io = new Server(server, {
    parser: { ...socketIoParser, Decoder: JsonOnlyDecoder },
    allowRequest: allowHandshake,
    connectTimeout: UNAUTH_TIMEOUT_MS,
    maxHttpBufferSize: MAX_PAYLOAD_BYTES,
    cors: { origin: false },
    allowEIO3: false,
    pingInterval: 45000, // every ping wakes both phones, and the apps notice a changed network by themselves
    pingTimeout: 20000
});

io.engine.on("connection", (conn) => {
    const ip = clientIpOf(conn.request);
    if (!ip) return;
    const stats = ipStatsFor(ip);
    stats.connections += 1;
    conn.once("close", () => {
        stats.connections -= 1;
    });
});

// In-memory zero-knowledge relay state (only userId -> Ed25519 public key is persisted)
const activeSockets = new Map();       // userId -> socket.id
const pinnedUserKeys = new Map();      // userId -> ed25519PublicKeyB64
let pinnedKeysDirty = false;
const identityBundles = new Map();     // userId -> signed IdentityBundle
const offlineMessages = new Map();     // receiverId -> [{ senderId, data, bytes, expiresAt }]
const offlineCountBySender = new Map(); // senderId -> total queued entries
const offlineBytesBySender = new Map(); // senderId -> total queued bytes
let totalOfflineCount = 0;
let totalOfflineBytes = 0;
const flushingSockets = new WeakSet(); // sockets with an offline flush in progress
const retryFlushes = new Map();        // userId -> { timer, attempts } while connected with undelivered messages
const pendingDeletes = new Map();      // receiverId -> [{ data, expiresAt }]
let totalPendingDeletes = 0;
const recentCallSignals = new Map();
let totalRecentSignalBytes = 0;
const userLimiters = new Map();        // userId -> { event, ice, lastUsed }, shared across reconnects
// One-time invite store: lookupId -> { creatorUserId, sealedBlob, expiresAtMs, used, tombstoneExpiresAt, pinHashB64, pinFailures }
const invites = new Map();
// Undelivered invite_accepted: creatorUserId -> [{ lookupId, sealedAcceptBlob, expiresAt, sentOn, heartbeats }]
const pendingAcceptedInvites = new Map();
let totalPendingAcceptedCount = 0;
// In-memory FCM wake-up tokens (NEVER persisted, NEVER logged)
const fcmTokens = new Map();           // userId -> fcmToken
const WAKE_PING_COOLDOWN_MS = 5000;
const CALL_WAKE_COOLDOWN_MS = 3000;
const lastWakePingByUser = new Map();  // userId -> timestampMs
const lastCallWakeByUser = new Map();  // userId -> timestampMs (calls skip the message cooldown, not this one)
let customWakePingSender = null;
let firebaseMessaging = null;
let firebaseInitAttempted = false;
let firebaseEnabled = false;

function isValidFcmToken(token) {
    return typeof token === "string" && token.length >= 20 && token.length <= 4096 && !/\s/.test(token);
}

function resolveFirebaseServiceAccountPath() {
    const candidates = [
        process.env.FIREBASE_SERVICE_ACCOUNT,
        path.join(__dirname, "data", "firebase-service-account.json"),
        path.join(__dirname, "firebase-service-account.json")
    ];
    for (const candidate of candidates) {
        if (typeof candidate === "string" && candidate.length > 0) {
            try {
                if (fs.existsSync(candidate) && fs.statSync(candidate).isFile()) {
                    return candidate;
                }
            } catch {
                // ignore stat errors
            }
        }
    }
    return null;
}

function initFirebaseMessaging() {
    if (firebaseInitAttempted) return firebaseMessaging;
    firebaseInitAttempted = true;
    const serviceAccountPath = resolveFirebaseServiceAccountPath();
    if (!serviceAccountPath) {
        firebaseEnabled = false;
        return null;
    }
    try {
        const serviceAccount = JSON.parse(fs.readFileSync(serviceAccountPath, "utf8"));
        // Support modern modular firebase-admin (v12/v13/v14+) first, with legacy fallback.
        try {
            const { initializeApp, cert, getApps } = require("firebase-admin/app");
            const { getMessaging } = require("firebase-admin/messaging");
            const apps = getApps();
            const app = apps.length > 0 ? apps[0] : initializeApp({ credential: cert(serviceAccount) });
            firebaseMessaging = getMessaging(app);
            firebaseEnabled = true;
            return firebaseMessaging;
        } catch {
            const admin = require("firebase-admin");
            if (!admin.apps || admin.apps.length === 0) {
                admin.initializeApp({
                    credential: admin.credential.cert(serviceAccount)
                });
            }
            firebaseMessaging = admin.messaging();
            firebaseEnabled = true;
            return firebaseMessaging;
        }
    } catch (err) {
        // Never print the message: JSON.parse errors quote the file, which holds a private key.
        console.warn("FCM init failed:", (err && (err.code || err.name)) || "unknown error");
        firebaseMessaging = null;
        firebaseEnabled = false;
        return null;
    }
}

function setWakePingSender(fn) {
    customWakePingSender = typeof fn === "function" ? fn : null;
}

function clearWakeCooldown(userId) {
    lastWakePingByUser.delete(userId);
    lastCallWakeByUser.delete(userId);
}

function isPermanentFcmError(err) {
    const code = err && (err.code || (err.errorInfo && err.errorInfo.code));
    return (
        code === "messaging/registration-token-not-registered" ||
        code === "registration-token-not-registered" ||
        code === "messaging/invalid-registration-token" ||
        code === "invalid-registration-token"
    );
}

function sendWakePing(userId, options) {
    const token = fcmTokens.get(userId);
    if (!token) return false;
    const now = Date.now();
    const force = Boolean(options && options.force === true);
    const lastSentMap = force ? lastCallWakeByUser : lastWakePingByUser;
    if (now - (lastSentMap.get(userId) || 0) < (force ? CALL_WAKE_COOLDOWN_MS : WAKE_PING_COOLDOWN_MS)) {
        return false;
    }
    const messaging = customWakePingSender ? null : initFirebaseMessaging();
    const sender = customWakePingSender || (messaging ? (payload) => messaging.send(payload) : null);
    if (!sender) return false;
    lastWakePingByUser.set(userId, now);
    if (force) lastCallWakeByUser.set(userId, now);
    const payload = {
        token,
        data: { type: "wake" },
        android: { priority: "high" }
    };
    try {
        const res = sender(payload);
        if (res && typeof res.then === "function") {
            res.catch((err) => {
                if (isPermanentFcmError(err) && fcmTokens.get(userId) === token) {
                    fcmTokens.delete(userId);
                    clearWakeCooldown(userId);
                }
            });
        }
        return true;
    } catch (err) {
        if (isPermanentFcmError(err) && fcmTokens.get(userId) === token) {
            fcmTokens.delete(userId);
            clearWakeCooldown(userId);
        }
        return false;
    }
}

function isCanonicalBase64(str, expectedByteLength) {
    if (typeof str !== "string" || str.length === 0 || str.length % 4 !== 0) return false;
    if (!CANONICAL_B64_REGEX.test(str)) return false;
    const buf = Buffer.from(str, "base64");
    if (expectedByteLength !== undefined && buf.length !== expectedByteLength) return false;
    return buf.toString("base64") === str;
}

/** Moves an unusable pin file aside; the next save would otherwise overwrite every pin in it. */
function setAsidePinnedKeysFile(filePath) {
    try {
        fs.renameSync(filePath, `${filePath}.corrupt-${Date.now()}`);
        console.warn("Warning: it was kept as *.corrupt-<time>. Until it is restored, any userId can be claimed again.");
    } catch {
        console.warn("Warning: the unusable pinned keys file could not be moved aside.");
    }
}

function loadPinnedKeysFromDisk(filePath = PINNED_KEYS_FILE, targetMap = pinnedUserKeys) {
    targetMap.clear();
    if (!filePath || filePath === "memory") {
        return { loaded: 0, skipped: 0 };
    }
    let raw;
    try {
        raw = fs.readFileSync(filePath, "utf8");
    } catch (err) {
        if (err && err.code === "ENOENT") {
            return { loaded: 0, skipped: 0 };
        }
        console.warn("Warning: failed to read pinned keys file; starting empty.");
        setAsidePinnedKeysFile(filePath);
        return { loaded: 0, skipped: 0 };
    }

    let parsed;
    try {
        parsed = JSON.parse(raw);
    } catch {
        console.warn("Warning: pinned keys file is corrupt; starting empty.");
        setAsidePinnedKeysFile(filePath);
        return { loaded: 0, skipped: 0 };
    }

    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        console.warn("Warning: pinned keys file format is invalid; starting empty.");
        setAsidePinnedKeysFile(filePath);
        return { loaded: 0, skipped: 0 };
    }

    let loaded = 0;
    let skipped = 0;
    for (const [userId, pubB64] of Object.entries(parsed)) {
        if (!isValidId(userId) || !isCanonicalBase64(pubB64, 32)) {
            skipped += 1;
            continue;
        }
        if (!targetMap.has(userId) && targetMap.size >= MAX_USERS) {
            skipped += 1;
            continue;
        }
        targetMap.set(userId, pubB64);
        loaded += 1;
    }
    return { loaded, skipped };
}

function savePinnedKeysToDisk(filePath = PINNED_KEYS_FILE, sourceMap = pinnedUserKeys) {
    if (!filePath || filePath === "memory") {
        return false;
    }
    const obj = Object.create(null);
    for (const [userId, pubB64] of sourceMap.entries()) {
        if (isValidId(userId) && isCanonicalBase64(pubB64, 32)) {
            obj[userId] = pubB64;
        }
    }
    const tmpPath = `${filePath}.tmp.${process.pid}`;
    try {
        const dir = path.dirname(filePath);
        fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
        // flush = fsync before the rename, or a phone losing power can end up with an empty file
        fs.writeFileSync(tmpPath, JSON.stringify(obj), { encoding: "utf8", mode: 0o600, flush: true });
        fs.chmodSync(tmpPath, 0o600);
        fs.renameSync(tmpPath, filePath);
        return true;
    } catch {
        try {
            if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath);
        } catch {
            // ignore cleanup errors
        }
        console.warn("Warning: failed to save pinned keys file.");
        return false;
    }
}

function verifyEd25519Raw(ed25519PubB64, payloadBuffer, signatureB64) {
    try {
        if (!isCanonicalBase64(ed25519PubB64, 32) || !isCanonicalBase64(signatureB64, 64)) return false;
        const rawPub = Buffer.from(ed25519PubB64, "base64");
        const sig = Buffer.from(signatureB64, "base64");
        const spkiDer = Buffer.concat([ED25519_SPKI_PREFIX, rawPub]);
        const pubKey = crypto.createPublicKey({ key: spkiDer, format: "der", type: "spki" });
        return crypto.verify(null, payloadBuffer, pubKey, sig);
    } catch {
        return false;
    }
}

function verifyIdentityBundle(bundle) {
    if (!bundle || bundle.version !== 2) return false;
    const {
        userId,
        x25519PublicKeyB64,
        ed25519PublicKeyB64,
        ratchetPublicKeyB64,
        timestampMs,
        signatureB64
    } = bundle;
    if (
        !isValidId(userId) ||
        !isCanonicalBase64(x25519PublicKeyB64, 32) ||
        !isCanonicalBase64(ed25519PublicKeyB64, 32) ||
        !isCanonicalBase64(ratchetPublicKeyB64, 32) ||
        !isCanonicalBase64(signatureB64, 64)
    ) {
        return false;
    }
    if (!Number.isSafeInteger(timestampMs)) return false;
    const canonical = `VANISH-IDENTITY-V2|${userId}|${x25519PublicKeyB64}|${ed25519PublicKeyB64}|${ratchetPublicKeyB64}|${timestampMs}`;
    return verifyEd25519Raw(ed25519PublicKeyB64, Buffer.from(canonical, "utf8"), signatureB64);
}

/** Keeps only the signed fields, so a bundle cannot carry extra data into memory and out to peers. */
function pickIdentityBundle(bundle) {
    return {
        version: bundle.version,
        userId: bundle.userId,
        x25519PublicKeyB64: bundle.x25519PublicKeyB64,
        ed25519PublicKeyB64: bundle.ed25519PublicKeyB64,
        ratchetPublicKeyB64: bundle.ratchetPublicKeyB64,
        timestampMs: bundle.timestampMs,
        signatureB64: bundle.signatureB64
    };
}

function verifyAuthResponse(payload, expectedNonce) {
    const { userId, nonce, signatureB64, bundle } = payload || {};
    if (
        !isValidId(userId) ||
        !isCanonicalBase64(expectedNonce, 32) ||
        !isCanonicalBase64(nonce, 32) ||
        !crypto.timingSafeEqual(Buffer.from(nonce, "utf8"), Buffer.from(expectedNonce, "utf8"))
    ) {
        return { ok: false, error: "invalid_challenge" };
    }
    if (!verifyIdentityBundle(bundle) || bundle.userId !== userId) {
        return { ok: false, error: "invalid_bundle" };
    }
    if (!isCanonicalBase64(signatureB64, 64)) {
        return { ok: false, error: "invalid_signature" };
    }
    const authCanonical = `VANISH-AUTH-V2|${userId}|${nonce}|${bundle.x25519PublicKeyB64}|${bundle.ed25519PublicKeyB64}`;
    if (!verifyEd25519Raw(bundle.ed25519PublicKeyB64, Buffer.from(authCanonical, "utf8"), signatureB64)) {
        return { ok: false, error: "invalid_signature" };
    }
    return { ok: true, userId, bundle: pickIdentityBundle(bundle) };
}

function verifyDeleteRequest(data, authenticatedUserId, ed25519PubB64) {
    const { to, from, messageId, timestampMs, signatureB64 } = data || {};
    if (
        !isValidId(to) ||
        from !== authenticatedUserId ||
        !isValidId(messageId) ||
        !Number.isSafeInteger(timestampMs)
    ) {
        return { ok: false, error: "invalid_delete" };
    }
    if (Math.abs(Date.now() - timestampMs) > DELETE_MAX_SKEW_MS) {
        return { ok: false, error: "invalid_timestamp" };
    }
    if (!isCanonicalBase64(ed25519PubB64, 32) || !isCanonicalBase64(signatureB64, 64)) {
        return { ok: false, error: "invalid_signature" };
    }
    const canonical = `VANISH-DELETE-V2|${from}|${to}|${messageId}|${timestampMs}`;
    if (!verifyEd25519Raw(ed25519PubB64, Buffer.from(canonical, "utf8"), signatureB64)) {
        return { ok: false, error: "invalid_signature" };
    }
    return { ok: true, to };
}

const DTLS_FINGERPRINT_REGEX = /^a=fingerprint:sha-256 (?:[0-9A-Fa-f]{2}:){31}[0-9A-Fa-f]{2}\r?$/m;

function sha256Hex(str) {
    return crypto.createHash("sha256").update(str, "utf8").digest("hex");
}

function verifyCallSignal(type, data, pinnedEd25519KeyB64) {
    if (!data || typeof data !== "object") {
        return { ok: false, error: "invalid_signal" };
    }
    const { callId, from, to, timestamp, signatureB64 } = data;
    if (!isValidId(from) || !isValidId(to) || from === to) {
        return { ok: false, error: "invalid_routing" };
    }
    if (typeof callId !== "string" || !CALL_ID_REGEX.test(callId)) {
        return { ok: false, error: "invalid_call_id" };
    }
    if (!Number.isSafeInteger(timestamp)) {
        return { ok: false, error: "invalid_timestamp" };
    }
    if (Math.abs(Date.now() - timestamp) > CALL_SIGNAL_MAX_SKEW_MS) {
        return { ok: false, error: "invalid_timestamp" };
    }

    let canonical;
    if (type === "offer") {
        const { mediaType, sdp } = data;
        if (!ALLOWED_MEDIA_TYPES.has(mediaType)) {
            return { ok: false, error: "invalid_media_type" };
        }
        if (typeof sdp !== "string" || sdp.length === 0 || Buffer.byteLength(sdp, "utf8") > MAX_SDP_BYTES) {
            return { ok: false, error: "invalid_sdp" };
        }
        if (!DTLS_FINGERPRINT_REGEX.test(sdp)) {
            return { ok: false, error: "missing_fingerprint" };
        }
        canonical = `vanish-call-v1|offer|${callId}|${from}|${to}|${mediaType}|${timestamp}|${sha256Hex(sdp)}`;
    } else if (type === "answer") {
        const { sdp } = data;
        if (typeof sdp !== "string" || sdp.length === 0 || Buffer.byteLength(sdp, "utf8") > MAX_SDP_BYTES) {
            return { ok: false, error: "invalid_sdp" };
        }
        if (!DTLS_FINGERPRINT_REGEX.test(sdp)) {
            return { ok: false, error: "missing_fingerprint" };
        }
        canonical = `vanish-call-v1|answer|${callId}|${from}|${to}|${timestamp}|${sha256Hex(sdp)}`;
    } else if (type === "ice") {
        const { candidate } = data;
        if (
            typeof candidate !== "string" ||
            candidate.length === 0 ||
            Buffer.byteLength(candidate, "utf8") > MAX_ICE_BYTES
        ) {
            return { ok: false, error: "invalid_ice" };
        }
        canonical = `vanish-call-v1|ice|${callId}|${from}|${to}|${timestamp}|${sha256Hex(candidate)}`;
    } else if (type === "control") {
        const { action } = data;
        if (!ALLOWED_CALL_ACTIONS.has(action)) {
            return { ok: false, error: "invalid_action" };
        }
        canonical = `vanish-call-v1|end|${callId}|${from}|${to}|${action}|${timestamp}`;
    } else {
        return { ok: false, error: "invalid_signal_type" };
    }

    if (!isCanonicalBase64(pinnedEd25519KeyB64, 32) || !isCanonicalBase64(signatureB64, 64)) {
        return { ok: false, error: "invalid_signature" };
    }
    if (!verifyEd25519Raw(pinnedEd25519KeyB64, Buffer.from(canonical, "utf8"), signatureB64)) {
        return { ok: false, error: "invalid_signature" };
    }
    return { ok: true, to };
}

function isValidId(id) {
    return typeof id === "string" && id.length >= 4 && id.length <= 64 && /^[A-Za-z0-9_-]+$/.test(id);
}

function isValidLookupId(id) {
    return typeof id === "string" && LOOKUP_ID_REGEX.test(id);
}

function isValidInviteBlob(blob) {
    return (
        typeof blob === "string" &&
        blob.length > 0 &&
        Buffer.byteLength(blob, "utf8") <= MAX_INVITE_BLOB_BYTES
    );
}

function canQueuePendingAcceptedInvite(creatorUserId) {
    if (totalPendingAcceptedCount >= MAX_TOTAL_PENDING_ACCEPTED) return false;
    const queue = pendingAcceptedInvites.get(creatorUserId);
    if (queue && queue.length >= MAX_PENDING_ACCEPTED_PER_USER) return false;
    return true;
}

function queuePendingAcceptedInvite(creatorUserId, payload, now = Date.now()) {
    if (!canQueuePendingAcceptedInvite(creatorUserId)) {
        return { ok: false, error: "server_full" };
    }
    let queue = pendingAcceptedInvites.get(creatorUserId);
    if (!queue) {
        queue = [];
        pendingAcceptedInvites.set(creatorUserId, queue);
    }
    queue.push({
        lookupId: payload.lookupId,
        sealedAcceptBlob: payload.sealedAcceptBlob,
        expiresAt: now + OFFLINE_TTL_MS,
        sentOn: null,
        heartbeats: 0
    });
    totalPendingAcceptedCount += 1;
    return { ok: true };
}

/**
 * The client does not acknowledge invite_accepted, and the invite is already spent, so an event lost on
 * a dead connection could never be repeated. Entries therefore stay queued until that connection proves
 * it is alive (see confirmPendingAcceptedInvites); clients ignore a repeated lookupId.
 */
function flushPendingAcceptedInvites(userId, socket, now = Date.now()) {
    const queue = pendingAcceptedInvites.get(userId);
    if (!queue) return;
    for (const entry of queue) {
        if (entry.expiresAt > now && entry.sentOn !== socket.id) {
            entry.sentOn = socket.id;
            entry.heartbeats = 0;
            socket.emit("invite_accepted", {
                lookupId: entry.lookupId,
                sealedAcceptBlob: entry.sealedAcceptBlob
            });
        }
    }
}

/**
 * Called on each heartbeat reply. The first reply may answer a ping sent before the event; the second
 * cannot, and frames arrive in order, so after two the client has received it.
 */
function confirmPendingAcceptedInvites(userId, socketId) {
    const queue = pendingAcceptedInvites.get(userId);
    if (!queue) return;
    const remaining = queue.filter((entry) => {
        if (entry.sentOn !== socketId) return true;
        entry.heartbeats += 1;
        return entry.heartbeats < 2;
    });
    totalPendingAcceptedCount = Math.max(0, totalPendingAcceptedCount - (queue.length - remaining.length));
    if (remaining.length === 0) pendingAcceptedInvites.delete(userId);
    else pendingAcceptedInvites.set(userId, remaining);
}

function countActiveInvitesForCreator(creatorUserId, now = Date.now()) {
    let count = 0;
    for (const invite of invites.values()) {
        if (!invite.used && invite.expiresAtMs > now && invite.creatorUserId === creatorUserId) {
            count += 1;
        }
    }
    return count;
}

/** Includes used invites: create + accept in a loop would otherwise fill the global store with tombstones. */
function countInviteRecordsForCreator(creatorUserId) {
    let count = 0;
    for (const invite of invites.values()) {
        if (invite.creatorUserId === creatorUserId) count += 1;
    }
    return count;
}

function sweepExpiredInvites(now = Date.now()) {
    for (const [lookupId, invite] of invites.entries()) {
        if (invite.used) {
            if (invite.tombstoneExpiresAt <= now) {
                invites.delete(lookupId);
            }
        } else if (invite.expiresAtMs <= now) {
            invites.delete(lookupId);
        }
    }
    for (const [uid, queue] of pendingAcceptedInvites.entries()) {
        const alive = [];
        for (const entry of queue) {
            if (entry.expiresAt > now) {
                alive.push(entry);
            } else {
                totalPendingAcceptedCount = Math.max(0, totalPendingAcceptedCount - 1);
            }
        }
        if (alive.length === 0) pendingAcceptedInvites.delete(uid);
        else pendingAcceptedInvites.set(uid, alive);
    }
}

/** Ends an invite for good, leaving only a short note that it was used. */
function burnInvite(invite, now) {
    invite.used = true;
    delete invite.sealedBlob;
    invite.tombstoneExpiresAt = now + USED_INVITE_TOMBSTONE_MS;
}

/**
 * A 4-digit PIN has only 10,000 possibilities, so whoever holds the link could try them all on their own
 * computer once they have the sealed blob. The blob is therefore handed out only for the right PIN, and a few
 * wrong ones destroy the invite. The proof also depends on the secret in the link, which this server never
 * sees, so the server can't work out the PIN either.
 *
 * @returns the error to report, or null if the invite may be used
 */
function checkInvitePin(invite, pinProofB64, now) {
    if (!invite.pinHashB64) return null;
    if (pinProofB64 === undefined || pinProofB64 === null) return "pin_required";
    if (isCanonicalBase64(pinProofB64, 32)) {
        const hash = crypto.createHash("sha256").update(Buffer.from(pinProofB64, "base64")).digest();
        if (crypto.timingSafeEqual(hash, Buffer.from(invite.pinHashB64, "base64"))) return null;
    }
    invite.pinFailures += 1;
    if (invite.pinFailures < MAX_INVITE_PIN_FAILURES) return "wrong_pin";
    burnInvite(invite, now);
    return "too_many_wrong_pins";
}

function createInviteRecord(creatorUserId, payload, now = Date.now()) {
    const { lookupId, sealedBlob, expiresAtMs, pinHashB64 } = payload || {};
    if (!isValidLookupId(lookupId)) {
        return { status: "error", error: "invalid_lookup_id" };
    }
    if (!isValidInviteBlob(sealedBlob)) {
        return { status: "error", error: "invalid_blob" };
    }
    if (pinHashB64 !== undefined && !isCanonicalBase64(pinHashB64, 32)) {
        return { status: "error", error: "invalid_pin_hash" };
    }
    if (
        !Number.isSafeInteger(expiresAtMs) ||
        expiresAtMs < now + MIN_INVITE_TTL_MS ||
        expiresAtMs > now + MAX_INVITE_TTL_MS
    ) {
        return { status: "error", error: "invalid_expiry" };
    }
    const existing = invites.get(lookupId);
    if (existing) {
        const existingExpired =
            (!existing.used && existing.expiresAtMs <= now) ||
            (existing.used && existing.tombstoneExpiresAt <= now);
        if (!existingExpired) {
            return { status: "error", error: "lookup_id_exists" };
        }
        invites.delete(lookupId);
    }
    if (countActiveInvitesForCreator(creatorUserId, now) >= MAX_ACTIVE_INVITES_PER_CREATOR) {
        return { status: "error", error: "invite_limit_exceeded" };
    }
    if (countInviteRecordsForCreator(creatorUserId) >= MAX_INVITE_RECORDS_PER_CREATOR) {
        sweepExpiredInvites(now);
        if (countInviteRecordsForCreator(creatorUserId) >= MAX_INVITE_RECORDS_PER_CREATOR) {
            return { status: "error", error: "invite_limit_exceeded" };
        }
    }
    if (invites.size >= MAX_TOTAL_INVITES) {
        sweepExpiredInvites(now);
        if (invites.size >= MAX_TOTAL_INVITES) {
            return { status: "error", error: "server_full" };
        }
    }
    invites.set(lookupId, {
        creatorUserId,
        sealedBlob,
        expiresAtMs,
        used: false,
        tombstoneExpiresAt: 0,
        pinHashB64,
        pinFailures: 0
    });
    return pinHashB64 === undefined ? { status: "ok", expiresAtMs } : { status: "ok", expiresAtMs, pinProtected: true };
}

function peekInviteRecord(lookupId, now = Date.now(), pinProofB64 = undefined) {
    if (!isValidLookupId(lookupId)) {
        return { status: "error", error: "not_found" };
    }
    const invite = invites.get(lookupId);
    if (!invite) {
        return { status: "error", error: "not_found" };
    }
    if (invite.used) {
        if (invite.tombstoneExpiresAt <= now) {
            invites.delete(lookupId);
            return { status: "error", error: "not_found" };
        }
        return { status: "error", error: "already_used" };
    }
    if (invite.expiresAtMs <= now) {
        delete invite.sealedBlob;
        return { status: "error", error: "expired" };
    }
    const pinError = checkInvitePin(invite, pinProofB64, now);
    if (pinError) return { status: "error", error: pinError };
    return {
        status: "ok",
        sealedBlob: invite.sealedBlob,
        expiresAtMs: invite.expiresAtMs
    };
}

function acceptInviteRecord(lookupId, sealedAcceptBlob, isCreatorOnlineFn, now = Date.now(), pinProofB64 = undefined) {
    if (!isValidLookupId(lookupId)) {
        return { status: "error", error: "not_found" };
    }
    if (!isValidInviteBlob(sealedAcceptBlob)) {
        return { status: "error", error: "invalid_blob" };
    }
    const invite = invites.get(lookupId);
    if (!invite) {
        return { status: "error", error: "not_found" };
    }
    if (invite.used) {
        if (invite.tombstoneExpiresAt <= now) {
            invites.delete(lookupId);
            return { status: "error", error: "not_found" };
        }
        return { status: "error", error: "already_used" };
    }
    if (invite.expiresAtMs <= now) {
        delete invite.sealedBlob;
        return { status: "error", error: "expired" };
    }
    const pinError = checkInvitePin(invite, pinProofB64, now);
    if (pinError) return { status: "error", error: pinError };

    const creatorUserId = invite.creatorUserId;
    const creatorOnline = Boolean(isCreatorOnlineFn(creatorUserId));
    if (!creatorOnline && !canQueuePendingAcceptedInvite(creatorUserId)) {
        return { status: "error", error: "server_full" };
    }

    // Atomic single-use transition (no await between validation and mutation)
    burnInvite(invite, now);

    return {
        status: "accepted",
        creatorUserId,
        creatorOnline,
        payload: { lookupId, sealedAcceptBlob }
    };
}

function decrementSenderCount(senderId) {
    const next = (offlineCountBySender.get(senderId) || 0) - 1;
    if (next <= 0) offlineCountBySender.delete(senderId);
    else offlineCountBySender.set(senderId, next);
}

/** Returns a removed queue entry's count and bytes to its sender's quota and the global budget. */
function releaseOfflineEntry(entry) {
    totalOfflineCount = Math.max(0, totalOfflineCount - 1);
    totalOfflineBytes = Math.max(0, totalOfflineBytes - entry.bytes);
    decrementSenderCount(entry.senderId);
    const bytesLeft = (offlineBytesBySender.get(entry.senderId) || 0) - entry.bytes;
    if (bytesLeft <= 0) offlineBytesBySender.delete(entry.senderId);
    else offlineBytesBySender.set(entry.senderId, bytesLeft);
}

function queueOffline(receiverId, senderId, data) {
    const bytes = Buffer.byteLength(JSON.stringify(data), "utf8");
    if (totalOfflineCount >= MAX_TOTAL_OFFLINE || totalOfflineBytes + bytes > MAX_TOTAL_OFFLINE_BYTES) {
        return { ok: false, error: "server_full" };
    }
    const senderTotal = offlineCountBySender.get(senderId) || 0;
    const senderBytes = offlineBytesBySender.get(senderId) || 0;
    if (senderTotal >= MAX_OFFLINE_TOTAL_PER_SENDER || senderBytes + bytes > MAX_OFFLINE_BYTES_PER_SENDER) {
        return { ok: false, error: "sender_quota_exceeded" };
    }
    let queue = offlineMessages.get(receiverId);
    if (!queue) {
        queue = [];
        offlineMessages.set(receiverId, queue);
    }
    if (queue.length >= MAX_OFFLINE_PER_USER) return { ok: false, error: "recipient_queue_full" };
    let senderForReceiver = 0;
    for (const entry of queue) {
        if (entry.senderId === senderId) senderForReceiver += 1;
    }
    if (senderForReceiver >= MAX_OFFLINE_PER_SENDER_PER_RECEIVER) {
        return { ok: false, error: "sender_quota_exceeded" };
    }
    queue.push({ senderId, data, bytes, expiresAt: Date.now() + OFFLINE_TTL_MS, inFlight: false });
    offlineCountBySender.set(senderId, senderTotal + 1);
    offlineBytesBySender.set(senderId, senderBytes + bytes);
    totalOfflineCount += 1;
    totalOfflineBytes += bytes;
    return { ok: true };
}

function removeOfflineEntry(userId, entry) {
    const queue = offlineMessages.get(userId);
    if (!queue) return false;
    const idx = queue.indexOf(entry);
    if (idx === -1) return false;
    queue.splice(idx, 1);
    releaseOfflineEntry(entry);
    if (queue.length === 0) offlineMessages.delete(userId);
    return true;
}

function getActiveSocket(userId) {
    const socketId = activeSockets.get(userId);
    return (socketId && io.sockets.sockets.get(socketId)) || null;
}

function cancelRetryFlush(userId) {
    const retry = retryFlushes.get(userId);
    if (!retry) return;
    clearTimeout(retry.timer);
    retryFlushes.delete(userId);
}

/** Tries again, with backoff, for a client that stays connected but did not acknowledge a message. */
function scheduleRetryFlush(userId) {
    const retry = retryFlushes.get(userId) || { timer: null, attempts: 0 };
    if (retry.timer) return;
    const delay = Math.min(RETRY_FLUSH_BASE_MS * 2 ** retry.attempts, RETRY_FLUSH_MAX_MS);
    retry.attempts = Math.min(retry.attempts + 1, 10);
    retry.timer = setTimeout(() => {
        retry.timer = null;
        const socket = getActiveSocket(userId);
        if (socket && offlineMessages.has(userId)) flushOffline(userId, socket);
        else retryFlushes.delete(userId);
    }, delay);
    retry.timer.unref();
    retryFlushes.set(userId, retry);
}

/**
 * Delivers queued messages one at a time, removing each only after the client acknowledged it.
 * One flush runs per socket; whatever is still queued at its end is retried while the client is connected.
 */
function flushOffline(userId, socket) {
    if (!offlineMessages.has(userId) || flushingSockets.has(socket)) return;
    flushingSockets.add(socket);

    function finish() {
        flushingSockets.delete(socket);
        const current = getActiveSocket(userId);
        if (current && current !== socket) flushOffline(userId, current);
        else if (current && offlineMessages.has(userId)) scheduleRetryFlush(userId);
        else cancelRetryFlush(userId);
    }

    const toSend = [...offlineMessages.get(userId)];
    let index = 0;

    function sendNext() {
        while (index < toSend.length) {
            if (socket.connected === false) return finish();
            const entry = toSend[index++];
            const q = offlineMessages.get(userId);
            if (!q || !q.includes(entry) || entry.inFlight) continue;
            if (entry.expiresAt <= Date.now()) {
                removeOfflineEntry(userId, entry);
                continue;
            }
            entry.inFlight = true;
            let emitting = true;
            let syncDone = false;
            socket.timeout(DELIVERY_ACK_TIMEOUT_MS).emit("new_message", entry.data, (err, responses) => {
                const ackObj = Array.isArray(responses) ? responses[0] : responses;
                entry.inFlight = false;
                if (!err && ackObj && ackObj.ok === true) {
                    removeOfflineEntry(userId, entry);
                } else if (err) {
                    // Not answering: pushing the rest of the queue at it would only waste its bandwidth.
                    index = toSend.length;
                }
                if (emitting) {
                    syncDone = true;
                } else {
                    sendNext();
                }
            });
            emitting = false;
            if (!syncDone) return;
        }
        finish();
    }

    sendNext();
}

/** Drops a queued message its own sender has deleted, so the recipient never receives it. */
function removeQueuedMessage(receiverId, senderId, messageId) {
    const queue = offlineMessages.get(receiverId);
    if (!queue) return;
    for (const entry of queue.filter((e) => e.senderId === senderId && e.data.messageId === messageId)) {
        removeOfflineEntry(receiverId, entry);
    }
}

/** Holds a signed delete for an offline recipient for as long as clients accept its timestamp. */
function queuePendingDelete(receiverId, data) {
    if (totalPendingDeletes >= MAX_TOTAL_PENDING_DELETES) sweepPendingDeletes();
    const queue = pendingDeletes.get(receiverId) || [];
    if (totalPendingDeletes >= MAX_TOTAL_PENDING_DELETES || queue.length >= MAX_PENDING_DELETES_PER_USER) return;
    const { to, from, messageId, timestampMs, signatureB64 } = data;
    queue.push({
        data: { to, from, messageId, timestampMs, signatureB64 },
        expiresAt: timestampMs + DELETE_MAX_SKEW_MS
    });
    pendingDeletes.set(receiverId, queue);
    totalPendingDeletes += 1;
}

function flushPendingDeletes(userId, socket, now = Date.now()) {
    const queue = pendingDeletes.get(userId);
    if (!queue) return;
    pendingDeletes.delete(userId);
    totalPendingDeletes -= queue.length;
    for (const entry of queue) {
        if (entry.expiresAt > now) socket.emit("delete_message", entry.data);
    }
}

/**
 * After a phone changes networks, its old connection looks alive for up to 45 seconds and swallows call signals.
 * They are kept briefly, in memory only, and sent again when that phone signs in on a new connection.
 */
function rememberCallSignal(userId, event, data, now = Date.now()) {
    const bytes = Buffer.byteLength(JSON.stringify(data), "utf8");
    if (bytes > MAX_RECENT_SIGNAL_BYTES) return;
    let queue = dropOldCallSignals(userId, now);
    if (event === "call_control") {
        // The call is over. Only the news of that is still worth repeating.
        queue = setCallSignals(userId, queue.filter((entry) => entry.data.callId !== data.callId || entry.data.from !== data.from));
        const own = dropOldCallSignals(data.from, now);
        setCallSignals(data.from, own.filter((entry) => entry.data.callId !== data.callId || entry.data.from !== userId));
    }
    const fromSender = queue.filter((entry) => entry.data.from === data.from);
    if (fromSender.length >= MAX_RECENT_SIGNALS_PER_PAIR) {
        queue = setCallSignals(userId, queue.filter((entry) => entry !== fromSender[0]));
    }
    if (queue.length >= MAX_RECENT_SIGNALS_PER_USER || totalRecentSignalBytes + bytes > MAX_TOTAL_RECENT_SIGNAL_BYTES) return;
    setCallSignals(userId, [...queue, { event, data, bytes, expiresAt: now + CALL_REDELIVERY_MS }]);
}

function setCallSignals(userId, queue) {
    const sum = (entries) => entries.reduce((total, entry) => total + entry.bytes, 0);
    totalRecentSignalBytes += sum(queue) - sum(recentCallSignals.get(userId) || []);
    if (queue.length === 0) recentCallSignals.delete(userId);
    else recentCallSignals.set(userId, queue);
    return queue;
}

function dropOldCallSignals(userId, now = Date.now()) {
    const queue = recentCallSignals.get(userId);
    if (!queue) return [];
    return queue.every((entry) => entry.expiresAt > now)
        ? queue
        : setCallSignals(userId, queue.filter((entry) => entry.expiresAt > now));
}

function repeatCallSignals(userId, socket) {
    for (const entry of dropOldCallSignals(userId)) socket.emit(entry.event, entry.data);
}

function sweepPendingDeletes(now = Date.now()) {
    for (const [uid, queue] of pendingDeletes) {
        const alive = queue.filter((entry) => entry.expiresAt > now);
        totalPendingDeletes -= queue.length - alive.length;
        if (alive.length === 0) pendingDeletes.delete(uid);
        else pendingDeletes.set(uid, alive);
    }
}

function sweepExpiredOffline() {
    const now = Date.now();
    for (const [uid, queue] of offlineMessages.entries()) {
        const alive = [];
        for (const item of queue) {
            if (item.expiresAt > now) {
                alive.push(item);
            } else {
                releaseOfflineEntry(item);
            }
        }
        if (alive.length === 0) offlineMessages.delete(uid);
        else offlineMessages.set(uid, alive);
    }
}

const sweepTimer = setInterval(() => {
    sweepExpiredOffline();
    sweepExpiredInvites();
    sweepPendingDeletes();
    sweepIpStats();
    sweepUserLimiters();
    if (pinnedKeysDirty && savePinnedKeysToDisk()) pinnedKeysDirty = false;
}, 15 * 60 * 1000);
sweepTimer.unref();
const callSignalSweepTimer = setInterval(() => {
    for (const userId of [...recentCallSignals.keys()]) dropOldCallSignals(userId);
}, 60 * 1000);
callSignalSweepTimer.unref();

function createRateLimiter(maxEvents = RATE_LIMIT_MAX_EVENTS, windowMs = RATE_LIMIT_WINDOW_MS) {
    const timestamps = [];
    return () => {
        const now = Date.now();
        while (timestamps.length > 0 && now - timestamps[0] > windowMs) {
            timestamps.shift();
        }
        if (timestamps.length >= maxEvents) return false;
        timestamps.push(now);
        return true;
    };
}

/** Limits follow the user, not the socket; otherwise reconnecting would reset them. */
function limiterFor(userId, kind) {
    let limiters = userLimiters.get(userId);
    if (!limiters) {
        limiters = {
            event: createRateLimiter(),
            ice: createRateLimiter(RATE_LIMIT_MAX_ICE_EVENTS),
            lastUsed: 0
        };
        userLimiters.set(userId, limiters);
    }
    limiters.lastUsed = Date.now();
    return limiters[kind];
}

function sweepUserLimiters(now = Date.now()) {
    for (const [userId, limiters] of userLimiters) {
        if (now - limiters.lastUsed > RATE_LIMIT_WINDOW_MS) userLimiters.delete(userId);
    }
}

io.on("connection", (socket) => {
    let authenticatedUserId = null;
    let pendingChallenge = null;
    let authFailures = 0;
    const allowAuthEvent = createRateLimiter();
    const allowEvent = () => limiterFor(authenticatedUserId, "event")();
    const allowIceEvent = () => limiterFor(authenticatedUserId, "ice")();

    /** One bad packet must never take down the process, and with it everyone's queued messages. */
    function on(event, handler) {
        socket.on(event, (...args) => {
            try {
                handler(...args);
            } catch (err) {
                console.error(`Handler for ${event} failed: ${(err && err.name) || "error"}`);
            }
        });
    }

    let unauthTimer = setTimeout(() => {
        if (!authenticatedUserId) {
            socket.disconnect(true);
        }
    }, UNAUTH_TIMEOUT_MS);
    unauthTimer.unref();

    function clearUnauthTimer() {
        if (unauthTimer) {
            clearTimeout(unauthTimer);
            unauthTimer = null;
        }
    }

    function recordAuthFailure(reply, error) {
        authFailures += 1;
        if (authFailures >= MAX_AUTH_FAILURES) {
            pendingChallenge = null;
            reply({ status: "error", error });
            socket.disconnect(true);
            return;
        }
        reply({ status: "error", error });
    }

    function issueChallenge() {
        const now = Date.now();
        const nonce = crypto.randomBytes(32).toString("base64");
        pendingChallenge = { nonce, issuedAt: now, expiresAt: now + CHALLENGE_TTL_MS };
        socket.emit("auth_challenge", { nonce });
    }

    // Issue challenge on connect and on explicit request
    issueChallenge();
    on("request_auth_challenge", () => {
        if (!allowAuthEvent()) return;
        const now = Date.now();
        if (pendingChallenge && now - pendingChallenge.issuedAt < 2000 && now < pendingChallenge.expiresAt) {
            socket.emit("auth_challenge", { nonce: pendingChallenge.nonce });
            return;
        }
        issueChallenge();
    });

    on("auth_response", (payload, ack) => {
        const reply = typeof ack === "function" ? ack : () => {};
        if (!allowAuthEvent()) {
            return reply({ status: "error", error: "rate_limited" });
        }
        if (!pendingChallenge || Date.now() > pendingChallenge.expiresAt) {
            return recordAuthFailure(reply, "challenge_expired");
        }

        const verified = verifyAuthResponse(payload, pendingChallenge.nonce);
        if (!verified.ok) {
            return recordAuthFailure(reply, verified.error);
        }

        const { userId, bundle } = verified;

        // Prevent hijacking an existing userId with a different Ed25519 key
        const pinnedKey = pinnedUserKeys.get(userId);
        if (pinnedKey && pinnedKey !== bundle.ed25519PublicKeyB64) {
            return recordAuthFailure(reply, "identity_key_mismatch");
        }

        // Prevent unbounded memory growth from fake-account spam
        if (!pinnedKey && pinnedUserKeys.size >= MAX_USERS) {
            return reply({ status: "error", error: "server_user_cap_reached" });
        }
        if (!pinnedKey && !allowNewPin(socket.request)) {
            return reply({ status: "error", error: "rate_limited" });
        }

        // If this socket was already authenticated as a different userId, clean up the old mapping
        if (authenticatedUserId && authenticatedUserId !== userId) {
            const oldId = authenticatedUserId;
            socket.leave(oldId);
            if (activeSockets.get(oldId) === socket.id) {
                activeSockets.delete(oldId);
                cancelRetryFlush(oldId);
            }
        }

        // Cleanly disconnect any superseded socket for this userId before replacing
        const previousSocketId = activeSockets.get(userId);
        if (previousSocketId && previousSocketId !== socket.id) {
            const previousSocket = io.sockets.sockets.get(previousSocketId);
            if (previousSocket) {
                previousSocket.emit("session_superseded", { reason: "new_login" });
                previousSocket.leave(userId);
                previousSocket.disconnect(true);
            }
        }

        clearUnauthTimer();
        pendingChallenge = null;
        authFailures = 0;
        authenticatedUserId = userId;
        const isNewPin = !pinnedKey;
        pinnedUserKeys.set(userId, bundle.ed25519PublicKeyB64);
        if (isNewPin) {
            pinnedKeysDirty = true;
            if (savePinnedKeysToDisk()) {
                pinnedKeysDirty = false;
            }
        }
        identityBundles.set(userId, bundle);
        activeSockets.set(userId, socket.id);
        clearWakeCooldown(userId);
        socket.join(userId);

        cancelRetryFlush(userId);
        // Acceptances first: they carry the keys for a new contact's first messages.
        flushPendingAcceptedInvites(userId, socket);
        flushOffline(userId, socket);
        flushPendingDeletes(userId, socket);
        reply({ status: "authenticated" });
        // Older app versions would answer a repeated offer with "busy", so only phones that ask for this get it.
        if (payload.redeliverCalls === true) repeatCallSignals(userId, socket);
    });

    on("upload_bundle", (bundle, ack) => {
        const reply = typeof ack === "function" ? ack : () => {};
        if (!authenticatedUserId) return reply({ status: "error", error: "unauthenticated" });
        if (!allowEvent()) return reply({ status: "error", error: "rate_limited" });
        if (!verifyIdentityBundle(bundle) || bundle.userId !== authenticatedUserId) {
            return reply({ status: "error", error: "invalid_bundle" });
        }
        if (bundle.ed25519PublicKeyB64 !== pinnedUserKeys.get(authenticatedUserId)) {
            return reply({ status: "error", error: "identity_key_mismatch" });
        }
        identityBundles.set(authenticatedUserId, pickIdentityBundle(bundle));
        reply({ status: "ok" });
    });

    on("get_bundle", (friendId, ack) => {
        const reply = typeof ack === "function" ? ack : () => {};
        if (!authenticatedUserId || !allowEvent() || !isValidId(friendId)) {
            return reply(null);
        }
        reply(identityBundles.get(friendId) || null);
    });

    on("send_message", (data, ack) => {
        const reply = typeof ack === "function" ? ack : () => {};
        if (!authenticatedUserId) return reply({ status: "error", error: "unauthenticated" });
        if (!allowEvent()) return reply({ status: "error", error: "rate_limited" });

        if (!data || data.protocol !== 2 || typeof data.envelope !== "string") {
            return reply({ status: "error", error: "protocol_v2_required" });
        }
        const { receiverId, senderId } = data;
        if (!isValidId(receiverId) || senderId !== authenticatedUserId) {
            return reply({ status: "error", error: "invalid_routing" });
        }
        // Size sanity check
        if (Buffer.byteLength(JSON.stringify(data), "utf8") > MAX_PAYLOAD_BYTES) {
            return reply({ status: "error", error: "payload_too_large" });
        }

        const targetSocket = getActiveSocket(receiverId);
        if (!targetSocket) {
            const queued = queueOffline(receiverId, authenticatedUserId, data);
            if (queued.ok) {
                sendWakePing(receiverId);
            }
            reply(queued.ok ? { status: "queued" } : { status: "error", error: queued.error });
            return;
        }

        let replied = false;
        const replyOnce = (payload) => {
            if (replied) return;
            replied = true;
            reply(payload);
        };

        targetSocket.timeout(DELIVERY_ACK_TIMEOUT_MS).emit("new_message", data, (err, responses) => {
            const ackObj = Array.isArray(responses) ? responses[0] : responses;
            if (!err && ackObj && ackObj.ok === true) {
                replyOnce({ status: "delivered" });
                // The client is answering again, so do not make older messages wait for the retry timer.
                if (offlineMessages.has(receiverId) && getActiveSocket(receiverId) === targetSocket) {
                    flushOffline(receiverId, targetSocket);
                }
            } else {
                const queued = queueOffline(receiverId, authenticatedUserId, data);
                if (queued.ok) {
                    // The recipient may have reconnected while we waited, after its queue was flushed.
                    const current = getActiveSocket(receiverId);
                    if (current && current !== targetSocket) {
                        flushOffline(receiverId, current);
                    } else {
                        if (current) scheduleRetryFlush(receiverId);
                        sendWakePing(receiverId);
                    }
                }
                replyOnce(queued.ok ? { status: "queued" } : { status: "error", error: queued.error });
            }
        });
    });

    on("register_fcm_token", (payload, ack) => {
        const reply = typeof ack === "function" ? ack : () => {};
        if (!authenticatedUserId) return reply({ ok: false, error: "unauthenticated" });
        if (!allowEvent()) return reply({ ok: false, error: "rate_limited" });
        const token = payload && typeof payload === "object" ? payload.token : null;
        if (!isValidFcmToken(token)) return reply({ ok: false, error: "invalid_token" });
        fcmTokens.set(authenticatedUserId, token);
        reply({ ok: true });
    });

    on("clear_fcm_token", (payload, ack) => {
        const reply = typeof ack === "function" ? ack : (typeof payload === "function" ? payload : () => {});
        if (!authenticatedUserId) return reply({ ok: false, error: "unauthenticated" });
        if (!allowEvent()) return reply({ ok: false, error: "rate_limited" });
        fcmTokens.delete(authenticatedUserId);
        clearWakeCooldown(authenticatedUserId);
        reply({ ok: true });
    });

    on("create_invite", (payload, ack) => {
        const reply = typeof ack === "function" ? ack : () => {};
        if (!authenticatedUserId) return reply({ status: "error", error: "unauthenticated" });
        if (!allowEvent()) return reply({ status: "error", error: "rate_limited" });
        reply(createInviteRecord(authenticatedUserId, payload));
    });

    // The request is the lookup ID alone, or { lookupId, pinProofB64 } for an invite with a PIN.
    on("peek_invite", (request, ack) => {
        const reply = typeof ack === "function" ? ack : () => {};
        if (!authenticatedUserId) return reply({ status: "error", error: "unauthenticated" });
        if (!allowEvent()) return reply({ status: "error", error: "rate_limited" });
        const { lookupId, pinProofB64 } = request && typeof request === "object" ? request : { lookupId: request };
        reply(peekInviteRecord(lookupId, Date.now(), pinProofB64));
    });

    on("accept_invite", (payload, ack) => {
        const reply = typeof ack === "function" ? ack : () => {};
        if (!authenticatedUserId) return reply({ status: "error", error: "unauthenticated" });
        if (!allowEvent()) return reply({ status: "error", error: "rate_limited" });
        const { lookupId, sealedAcceptBlob, pinProofB64 } = payload || {};
        const result = acceptInviteRecord(
            lookupId,
            sealedAcceptBlob,
            (creatorUserId) => getActiveSocket(creatorUserId) !== null,
            Date.now(),
            pinProofB64
        );
        if (result.status !== "accepted") {
            return reply(result);
        }
        const queued = queuePendingAcceptedInvite(result.creatorUserId, result.payload);
        const creatorSocket = getActiveSocket(result.creatorUserId);
        if (creatorSocket) {
            if (queued.ok) flushPendingAcceptedInvites(result.creatorUserId, creatorSocket);
            else creatorSocket.emit("invite_accepted", result.payload);
        } else if (queued.ok) {
            sendWakePing(result.creatorUserId);
        }
        reply({ status: "accepted" });
    });

    on("delete_message", (data, ack) => {
        const reply = typeof ack === "function" ? ack : () => {};
        if (!authenticatedUserId || !allowEvent()) return reply({ status: "error" });
        const verified = verifyDeleteRequest(data, authenticatedUserId, pinnedUserKeys.get(authenticatedUserId));
        if (!verified.ok) {
            return reply({ status: "error", error: verified.error });
        }
        removeQueuedMessage(verified.to, authenticatedUserId, data.messageId);
        const targetSocket = getActiveSocket(verified.to);
        if (targetSocket) {
            targetSocket.emit("delete_message", data);
        } else {
            queuePendingDelete(verified.to, data);
        }
        reply({ status: "ok" });
    });

    function relayCallSignal(eventName, signalType, data, ack, limiter) {
        const reply = typeof ack === "function" ? ack : () => {};
        if (!authenticatedUserId) return reply({ ok: false, error: "unauthenticated" });
        if (!limiter()) return reply({ ok: false, error: "rate_limited" });
        if (!data || typeof data !== "object" || data.from !== authenticatedUserId) {
            return reply({ ok: false, error: "invalid_routing" });
        }
        const verified = verifyCallSignal(signalType, data, pinnedUserKeys.get(authenticatedUserId));
        if (!verified.ok) {
            return reply({ ok: false, error: verified.error });
        }
        const targetSocket = getActiveSocket(verified.to);
        if (!targetSocket) {
            if (signalType === "offer") {
                sendWakePing(verified.to, { force: true });
            }
            return reply({ ok: false, error: "user_offline" });
        }
        targetSocket.emit(eventName, data);
        rememberCallSignal(verified.to, eventName, data);
        reply({ ok: true });
    }

    on("call_offer", (data, ack) => relayCallSignal("call_offer", "offer", data, ack, allowEvent));
    on("call_answer", (data, ack) => relayCallSignal("call_answer", "answer", data, ack, allowEvent));
    on("call_ice", (data, ack) => relayCallSignal("call_ice", "ice", data, ack, allowIceEvent));
    on("call_control", (data, ack) => relayCallSignal("call_control", "control", data, ack, allowEvent));

    socket.on("disconnect", () => {
        clearUnauthTimer();
        if (authenticatedUserId && activeSockets.get(authenticatedUserId) === socket.id) {
            activeSockets.delete(authenticatedUserId);
            cancelRetryFlush(authenticatedUserId);
        }
    });

    socket.conn.on("heartbeat", () => {
        if (authenticatedUserId) confirmPendingAcceptedInvites(authenticatedUserId, socket.id);
    });
});

let shuttingDown = false;
function gracefulShutdown(signal) {
    if (shuttingDown) return;
    shuttingDown = true;
    console.log(`Received ${signal}, shutting down Vanish relay...`);
    clearInterval(sweepTimer);
    if (pinnedKeysDirty && savePinnedKeysToDisk()) {
        pinnedKeysDirty = false;
    }
    const forceExit = setTimeout(() => process.exit(1), 5000);
    forceExit.unref();
    io.close(() => {
        server.close(() => {
            clearTimeout(forceExit);
            process.exit(0);
        });
    });
}

// Export helpers for automated cross-verification tests
if (require.main === module) {
    loadPinnedKeysFromDisk();
    initFirebaseMessaging();
    process.on("SIGINT", () => gracefulShutdown("SIGINT"));
    process.on("SIGTERM", () => gracefulShutdown("SIGTERM"));
    server.on("error", (err) => {
        console.error(`Cannot listen on ${HOST}:${PORT}: ${err.code || err.name}`);
        process.exit(1);
    });
    server.listen(PORT, HOST, () => {
        console.log(`Vanish Zero-Knowledge Relay v2 listening on ${HOST}:${PORT}`);
        if (firebaseEnabled) {
            console.log("FCM wake-up pings enabled (zero-metadata mode).");
        } else {
            console.log("FCM wake-up pings disabled (no service account or firebase-admin unavailable).");
        }
    });
} else {
    module.exports = {
        server,
        io,
        fcmTokens,
        CALL_WAKE_COOLDOWN_MS,
        clientIpOf,
        allowNewPin,
        MAX_NEW_PINS_PER_IP_PER_HOUR,
        MAX_NEW_PINS_PER_HOUR,
        MAX_CONNECTIONS_PER_IP,
        isValidFcmToken,
        setWakePingSender,
        sendWakePing,
        initFirebaseMessaging,
        loadPinnedKeysFromDisk,
        savePinnedKeysToDisk,
        PINNED_KEYS_FILE,
        isCanonicalBase64,
        verifyEd25519Raw,
        verifyIdentityBundle,
        verifyAuthResponse,
        verifyDeleteRequest,
        sha256Hex,
        verifyCallSignal,
        CALL_ID_REGEX,
        MAX_SDP_BYTES,
        MAX_ICE_BYTES,
        CALL_SIGNAL_MAX_SKEW_MS,
        ALLOWED_MEDIA_TYPES,
        ALLOWED_CALL_ACTIONS,
        RATE_LIMIT_MAX_ICE_EVENTS,
        isValidId,
        isValidLookupId,
        isValidInviteBlob,
        createInviteRecord,
        peekInviteRecord,
        acceptInviteRecord,
        sweepExpiredInvites,
        queuePendingAcceptedInvite,
        flushPendingAcceptedInvites,
        confirmPendingAcceptedInvites,
        queuePendingDelete,
        flushPendingDeletes,
        queueOffline,
        flushOffline,
        sweepExpiredOffline,
        MAX_USERS,
        MAX_OFFLINE_PER_USER,
        MAX_OFFLINE_PER_SENDER_PER_RECEIVER,
        MAX_OFFLINE_TOTAL_PER_SENDER,
        MAX_TOTAL_OFFLINE,
        MAX_TOTAL_OFFLINE_BYTES,
        MAX_OFFLINE_BYTES_PER_SENDER,
        DELIVERY_ACK_TIMEOUT_MS,
        MAX_INVITE_BLOB_BYTES,
        MIN_INVITE_TTL_MS,
        MAX_INVITE_TTL_MS,
        MAX_ACTIVE_INVITES_PER_CREATOR,
        MAX_INVITE_RECORDS_PER_CREATOR,
        MAX_INVITE_PIN_FAILURES,
        MAX_TOTAL_INVITES,
        USED_INVITE_TOMBSTONE_MS,
        NEUTRAL_INVITE_HTML,
        DELETE_MAX_SKEW_MS,
        UNAUTH_TIMEOUT_MS,
        MAX_AUTH_FAILURES
    };
}

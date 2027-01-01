/**
 * Live Unit & End-to-End Integration Tests for Vanish Relay Server v2.
 * Uses only Node.js built-ins + `ws` (already bundled via socket.io).
 */
const assert = require("assert");
const crypto = require("crypto");
const fs = require("fs");
const http = require("http");
const net = require("net");
const os = require("os");
const path = require("path");
const { spawn, execFileSync } = require("child_process");
const WebSocket = require("ws");

// The in-process server below authenticates test users, and pinning them saves the key file.
// Without this line a test run REPLACES the operator's real data/pinned_keys.json.
process.env.PINNED_KEYS_FILE = "memory";

const {
    server: inProcessServer,
    io: inProcessIo,
    fcmTokens,
    isValidFcmToken,
    setWakePingSender,
    sendWakePing,
    loadPinnedKeysFromDisk,
    savePinnedKeysToDisk,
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
    queueOffline,
    flushOffline,
    MAX_OFFLINE_BYTES_PER_SENDER,
    MAX_INVITE_RECORDS_PER_CREATOR,
    MAX_NEW_PINS_PER_IP_PER_HOUR,
    MAX_CONNECTIONS_PER_IP,
    CALL_WAKE_COOLDOWN_MS,
    MAX_USERS,
    MAX_OFFLINE_PER_SENDER_PER_RECEIVER,
    MAX_OFFLINE_TOTAL_PER_SENDER,
    DELIVERY_ACK_TIMEOUT_MS,
    MAX_INVITE_BLOB_BYTES,
    MIN_INVITE_TTL_MS,
    MAX_INVITE_TTL_MS,
    MAX_ACTIVE_INVITES_PER_CREATOR,
    USED_INVITE_TOMBSTONE_MS,
    MAX_INVITE_PIN_FAILURES,
    DELETE_MAX_SKEW_MS,
    UNAUTH_TIMEOUT_MS,
    MAX_AUTH_FAILURES
} = require("./server.js");

function rawEd25519PubB64(publicKey) {
    const spki = publicKey.export({ format: "der", type: "spki" });
    return spki.subarray(spki.length - 32).toString("base64");
}

function createTestIdentity(userId) {
    const ed = crypto.generateKeyPairSync("ed25519");
    const x25519PublicKeyB64 = crypto.randomBytes(32).toString("base64");
    const ratchetPublicKeyB64 = crypto.randomBytes(32).toString("base64");
    const ed25519PublicKeyB64 = rawEd25519PubB64(ed.publicKey);
    const timestampMs = Date.now();
    const canonical = `VANISH-IDENTITY-V2|${userId}|${x25519PublicKeyB64}|${ed25519PublicKeyB64}|${ratchetPublicKeyB64}|${timestampMs}`;
    const signatureB64 = crypto.sign(null, Buffer.from(canonical, "utf8"), ed.privateKey).toString("base64");
    const bundle = {
        version: 2,
        userId,
        x25519PublicKeyB64,
        ed25519PublicKeyB64,
        ratchetPublicKeyB64,
        timestampMs,
        signatureB64
    };
    return {
        userId,
        ed,
        bundle,
        signAuth(nonce, overrideKey) {
            const payload = `VANISH-AUTH-V2|${userId}|${nonce}|${bundle.x25519PublicKeyB64}|${bundle.ed25519PublicKeyB64}`;
            const sig = crypto.sign(null, Buffer.from(payload, "utf8"), overrideKey || ed.privateKey).toString("base64");
            return { userId, nonce, signatureB64: sig, bundle };
        },
        signDelete(to, messageId, overrideKey, overrideTimestampMs) {
            const ts = overrideTimestampMs !== undefined ? overrideTimestampMs : Date.now();
            const payload = `VANISH-DELETE-V2|${userId}|${to}|${messageId}|${ts}`;
            const sig = crypto.sign(null, Buffer.from(payload, "utf8"), overrideKey || ed.privateKey).toString("base64");
            return { to, from: userId, messageId, timestampMs: ts, signatureB64: sig };
        },
        signCallOffer(callId, to, mediaType, sdp, overrideKey, overrideTimestamp) {
            const timestamp = overrideTimestamp !== undefined ? overrideTimestamp : Date.now();
            const canonical = `vanish-call-v1|offer|${callId}|${userId}|${to}|${mediaType}|${timestamp}|${sha256Hex(sdp)}`;
            const signatureB64 = crypto.sign(null, Buffer.from(canonical, "utf8"), overrideKey || ed.privateKey).toString("base64");
            return { callId, from: userId, to, mediaType, sdp, timestamp, signatureB64 };
        },
        signCallAnswer(callId, to, sdp, overrideKey, overrideTimestamp) {
            const timestamp = overrideTimestamp !== undefined ? overrideTimestamp : Date.now();
            const canonical = `vanish-call-v1|answer|${callId}|${userId}|${to}|${timestamp}|${sha256Hex(sdp)}`;
            const signatureB64 = crypto.sign(null, Buffer.from(canonical, "utf8"), overrideKey || ed.privateKey).toString("base64");
            return { callId, from: userId, to, sdp, timestamp, signatureB64 };
        },
        signCallIce(callId, to, candidate, overrideKey, overrideTimestamp) {
            const timestamp = overrideTimestamp !== undefined ? overrideTimestamp : Date.now();
            const canonical = `vanish-call-v1|ice|${callId}|${userId}|${to}|${timestamp}|${sha256Hex(candidate)}`;
            const signatureB64 = crypto.sign(null, Buffer.from(canonical, "utf8"), overrideKey || ed.privateKey).toString("base64");
            return { callId, from: userId, to, candidate, timestamp, signatureB64 };
        },
        signCallControl(callId, to, action, overrideKey, overrideTimestamp) {
            const timestamp = overrideTimestamp !== undefined ? overrideTimestamp : Date.now();
            const canonical = `vanish-call-v1|end|${callId}|${userId}|${to}|${action}|${timestamp}`;
            const signatureB64 = crypto.sign(null, Buffer.from(canonical, "utf8"), overrideKey || ed.privateKey).toString("base64");
            return { callId, from: userId, to, action, timestamp, signatureB64 };
        }
    };
}

function getFreePort() {
    return new Promise((resolve, reject) => {
        const srv = net.createServer();
        srv.listen(0, "127.0.0.1", () => {
            const { port } = srv.address();
            srv.close(() => resolve(port));
        });
        srv.on("error", reject);
    });
}

function httpGet(port, reqPath) {
    return new Promise((resolve, reject) => {
        http.get({ host: "127.0.0.1", port, path: reqPath }, (res) => {
            let body = "";
            res.on("data", (chunk) => (body += chunk));
            res.on("end", () => resolve({ statusCode: res.statusCode, body }));
        }).on("error", reject);
    });
}

/** Minimal Engine.IO v4 / Socket.IO v4 client over WebSocket (no extra packages). */
class MiniSocketIOClient {
    constructor(port, options = {}) {
        this.url = `ws://127.0.0.1:${port}/socket.io/?EIO=4&transport=websocket`;
        this.headers = options.headers || {};
        this.ws = null;
        this.nextAckId = 1;
        this.pendingAcks = new Map();
        this.eventQueues = new Map();
        this.eventWaiters = new Map();
        this.disconnected = false;
        this.disconnectWaiters = [];
        this.messageAckMode = options.messageAckMode || "ok"; // "ok" | "false" | "silent"
    }

    setMessageAckMode(mode) {
        this.messageAckMode = mode;
    }

    connect() {
        return new Promise((resolve, reject) => {
            const ws = new WebSocket(this.url, { headers: this.headers });
            this.ws = ws;
            let connected = false;

            ws.on("message", (raw) => {
                const msg = raw.toString("utf8");
                if (msg === "2") {
                    // Engine.IO ping -> pong
                    ws.send("3");
                    return;
                }
                if (msg.startsWith("0")) {
                    // Engine.IO open -> connect Socket.IO default namespace
                    ws.send("40");
                    return;
                }
                if (msg.startsWith("40")) {
                    connected = true;
                    resolve();
                    return;
                }
                if (msg.startsWith("43")) {
                    // Socket.IO ACK: 43<id><jsonArray>
                    const match = msg.match(/^43(\d+)([\s\S]*)$/);
                    if (match) {
                        const ackId = Number(match[1]);
                        const args = JSON.parse(match[2]);
                        const cb = this.pendingAcks.get(ackId);
                        if (cb) {
                            this.pendingAcks.delete(ackId);
                            cb(args);
                        }
                    }
                    return;
                }
                if (msg.startsWith("42")) {
                    // Socket.IO EVENT: 42["event", data] or 42<ackId>["event", data]
                    const match = msg.match(/^42(\d+)?([\s\S]*)$/);
                    if (match) {
                        const ackId = match[1];
                        const parsed = JSON.parse(match[2]);
                        const [event, ...args] = parsed;
                        if (event === "new_message" && ackId !== undefined) {
                            if (this.messageAckMode === "ok") {
                                ws.send(`43${ackId}${JSON.stringify([{ ok: true }])}`);
                            } else if (this.messageAckMode === "false") {
                                ws.send(`43${ackId}${JSON.stringify([{ ok: false }])}`);
                            }
                            // "silent": intentionally do not send an ACK
                        }
                        this._pushEvent(event, args[0]);
                    }
                    return;
                }
                if (msg === "41") {
                    // Server sent namespace disconnect
                    this._markDisconnected();
                }
            });

            ws.on("close", () => this._markDisconnected());
            ws.on("error", (err) => {
                if (!connected) reject(err);
            });
        });
    }

    _pushEvent(event, data) {
        const waiters = this.eventWaiters.get(event);
        if (waiters && waiters.length > 0) {
            const resolve = waiters.shift();
            resolve(data);
            return;
        }
        if (!this.eventQueues.has(event)) this.eventQueues.set(event, []);
        this.eventQueues.get(event).push(data);
    }

    _markDisconnected() {
        if (this.disconnected) return;
        this.disconnected = true;
        for (const cb of this.disconnectWaiters) cb();
        this.disconnectWaiters = [];
    }

    waitForEvent(event, timeoutMs = 4000) {
        const queue = this.eventQueues.get(event);
        if (queue && queue.length > 0) {
            return Promise.resolve(queue.shift());
        }
        return new Promise((resolve, reject) => {
            const timer = setTimeout(() => reject(new Error(`Timed out waiting for event: ${event}`)), timeoutMs);
            if (!this.eventWaiters.has(event)) this.eventWaiters.set(event, []);
            this.eventWaiters.get(event).push((data) => {
                clearTimeout(timer);
                resolve(data);
            });
        });
    }

    waitForDisconnect(timeoutMs = 4000) {
        if (this.disconnected) return Promise.resolve();
        return new Promise((resolve, reject) => {
            const timer = setTimeout(() => reject(new Error("Timed out waiting for disconnect")), timeoutMs);
            this.disconnectWaiters.push(() => {
                clearTimeout(timer);
                resolve();
            });
        });
    }

    emitWithAck(event, payload, timeoutMs = 4000) {
        return new Promise((resolve, reject) => {
            const id = this.nextAckId++;
            const timer = setTimeout(() => {
                this.pendingAcks.delete(id);
                reject(new Error(`Timed out waiting for ack: ${event}`));
            }, timeoutMs);
            this.pendingAcks.set(id, (args) => {
                clearTimeout(timer);
                resolve(args[0]);
            });
            this.ws.send(`42${id}${JSON.stringify([event, payload])}`);
        });
    }

    close() {
        try {
            this.ws?.close();
        } catch {
            // ignore
        }
    }
}

function startServer(port, pinnedKeysFile = "memory", extraEnv = {}) {
    return new Promise((resolve, reject) => {
        const child = spawn(process.execPath, [path.join(__dirname, "server.js")], {
            env: {
                ...process.env,
                PORT: String(port),
                HOST: "127.0.0.1",
                PINNED_KEYS_FILE: pinnedKeysFile,
                ...extraEnv
            },
            stdio: ["ignore", "pipe", "pipe"]
        });
        let stderr = "";
        const timer = setTimeout(() => {
            child.kill("SIGKILL");
            reject(new Error(`Server failed to start within timeout. stderr=${stderr}`));
        }, 5000);
        child.stdout.on("data", (chunk) => {
            if (chunk.toString("utf8").includes("listening on")) {
                clearTimeout(timer);
                resolve(child);
            }
        });
        child.stderr.on("data", (chunk) => (stderr += chunk.toString("utf8")));
        child.once("error", (err) => {
            clearTimeout(timer);
            reject(err);
        });
    });
}

async function runHardeningTests(test) {
    console.log("Running hardening tests...");

    await test("Offline queue has a per-sender memory budget, returned when messages are delivered", () => {
        const sender = "bytes_sender_01";
        const big = { envelope: "x".repeat(120 * 1024) };
        const receivers = [];
        let queuedCount = 0;
        let result;
        for (let i = 0; ; i += 1) {
            const rx = `bytes_rx_${Math.floor(i / 20)}`;
            result = queueOffline(rx, sender, big);
            if (!result.ok) break;
            queuedCount += 1;
            if (!receivers.includes(rx)) receivers.push(rx);
        }
        assert.strictEqual(result.error, "sender_quota_exceeded");
        assert.ok(queuedCount < MAX_OFFLINE_TOTAL_PER_SENDER, "bytes, not the entry count, must be the limit here");
        assert.ok(queuedCount * 120 * 1024 <= MAX_OFFLINE_BYTES_PER_SENDER);
        const acking = { connected: true, timeout: () => ({ emit: (_e, _d, cb) => cb(null, { ok: true }) }) };
        for (const rx of receivers) flushOffline(rx, acking);
        assert.deepStrictEqual(queueOffline("bytes_rx_0", sender, big), { ok: true });
        flushOffline("bytes_rx_0", acking);
    });

    await test("Create + accept in a loop cannot fill the global invite store with tombstones", () => {
        const now = Date.now();
        let created = 0;
        let res;
        for (let i = 0; i < 200; i += 1) {
            const lookupId = `Loop${String(i).padStart(6, "0")}`;
            res = createInviteRecord("invite_looper_1", { lookupId, sealedBlob: "b", expiresAtMs: now + 60000 }, now);
            if (res.status !== "ok") break;
            created += 1;
            assert.strictEqual(acceptInviteRecord(lookupId, "a", () => true, now).status, "accepted");
        }
        assert.deepStrictEqual(res, { status: "error", error: "invite_limit_exceeded" });
        assert.strictEqual(created, MAX_INVITE_RECORDS_PER_CREATOR);
        const later = now + USED_INVITE_TOMBSTONE_MS + 1;
        assert.strictEqual(
            createInviteRecord("invite_looper_1", { lookupId: "LoopLater1", sealedBlob: "b", expiresAtMs: later + 60000 }, later).status,
            "ok"
        );
        sweepExpiredInvites(later + MAX_INVITE_TTL_MS);
    });

    await test("invite_accepted is resent on a new connection until two heartbeats prove receipt", () => {
        const user = "invite_creator_9";
        const fake = (id) => ({ id, sent: [], emit(event, data) { this.sent.push([event, data.lookupId]); } });
        queuePendingAcceptedInvite(user, { lookupId: "Resend0001", sealedAcceptBlob: "a" });
        const dead = fake("s1");
        flushPendingAcceptedInvites(user, dead);
        flushPendingAcceptedInvites(user, dead);
        assert.strictEqual(dead.sent.length, 1, "sent once per connection");
        confirmPendingAcceptedInvites(user, "s1");
        const second = fake("s2");
        flushPendingAcceptedInvites(user, second);
        assert.strictEqual(second.sent.length, 1, "one heartbeat is not proof");
        confirmPendingAcceptedInvites(user, "s2");
        confirmPendingAcceptedInvites(user, "s2");
        const third = fake("s3");
        flushPendingAcceptedInvites(user, third);
        assert.strictEqual(third.sent.length, 0, "confirmed entries are gone");
    });

    await test("A corrupt pin file is set aside, not overwritten", () => {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), "vanish-keys-corrupt-"));
        try {
            const file = path.join(dir, "pinned_keys.json");
            const damaged = "{\"someone\": \"trunc";
            fs.writeFileSync(file, damaged);
            loadPinnedKeysFromDisk(file, new Map());
            assert.strictEqual(savePinnedKeysToDisk(file, new Map()), true);
            const kept = fs.readdirSync(dir).filter((name) => name.includes(".corrupt-"));
            assert.strictEqual(kept.length, 1);
            assert.strictEqual(fs.readFileSync(path.join(dir, kept[0]), "utf8"), damaged);
        } finally {
            fs.rmSync(dir, { recursive: true, force: true });
        }
    });

    await test("Client IP comes only from the configured header, using the entry the proxy appended", () => {
        const probe = (headerName, headers) => execFileSync(
            process.execPath,
            [
                "-e",
                "process.stdout.write(String(require(process.argv[1]).clientIpOf({ headers: JSON.parse(process.argv[2]) })))",
                path.join(__dirname, "server.js"),
                JSON.stringify(headers)
            ],
            { env: { ...process.env, CLIENT_IP_HEADER: headerName }, encoding: "utf8" }
        );
        const both = { "cf-connecting-ip": "203.0.113.1", "x-forwarded-for": "10.9.9.9, 203.0.113.2" };
        assert.strictEqual(probe("", both), "null");
        assert.strictEqual(probe("X-Real-IP", both), "null");
        assert.strictEqual(probe("CF-Connecting-IP", both), "203.0.113.1");
        assert.strictEqual(probe("x-forwarded-for", both), "203.0.113.2");
        assert.strictEqual(probe("x-forwarded-for", { "x-forwarded-for": "not-an-ip" }), "null");
        assert.strictEqual(probe("x-forwarded-for", { "x-forwarded-for": "::ffff:203.0.113.2" }), "203.0.113.2");
        assert.strictEqual(probe("x-forwarded-for", { "x-forwarded-for": "2001:DB8::1" }), "2001:db8:0:0::/64");
    });

    const port = await getFreePort();
    const proc = await startServer(port, "memory", { CLIENT_IP_HEADER: "cf-connecting-ip" });
    const clients = [];
    let nextId = 1;
    const newUser = () => createTestIdentity(`hard_user_${String(nextId++).padStart(5, "0")}`);
    // Every client gets its own address unless the test sets one, so the per-IP limits stay out of the way
    const open = async (options = {}) => {
        const headers = { "cf-connecting-ip": `198.51.100.${clients.length % 250}`, ...options.headers };
        const c = new MiniSocketIOClient(port, { ...options, headers });
        clients.push(c);
        await c.connect();
        c.nonce = (await c.waitForEvent("auth_challenge")).nonce;
        return c;
    };
    const login = async (identity, options) => {
        const c = await open(options);
        assert.deepStrictEqual(await c.emitWithAck("auth_response", identity.signAuth(c.nonce)), { status: "authenticated" });
        return c;
    };
    const message = (from, to, messageId) => ({
        protocol: 2, receiverId: to.userId, senderId: from.userId, messageId, envelope: "opaque"
    });
    const assertNoEvent = async (c, event, ms = 300) => {
        await assert.rejects(c.waitForEvent(event, ms), /Timed out/);
    };

    try {
        await test("Deeply nested packets close that connection and do not crash the server", async () => {
            const nested = "[".repeat(50000) + "]".repeat(50000);
            const attacker = newUser();
            const peer = await login(newUser());
            const a = await login(attacker);
            a.ws.send(`42["upload_bundle",${JSON.stringify(attacker.bundle).slice(0, -1)},"x":${nested}}]`);
            await a.waitForDisconnect();
            // Stock socket.io overflowed the stack here, while encoding the stored bundle
            const bundle = await peer.emitWithAck("get_bundle", attacker.userId);
            assert.deepStrictEqual(bundle, attacker.bundle);
            const unauth = await open();
            unauth.ws.send(`42["auth_response",${nested}]`);
            await unauth.waitForDisconnect();
            assert.strictEqual((await httpGet(port, "/health")).statusCode, 200);
        });

        await test("Binary packets are refused before their attachments are buffered", async () => {
            const header = await open();
            header.ws.send('45999999999-["x",{"_placeholder":true,"num":0}]');
            await header.waitForDisconnect();
            const frame = await open();
            frame.ws.send(Buffer.alloc(1000));
            await frame.waitForDisconnect();
        });

        await test("Unsigned extra fields in an identity bundle are not stored or served", async () => {
            const user = newUser();
            const c = await open();
            const auth = user.signAuth(c.nonce);
            auth.bundle = { ...user.bundle, junk: "x".repeat(50000) };
            assert.deepStrictEqual(await c.emitWithAck("auth_response", auth), { status: "authenticated" });
            assert.deepStrictEqual(await c.emitWithAck("get_bundle", user.userId), user.bundle);
            assert.deepStrictEqual(await c.emitWithAck("upload_bundle", auth.bundle), { status: "ok" });
            assert.deepStrictEqual(await c.emitWithAck("get_bundle", user.userId), user.bundle);
        });

        await test("Reconnecting does not reset a user's rate limit", async () => {
            const user = newUser();
            const first = await login(user);
            for (let i = 0; i < 40; i += 1) await first.emitWithAck("get_bundle", "nobody_here");
            const second = await login(user);
            assert.deepStrictEqual(await second.emitWithAck("peek_invite", "Whatever01"), { status: "error", error: "rate_limited" });
        });

        await test("Message the client did not accept is retried while it stays connected", async () => {
            const [sender, receiver] = [newUser(), newUser()];
            const s = await login(sender);
            const rx = await login(receiver, { messageAckMode: "false" });
            assert.deepStrictEqual(await s.emitWithAck("send_message", message(sender, receiver, "retry-1")), { status: "queued" });
            await rx.waitForEvent("new_message");
            rx.setMessageAckMode("ok");
            assert.strictEqual((await rx.waitForEvent("new_message", 7000)).messageId, "retry-1");
            const again = await login(receiver);
            await assertNoEvent(again, "new_message");
        });

        await test("A later acknowledged message brings older stuck ones with it at once", async () => {
            const [sender, receiver] = [newUser(), newUser()];
            const s = await login(sender);
            const rx = await login(receiver, { messageAckMode: "false" });
            await s.emitWithAck("send_message", message(sender, receiver, "stuck-1"));
            await rx.waitForEvent("new_message");
            rx.setMessageAckMode("ok");
            assert.deepStrictEqual(await s.emitWithAck("send_message", message(sender, receiver, "fresh-2")), { status: "delivered" });
            assert.strictEqual((await rx.waitForEvent("new_message")).messageId, "fresh-2");
            assert.strictEqual((await rx.waitForEvent("new_message", 1000)).messageId, "stuck-1");
        });

        await test("Message sent into a dying connection reaches the socket that replaced it", async () => {
            const [sender, receiver] = [newUser(), newUser()];
            const s = await login(sender);
            await login(receiver, { messageAckMode: "silent" });
            const sending = s.emitWithAck("send_message", message(sender, receiver, "race-1"), 6000);
            await new Promise((resolve) => setTimeout(resolve, 200));
            const fresh = await login(receiver);
            assert.deepStrictEqual(await sending, { status: "queued" });
            assert.strictEqual((await fresh.waitForEvent("new_message", 1000)).messageId, "race-1");
        });

        await test("Deleting a message removes it from the offline queue and still reaches the recipient", async () => {
            const [sender, receiver, other] = [newUser(), newUser(), newUser()];
            const s = await login(sender);
            const o = await login(other);
            await s.emitWithAck("send_message", message(sender, receiver, "gone-1"));
            await s.emitWithAck("send_message", message(sender, receiver, "kept-2"));
            await o.emitWithAck("send_message", message(other, receiver, "gone-1"));
            const del = sender.signDelete(receiver.userId, "gone-1");
            assert.deepStrictEqual(await s.emitWithAck("delete_message", del), { status: "ok" });
            const rx = await login(receiver);
            assert.deepStrictEqual(await rx.waitForEvent("delete_message"), del);
            const first = await rx.waitForEvent("new_message");
            const second = await rx.waitForEvent("new_message");
            assert.deepStrictEqual([first.messageId, second.messageId], ["kept-2", "gone-1"]);
            assert.strictEqual(second.senderId, other.userId, "another sender's message with the same id must stay");
            await assertNoEvent(rx, "new_message");
        });

        await test("New identities are limited per client IP; known users and other addresses are not", async () => {
            const spam = { headers: { "cf-connecting-ip": "203.0.113.7" } };
            const known = newUser();
            await login(known, spam);
            for (let i = 1; i < MAX_NEW_PINS_PER_IP_PER_HOUR; i += 1) (await login(newUser(), spam)).close();
            const blocked = await open(spam);
            assert.deepStrictEqual(await blocked.emitWithAck("auth_response", newUser().signAuth(blocked.nonce)), {
                status: "error",
                error: "rate_limited"
            });
            await login(known, spam);
            // Only the configured header counts, so a made-up X-Forwarded-For changes nothing
            const forged = await open({ headers: { ...spam.headers, "x-forwarded-for": "192.0.2.55" } });
            assert.strictEqual((await forged.emitWithAck("auth_response", newUser().signAuth(forged.nonce))).error, "rate_limited");
            await login(newUser(), { headers: { "cf-connecting-ip": "203.0.113.8" } });
        });

        await test("Connections are capped per client IP (IPv6 by /64) and freed on close", async () => {
            const at = (host) => ({ headers: { "cf-connecting-ip": `2001:db8:0:1::${host.toString(16)}` } });
            const held = await Promise.all(Array.from({ length: MAX_CONNECTIONS_PER_IP }, (_, i) => open(at(i + 1))));
            await assert.rejects(open(at(9999)), /Unexpected server response: 40[03]/);
            await open({ headers: { "cf-connecting-ip": "2001:db8:0:2::1" } });
            held[0].close();
            await held[0].waitForDisconnect();
            await new Promise((resolve) => setTimeout(resolve, 50));
            await open(at(9999));
        });
    } finally {
        for (const c of clients) c.close();
        proc.kill("SIGTERM");
        await new Promise((resolve) => (proc.exitCode !== null ? resolve() : proc.once("exit", resolve)));
    }
}

async function runTests() {
    let passed = 0;
    const test = async (name, fn) => {
        await fn();
        passed += 1;
        console.log(`  PASS: ${name}`);
    };

    console.log("Running Vanish relay v2 unit tests...");
    const alice = createTestIdentity("a1b2c3d4e5f60718");
    const bob = createTestIdentity("9988776655443322");
    const mallory = createTestIdentity("deadbeefcafebabe");

    await test("MAX_USERS cap is enforced at 10,000", () => {
        assert.strictEqual(MAX_USERS, 10000);
    });

    await test("isValidId validates DeviceIdManager-style IDs and rejects invalid ones", () => {
        assert.strictEqual(isValidId(alice.userId), true);
        assert.strictEqual(isValidId("user_01-AZ"), true);
        assert.strictEqual(isValidId("abc"), false);
        assert.strictEqual(isValidId("../evil"), false);
        assert.strictEqual(isValidId("a".repeat(65)), false);
        assert.strictEqual(isValidId(null), false);
    });

    await test("verifyIdentityBundle accepts valid Kotlin-format Ed25519 bundle", () => {
        assert.strictEqual(verifyIdentityBundle(alice.bundle), true);
    });

    await test("verifyIdentityBundle rejects tampered userId, x25519, ratchet, signature, version, timestamp", () => {
        assert.strictEqual(verifyIdentityBundle({ ...alice.bundle, userId: bob.userId }), false);
        assert.strictEqual(
            verifyIdentityBundle({ ...alice.bundle, x25519PublicKeyB64: crypto.randomBytes(32).toString("base64") }),
            false
        );
        assert.strictEqual(
            verifyIdentityBundle({ ...alice.bundle, ratchetPublicKeyB64: crypto.randomBytes(32).toString("base64") }),
            false
        );
        const badSig = Buffer.from(alice.bundle.signatureB64, "base64");
        badSig[0] ^= 0xff;
        assert.strictEqual(verifyIdentityBundle({ ...alice.bundle, signatureB64: badSig.toString("base64") }), false);
        assert.strictEqual(verifyIdentityBundle({ ...alice.bundle, version: 1 }), false);
        assert.strictEqual(verifyIdentityBundle({ ...alice.bundle, version: 3 }), false);
        assert.strictEqual(verifyIdentityBundle({ ...alice.bundle, timestampMs: NaN }), false);
        assert.strictEqual(verifyIdentityBundle({ ...alice.bundle, timestampMs: Infinity }), false);
        assert.strictEqual(verifyIdentityBundle({ ...alice.bundle, timestampMs: "12345" }), false);
    });

    await test("verifyEd25519Raw handles malformed inputs safely", () => {
        assert.strictEqual(verifyEd25519Raw("short", Buffer.from("x"), "short"), false);
        assert.strictEqual(verifyEd25519Raw(null, Buffer.from("x"), null), false);
    });

    await test("verifyAuthResponse accepts valid challenge and rejects wrong nonce/key/userId", () => {
        const nonce = crypto.randomBytes(32).toString("base64");
        const wrongNonce = crypto.randomBytes(32).toString("base64");
        assert.strictEqual(verifyAuthResponse(alice.signAuth(nonce), nonce).ok, true);
        assert.strictEqual(verifyAuthResponse(alice.signAuth(nonce), wrongNonce).error, "invalid_challenge");
        assert.strictEqual(verifyAuthResponse(alice.signAuth(nonce, mallory.ed.privateKey), nonce).error, "invalid_signature");
        const spoofed = alice.signAuth(nonce);
        spoofed.userId = bob.userId;
        assert.strictEqual(verifyAuthResponse(spoofed, nonce).error, "invalid_bundle");
    });

    await test("verifyDeleteRequest accepts valid signed delete and rejects tampered/wrong key", () => {
        const del = alice.signDelete(bob.userId, "msg-123");
        assert.strictEqual(verifyDeleteRequest(del, alice.userId, alice.bundle.ed25519PublicKeyB64).ok, true);
        assert.strictEqual(
            verifyDeleteRequest({ ...del, messageId: "msg-999" }, alice.userId, alice.bundle.ed25519PublicKeyB64).error,
            "invalid_signature"
        );
        assert.strictEqual(
            verifyDeleteRequest(alice.signDelete(bob.userId, "msg-123", mallory.ed.privateKey), alice.userId, alice.bundle.ed25519PublicKeyB64).error,
            "invalid_signature"
        );
    });

    await test("isCanonicalBase64 rejects non-canonical, whitespace, URL-safe, and wrong-length values", () => {
        const valid32 = crypto.randomBytes(32).toString("base64");
        const valid64 = crypto.randomBytes(64).toString("base64");
        assert.strictEqual(isCanonicalBase64(valid32, 32), true);
        assert.strictEqual(isCanonicalBase64(valid64, 64), true);
        assert.strictEqual(isCanonicalBase64(valid32, 64), false);
        assert.strictEqual(isCanonicalBase64(valid32.replace(/=+$/, ""), 32), false);
        assert.strictEqual(isCanonicalBase64(` ${valid32}`, 32), false);
        assert.strictEqual(isCanonicalBase64(`${valid32}\n`, 32), false);
        assert.strictEqual(isCanonicalBase64(valid32 + "=", 32), false);
        const nonZeroPad = valid32.slice(0, -2) + "B=";
        assert.strictEqual(isCanonicalBase64(nonZeroPad, 32), false);
        const urlSafeBuf = Buffer.alloc(32, 0xfb); // encodes with '+' and '/' in standard Base64
        const urlSafe = urlSafeBuf.toString("base64").replace(/\+/g, "-").replace(/\//g, "_");
        assert.ok(urlSafe.includes("-") || urlSafe.includes("_"));
        assert.strictEqual(isCanonicalBase64(urlSafe, 32), false);
        assert.strictEqual(isCanonicalBase64(crypto.randomBytes(31).toString("base64"), 32), false);
        assert.strictEqual(isCanonicalBase64("", 32), false);
        assert.strictEqual(isCanonicalBase64(null, 32), false);
    });

    await test("Non-canonical Base64 and wrong-length keys/signatures are rejected across validators", () => {
        const unpaddedX25519 = alice.bundle.x25519PublicKeyB64.replace(/=+$/, "");
        assert.strictEqual(verifyIdentityBundle({ ...alice.bundle, x25519PublicKeyB64: unpaddedX25519 }), false);
        assert.strictEqual(
            verifyIdentityBundle({ ...alice.bundle, ed25519PublicKeyB64: crypto.randomBytes(31).toString("base64") }),
            false
        );
        assert.strictEqual(
            verifyIdentityBundle({ ...alice.bundle, ratchetPublicKeyB64: ` ${alice.bundle.ratchetPublicKeyB64}` }),
            false
        );
        assert.strictEqual(
            verifyIdentityBundle({ ...alice.bundle, signatureB64: alice.bundle.signatureB64.replace(/=+$/, "") }),
            false
        );
        assert.strictEqual(
            verifyIdentityBundle({ ...alice.bundle, timestampMs: 12345.67 }),
            false
        );
        const nonce = crypto.randomBytes(32).toString("base64");
        assert.strictEqual(verifyAuthResponse(alice.signAuth(nonce), nonce.replace(/=+$/, "")).error, "invalid_challenge");
        const authUnpaddedSig = alice.signAuth(nonce);
        authUnpaddedSig.signatureB64 = authUnpaddedSig.signatureB64.replace(/=+$/, "");
        assert.strictEqual(verifyAuthResponse(authUnpaddedSig, nonce).error, "invalid_signature");
        const del = alice.signDelete(bob.userId, "msg-123");
        assert.strictEqual(
            verifyDeleteRequest(
                { ...del, signatureB64: del.signatureB64.replace(/=+$/, "") },
                alice.userId,
                alice.bundle.ed25519PublicKeyB64
            ).error,
            "invalid_signature"
        );
        assert.strictEqual(
            verifyDeleteRequest(del, alice.userId, alice.bundle.ed25519PublicKeyB64.replace(/=+$/, "")).error,
            "invalid_signature"
        );
    });

    await test("verifyDeleteRequest rejects invalid messageId, non-integer timestamp, and stale/future timestamps", () => {
        const now = Date.now();
        assert.strictEqual(DELETE_MAX_SKEW_MS, 5 * 60 * 1000);
        const badId = alice.signDelete(bob.userId, "x");
        assert.strictEqual(verifyDeleteRequest(badId, alice.userId, alice.bundle.ed25519PublicKeyB64).error, "invalid_delete");
        const floatTs = alice.signDelete(bob.userId, "msg-123", undefined, now + 0.5);
        assert.strictEqual(verifyDeleteRequest(floatTs, alice.userId, alice.bundle.ed25519PublicKeyB64).error, "invalid_delete");
        const stale = alice.signDelete(bob.userId, "msg-123", undefined, now - DELETE_MAX_SKEW_MS - 5000);
        assert.strictEqual(verifyDeleteRequest(stale, alice.userId, alice.bundle.ed25519PublicKeyB64).error, "invalid_timestamp");
        const future = alice.signDelete(bob.userId, "msg-123", undefined, now + DELETE_MAX_SKEW_MS + 5000);
        assert.strictEqual(verifyDeleteRequest(future, alice.userId, alice.bundle.ed25519PublicKeyB64).error, "invalid_timestamp");
    });

    await test("Per-sender offline quotas isolate noisy senders and flush resets counts", () => {
        assert.strictEqual(MAX_OFFLINE_PER_SENDER_PER_RECEIVER, 25);
        assert.strictEqual(MAX_OFFLINE_TOTAL_PER_SENDER, 200);
        assert.strictEqual(UNAUTH_TIMEOUT_MS, 15000);
        assert.strictEqual(MAX_AUTH_FAILURES, 5);

        const noisySender = "sender_noisy_0001";
        const quietSender = "sender_quiet_0002";
        const target = "victim_rx_00001";
        const receiversUsed = [target];

        for (let i = 0; i < MAX_OFFLINE_PER_SENDER_PER_RECEIVER; i += 1) {
            assert.deepStrictEqual(queueOffline(target, noisySender, { i }), { ok: true });
        }
        assert.deepStrictEqual(queueOffline(target, noisySender, { overflow: true }), {
            ok: false,
            error: "sender_quota_exceeded"
        });
        // Another sender can still reach the victim
        assert.deepStrictEqual(queueOffline(target, quietSender, { ok: true }), { ok: true });

        // Fill noisy sender's global cap across distinct recipients
        let remaining = MAX_OFFLINE_TOTAL_PER_SENDER - MAX_OFFLINE_PER_SENDER_PER_RECEIVER;
        let rxIdx = 0;
        while (remaining > 0) {
            const rx = `quota_rx_${rxIdx++}`;
            receiversUsed.push(rx);
            const batch = Math.min(remaining, MAX_OFFLINE_PER_SENDER_PER_RECEIVER);
            for (let i = 0; i < batch; i += 1) {
                assert.deepStrictEqual(queueOffline(rx, noisySender, { rx, i }), { ok: true });
            }
            remaining -= batch;
        }
        assert.deepStrictEqual(queueOffline("quota_rx_extra", noisySender, { overflow: true }), {
            ok: false,
            error: "sender_quota_exceeded"
        });

        // Flushing frees sender quota
        const ackingSock = {
            connected: true,
            timeout: () => ({
                emit: (_event, _data, cb) => cb(null, { ok: true })
            })
        };
        for (const rx of receiversUsed) flushOffline(rx, ackingSock);
        assert.deepStrictEqual(queueOffline(target, noisySender, { afterFlush: true }), { ok: true });
        flushOffline(target, ackingSock);
    });

    await test("Invite validation enforces lookupId format, blob size cap (16 KiB), and expiry bounds", () => {
        const now = 1_700_000_000_000;
        assert.strictEqual(isValidLookupId("AbCd1234"), true);
        assert.strictEqual(isValidLookupId("A".repeat(24)), true);
        assert.strictEqual(isValidLookupId("short7"), false);
        assert.strictEqual(isValidLookupId("A".repeat(25)), false);
        assert.strictEqual(isValidLookupId("bad-char!"), false);
        assert.strictEqual(isValidInviteBlob("x".repeat(MAX_INVITE_BLOB_BYTES)), true);
        assert.strictEqual(isValidInviteBlob("x".repeat(MAX_INVITE_BLOB_BYTES + 1)), false);
        assert.strictEqual(isValidInviteBlob(""), false);

        assert.deepStrictEqual(
            createInviteRecord("unit_creator_1", {
                lookupId: "ExpLow01",
                sealedBlob: "opaque",
                expiresAtMs: now + MIN_INVITE_TTL_MS - 1
            }, now),
            { status: "error", error: "invalid_expiry" }
        );
        assert.deepStrictEqual(
            createInviteRecord("unit_creator_1", {
                lookupId: "ExpHigh1",
                sealedBlob: "opaque",
                expiresAtMs: now + MAX_INVITE_TTL_MS + 1
            }, now),
            { status: "error", error: "invalid_expiry" }
        );
        assert.deepStrictEqual(
            createInviteRecord("unit_creator_1", {
                lookupId: "ExpFloat",
                sealedBlob: "opaque",
                expiresAtMs: now + MIN_INVITE_TTL_MS + 0.5
            }, now),
            { status: "error", error: "invalid_expiry" }
        );
        assert.deepStrictEqual(
            createInviteRecord("unit_creator_1", {
                lookupId: "BigBlob1",
                sealedBlob: "b".repeat(MAX_INVITE_BLOB_BYTES + 1),
                expiresAtMs: now + 60_000
            }, now),
            { status: "error", error: "invalid_blob" }
        );
    });

    await test("Invite expiry returns expired and used tombstones expire after 10 minutes", () => {
        const now = 1_700_000_000_000;
        const expId = "ExpireMe1";
        assert.strictEqual(
            createInviteRecord("unit_creator_exp", {
                lookupId: expId,
                sealedBlob: "sealed-exp",
                expiresAtMs: now + MIN_INVITE_TTL_MS
            }, now).status,
            "ok"
        );
        assert.deepStrictEqual(peekInviteRecord(expId, now + MIN_INVITE_TTL_MS), {
            status: "error",
            error: "expired"
        });
        assert.deepStrictEqual(acceptInviteRecord(expId, "accept-blob", () => true, now + MIN_INVITE_TTL_MS), {
            status: "error",
            error: "expired"
        });
        sweepExpiredInvites(now + MIN_INVITE_TTL_MS + 1);
        assert.deepStrictEqual(peekInviteRecord(expId, now + MIN_INVITE_TTL_MS + 1), {
            status: "error",
            error: "not_found"
        });

        const usedId = "TombTest1";
        assert.strictEqual(
            createInviteRecord("unit_creator_tomb", {
                lookupId: usedId,
                sealedBlob: "sealed-tomb",
                expiresAtMs: now + 60_000
            }, now).status,
            "ok"
        );
        const accepted = acceptInviteRecord(usedId, "accept-tomb", () => true, now + 1000);
        assert.strictEqual(accepted.status, "accepted");
        assert.deepStrictEqual(peekInviteRecord(usedId, now + 2000), {
            status: "error",
            error: "already_used"
        });
        assert.deepStrictEqual(acceptInviteRecord(usedId, "accept-2", () => true, now + 2000), {
            status: "error",
            error: "already_used"
        });
        // After 10 min tombstone expiry, sweep deletes it
        sweepExpiredInvites(now + 1000 + USED_INVITE_TOMBSTONE_MS);
        assert.deepStrictEqual(peekInviteRecord(usedId, now + 1000 + USED_INVITE_TOMBSTONE_MS), {
            status: "error",
            error: "not_found"
        });
    });

    await test("An invite PIN can't be guessed: no blob without it, and a few wrong tries destroy the invite", () => {
        const now = 1_700_000_000_000;
        const proof = crypto.randomBytes(32);
        const pinProof = proof.toString("base64");
        const pinHashB64 = crypto.createHash("sha256").update(proof).digest("base64");
        const wrong = () => crypto.randomBytes(32).toString("base64");
        const create = (lookupId, pinHash) =>
            createInviteRecord("unit_creator_pin", { lookupId, sealedBlob: "s", expiresAtMs: now + 60_000, pinHashB64: pinHash }, now);

        assert.deepStrictEqual(create("PinInvite1", "not a hash"), { status: "error", error: "invalid_pin_hash" });
        assert.deepStrictEqual(create("PinInvite1", pinHashB64), { status: "ok", expiresAtMs: now + 60_000, pinProtected: true });

        // Asking without a PIN gives nothing away and costs no try.
        for (let i = 0; i < 20; i++) assert.strictEqual(peekInviteRecord("PinInvite1", now).error, "pin_required");
        assert.strictEqual(acceptInviteRecord("PinInvite1", "a", () => true, now).error, "pin_required");
        assert.strictEqual(peekInviteRecord("PinInvite1", now, wrong()).error, "wrong_pin");
        assert.strictEqual(peekInviteRecord("PinInvite1", now, pinProof).sealedBlob, "s");
        assert.strictEqual(acceptInviteRecord("PinInvite1", "a", () => true, now, pinProof).status, "accepted");

        // Tries through "peek" and "accept" count together, and the right PIN comes too late afterwards.
        create("PinInvite2", pinHashB64);
        for (let i = 1; i < MAX_INVITE_PIN_FAILURES; i++) {
            const result = i % 2 ? peekInviteRecord("PinInvite2", now, wrong()) : acceptInviteRecord("PinInvite2", "a", () => true, now, wrong());
            assert.strictEqual(result.error, "wrong_pin");
        }
        assert.strictEqual(peekInviteRecord("PinInvite2", now, wrong()).error, "too_many_wrong_pins");
        assert.strictEqual(peekInviteRecord("PinInvite2", now, pinProof).error, "already_used");
        assert.strictEqual(acceptInviteRecord("PinInvite2", "a", () => true, now, pinProof).error, "already_used");
        for (const junk of [5, {}, [], true]) {
            create("PinJunk" + typeof junk + String(Array.isArray(junk)), pinHashB64);
            assert.strictEqual(peekInviteRecord("PinJunk" + typeof junk + String(Array.isArray(junk)), now, junk).error, "wrong_pin");
        }
        sweepExpiredInvites(now + 24 * 60 * 60 * 1000);
    });

    await test("The installed libraries have no known security holes, and setup notices old ones", () => {
        const { isOlder, findOld } = require("./check-libraries.js");
        assert.deepStrictEqual(findOld(__dirname), []);
        assert.strictEqual(findOld(path.join(os.tmpdir(), "no-such-folder")).length, 4);
        assert.strictEqual(isOlder("8.18.3", "8.23.4"), true);
        assert.strictEqual(isOlder("8.23.10", "8.23.4"), false);
        assert.strictEqual(isOlder("9.0.0", "8.23.4"), false);
    });

    await test("PINNED_KEYS_FILE defaults to data/pinned_keys.json and handles corrupt/invalid/missing files safely", () => {
        const { PINNED_KEYS_FILE: _unset, ...defaultEnv } = process.env;
        const defaultFile = execFileSync(
            process.execPath,
            ["-e", "process.stdout.write(require(process.argv[1]).PINNED_KEYS_FILE)", path.join(__dirname, "server.js")],
            { env: defaultEnv, encoding: "utf8" }
        );
        assert.strictEqual(defaultFile, path.join(__dirname, "data", "pinned_keys.json"));
        const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "vanish-keys-unit-"));
        try {
            // Missing file (ENOENT) starts empty
            const map = new Map();
            const missingRes = loadPinnedKeysFromDisk(path.join(tmpDir, "missing.json"), map);
            assert.deepStrictEqual(missingRes, { loaded: 0, skipped: 0 });
            assert.strictEqual(map.size, 0);

            // Corrupt JSON loads safely as empty map
            const corruptPath = path.join(tmpDir, "corrupt.json");
            fs.writeFileSync(corruptPath, "{not valid json", "utf8");
            map.set(alice.userId, alice.bundle.ed25519PublicKeyB64);
            const corruptRes = loadPinnedKeysFromDisk(corruptPath, map);
            assert.deepStrictEqual(corruptRes, { loaded: 0, skipped: 0 });
            assert.strictEqual(map.size, 0);

            // Non-object JSON array loads safely as empty map
            const arrayPath = path.join(tmpDir, "array.json");
            fs.writeFileSync(arrayPath, "[]", "utf8");
            assert.deepStrictEqual(loadPinnedKeysFromDisk(arrayPath, map), { loaded: 0, skipped: 0 });
            assert.strictEqual(map.size, 0);

            // Invalid entries are silently skipped while valid ones load
            const mixedPath = path.join(tmpDir, "mixed.json");
            const validPub = alice.bundle.ed25519PublicKeyB64;
            const unpaddedPub = validPub.replace(/=+$/, "");
            const shortPub = crypto.randomBytes(31).toString("base64");
            const mixedObj = {
                [alice.userId]: validPub,
                "bad|id": bob.bundle.ed25519PublicKeyB64,
                "ab": bob.bundle.ed25519PublicKeyB64,
                "non_canon_01": unpaddedPub,
                "short_key_01": shortPub,
                "not_string_1": { nested: true }
            };
            fs.writeFileSync(mixedPath, JSON.stringify(mixedObj), "utf8");
            const mixedRes = loadPinnedKeysFromDisk(mixedPath, map);
            assert.strictEqual(mixedRes.loaded, 1);
            assert.strictEqual(mixedRes.skipped, 5);
            assert.strictEqual(map.size, 1);
            assert.strictEqual(map.get(alice.userId), validPub);

            // Memory mode skips disk writes
            assert.strictEqual(savePinnedKeysToDisk("memory", map), false);

            // Atomic save creates parent dir (0700), file (0600), and leaves no .tmp file
            const nestedFile = path.join(tmpDir, "nested", "pinned_keys.json");
            assert.strictEqual(savePinnedKeysToDisk(nestedFile, map), true);
            const entries = fs.readdirSync(path.dirname(nestedFile));
            assert.deepStrictEqual(entries, ["pinned_keys.json"]);
            const fileMode = fs.statSync(nestedFile).mode & 0o777;
            assert.strictEqual(fileMode, 0o600);
            const saved = JSON.parse(fs.readFileSync(nestedFile, "utf8"));
            assert.deepStrictEqual(saved, { [alice.userId]: validPub });
        } finally {
            fs.rmSync(tmpDir, { recursive: true, force: true });
        }
    });

    await test("verifyCallSignal accepts valid offer, answer, ice, and control signals", () => {
        assert.strictEqual(CALL_ID_REGEX instanceof RegExp, true);
        assert.strictEqual(MAX_SDP_BYTES, 32 * 1024);
        assert.strictEqual(MAX_ICE_BYTES, 4 * 1024);
        assert.strictEqual(CALL_SIGNAL_MAX_SKEW_MS, 5 * 60 * 1000);
        assert.strictEqual(RATE_LIMIT_MAX_ICE_EVENTS, 60);
        assert.deepStrictEqual([...ALLOWED_MEDIA_TYPES], ["audio", "video"]);
        assert.deepStrictEqual([...ALLOWED_CALL_ACTIONS], ["reject", "busy", "cancel", "end"]);

        const sampleSdp = "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99\r\n";
        const sampleIce = JSON.stringify({ candidate: "candidate:1 1 udp 2130706431 192.0.2.1 54321 typ host", sdpMid: "0", sdpMLineIndex: 0 });
        const callId = "call_abc12345";
        const key = alice.bundle.ed25519PublicKeyB64;

        for (const mediaType of ALLOWED_MEDIA_TYPES) {
            const offer = alice.signCallOffer(callId, bob.userId, mediaType, sampleSdp);
            assert.deepStrictEqual(verifyCallSignal("offer", offer, key), { ok: true, to: bob.userId });
        }
        const answer = alice.signCallAnswer(callId, bob.userId, sampleSdp);
        assert.deepStrictEqual(verifyCallSignal("answer", answer, key), { ok: true, to: bob.userId });

        const ice = alice.signCallIce(callId, bob.userId, sampleIce);
        assert.deepStrictEqual(verifyCallSignal("ice", ice, key), { ok: true, to: bob.userId });

        for (const action of ALLOWED_CALL_ACTIONS) {
            const ctrl = alice.signCallControl(callId, bob.userId, action);
            assert.deepStrictEqual(verifyCallSignal("control", ctrl, key), { ok: true, to: bob.userId });
        }
    });

    await test("verifyCallSignal rejects tampered SDP, missing fingerprint, stale ts, bad callId, oversize, wrong key, and self-call", () => {
        const sampleSdp = "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99\r\n";
        const noFpSdp = "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\n";
        const sampleIce = "candidate:1 1 udp 2130706431 192.0.2.1 54321 typ host";
        const callId = "call_xyz98765";
        const key = alice.bundle.ed25519PublicKeyB64;

        // Tampered SDP
        const offer = alice.signCallOffer(callId, bob.userId, "video", sampleSdp);
        assert.strictEqual(
            verifyCallSignal("offer", { ...offer, sdp: sampleSdp + "a=sendrecv\r\n" }, key).error,
            "invalid_signature"
        );

        // Missing DTLS fingerprint on offer and answer
        assert.strictEqual(
            verifyCallSignal("offer", alice.signCallOffer(callId, bob.userId, "audio", noFpSdp), key).error,
            "missing_fingerprint"
        );
        assert.strictEqual(
            verifyCallSignal("answer", alice.signCallAnswer(callId, bob.userId, noFpSdp), key).error,
            "missing_fingerprint"
        );

        // Stale & future & non-integer timestamps
        assert.strictEqual(
            verifyCallSignal("offer", alice.signCallOffer(callId, bob.userId, "audio", sampleSdp, undefined, Date.now() - CALL_SIGNAL_MAX_SKEW_MS - 1000), key).error,
            "invalid_timestamp"
        );
        assert.strictEqual(
            verifyCallSignal("control", alice.signCallControl(callId, bob.userId, "end", undefined, Date.now() + CALL_SIGNAL_MAX_SKEW_MS + 1000), key).error,
            "invalid_timestamp"
        );
        assert.strictEqual(
            verifyCallSignal("control", alice.signCallControl(callId, bob.userId, "end", undefined, Date.now() + 0.5), key).error,
            "invalid_timestamp"
        );

        // Invalid callId
        for (const badId of ["short", "a".repeat(49), "bad!callid", "", undefined]) {
            assert.strictEqual(
                verifyCallSignal("control", alice.signCallControl(badId, bob.userId, "cancel"), key).error,
                "invalid_call_id"
            );
        }

        // Oversized SDP & ICE
        const bigSdp = `a=fingerprint:sha-256 AA\r\n${"x".repeat(MAX_SDP_BYTES)}`;
        assert.strictEqual(
            verifyCallSignal("offer", alice.signCallOffer(callId, bob.userId, "video", bigSdp), key).error,
            "invalid_sdp"
        );
        const bigIce = "c".repeat(MAX_ICE_BYTES + 1);
        assert.strictEqual(
            verifyCallSignal("ice", alice.signCallIce(callId, bob.userId, bigIce), key).error,
            "invalid_ice"
        );

        // Wrong Ed25519 key
        assert.strictEqual(
            verifyCallSignal("offer", alice.signCallOffer(callId, bob.userId, "audio", sampleSdp, mallory.ed.privateKey), key).error,
            "invalid_signature"
        );
        assert.strictEqual(
            verifyCallSignal("ice", alice.signCallIce(callId, bob.userId, sampleIce, mallory.ed.privateKey), key).error,
            "invalid_signature"
        );

        // Self-call
        assert.strictEqual(
            verifyCallSignal("offer", alice.signCallOffer(callId, alice.userId, "audio", sampleSdp), key).error,
            "invalid_routing"
        );

        // Invalid mediaType and action
        assert.strictEqual(
            verifyCallSignal("offer", alice.signCallOffer(callId, bob.userId, "screen", sampleSdp), key).error,
            "invalid_media_type"
        );
        assert.strictEqual(
            verifyCallSignal("control", alice.signCallControl(callId, bob.userId, "mute"), key).error,
            "invalid_action"
        );
    });

    console.log("Running Vanish relay v2 live integration tests...");
    const port = await getFreePort();
    const proc = await startServer(port);
    const clients = [];
    const makeClient = (options) => {
        const c = new MiniSocketIOClient(port, options);
        clients.push(c);
        return c;
    };

    try {
        await test("GET /health returns 200 and protocol 2; unknown route returns 404", async () => {
            const health = await httpGet(port, "/health");
            assert.strictEqual(health.statusCode, 200);
            assert.deepStrictEqual(JSON.parse(health.body), { status: "ok", protocol: 2 });
            const missing = await httpGet(port, "/nonexistent");
            assert.strictEqual(missing.statusCode, 404);
        });

        await test("Unauthenticated send_message is rejected", async () => {
            const c = makeClient();
            await c.connect();
            await c.waitForEvent("auth_challenge");
            const res = await c.emitWithAck("send_message", { protocol: 2, envelope: "opaque" });
            assert.deepStrictEqual(res, { status: "error", error: "unauthenticated" });
            c.close();
        });

        await test("Auth challenge rejects wrong nonce and wrong key, accepts valid Ed25519 signature", async () => {
            const c = makeClient();
            await c.connect();
            const { nonce } = await c.waitForEvent("auth_challenge");
            const badNonce = await c.emitWithAck("auth_response", alice.signAuth(crypto.randomBytes(32).toString("base64")));
            assert.deepStrictEqual(badNonce, { status: "error", error: "invalid_challenge" });
            const badKey = await c.emitWithAck("auth_response", alice.signAuth(nonce, mallory.ed.privateKey));
            assert.deepStrictEqual(badKey, { status: "error", error: "invalid_signature" });
            const ok = await c.emitWithAck("auth_response", alice.signAuth(nonce));
            assert.deepStrictEqual(ok, { status: "authenticated" });
        });

        const aliceSock1 = clients[clients.length - 1];

        await test("Identity key hijacking for pinned userId is rejected", async () => {
            const attacker = makeClient();
            await attacker.connect();
            const { nonce } = await attacker.waitForEvent("auth_challenge");
            const impersonate = createTestIdentity(alice.userId);
            const res = await attacker.emitWithAck("auth_response", impersonate.signAuth(nonce));
            assert.deepStrictEqual(res, { status: "error", error: "identity_key_mismatch" });
            attacker.close();
        });

        await test("Duplicate login disconnects old active socket cleanly", async () => {
            const aliceSock2 = makeClient();
            await aliceSock2.connect();
            const { nonce } = await aliceSock2.waitForEvent("auth_challenge");
            const ok = await aliceSock2.emitWithAck("auth_response", alice.signAuth(nonce));
            assert.deepStrictEqual(ok, { status: "authenticated" });
            await aliceSock1.waitForDisconnect();
            assert.strictEqual(aliceSock1.disconnected, true);
        });

        const aliceSock = clients[clients.length - 1];

        await test("Spoofed senderId and non-v2 payloads are rejected", async () => {
            const legacy = await aliceSock.emitWithAck("send_message", {
                protocol: 1,
                receiverId: bob.userId,
                senderId: alice.userId,
                envelope: "legacy"
            });
            assert.deepStrictEqual(legacy, { status: "error", error: "protocol_v2_required" });

            const spoof = await aliceSock.emitWithAck("send_message", {
                protocol: 2,
                receiverId: bob.userId,
                senderId: bob.userId,
                envelope: "spoofed"
            });
            assert.deepStrictEqual(spoof, { status: "error", error: "invalid_routing" });
        });

        await test("Offline queue preserves strict FIFO order and flushes on auth", async () => {
            for (let i = 1; i <= 3; i += 1) {
                const ack = await aliceSock.emitWithAck("send_message", {
                    protocol: 2,
                    receiverId: bob.userId,
                    senderId: alice.userId,
                    messageId: `seq-${i}`,
                    envelope: `opaque-blob-${i}`
                });
                assert.deepStrictEqual(ack, { status: "queued" });
            }

            const bobSock = makeClient();
            await bobSock.connect();
            const { nonce } = await bobSock.waitForEvent("auth_challenge");
            const authAck = await bobSock.emitWithAck("auth_response", bob.signAuth(nonce));
            assert.deepStrictEqual(authAck, { status: "authenticated" });

            const m1 = await bobSock.waitForEvent("new_message");
            const m2 = await bobSock.waitForEvent("new_message");
            const m3 = await bobSock.waitForEvent("new_message");
            assert.deepStrictEqual(
                [m1.messageId, m2.messageId, m3.messageId],
                ["seq-1", "seq-2", "seq-3"]
            );

            const bundle = await bobSock.emitWithAck("get_bundle", alice.userId);
            assert.strictEqual(bundle.ed25519PublicKeyB64, alice.bundle.ed25519PublicKeyB64);

            const badDelete = await aliceSock.emitWithAck(
                "delete_message",
                alice.signDelete(bob.userId, "seq-1", mallory.ed.privateKey)
            );
            assert.deepStrictEqual(badDelete, { status: "error", error: "invalid_signature" });

            const validDelete = alice.signDelete(bob.userId, "seq-1");
            const delAck = await aliceSock.emitWithAck("delete_message", validDelete);
            assert.deepStrictEqual(delAck, { status: "ok" });
            const receivedDelete = await bobSock.waitForEvent("delete_message");
            assert.strictEqual(receivedDelete.messageId, "seq-1");
        });

        await test("auth_response disconnects after 5 failed attempts", async () => {
            const c = makeClient();
            await c.connect();
            await c.waitForEvent("auth_challenge");
            for (let i = 0; i < MAX_AUTH_FAILURES; i += 1) {
                const res = await c.emitWithAck("auth_response", alice.signAuth(crypto.randomBytes(32).toString("base64")));
                assert.deepStrictEqual(res, { status: "error", error: "invalid_challenge" });
            }
            await c.waitForDisconnect();
            assert.strictEqual(c.disconnected, true);
        });

        await test("auth_response is rate-limited", async () => {
            const c = makeClient();
            await c.connect();
            await c.waitForEvent("auth_challenge");
            for (let i = 0; i < 40; i += 1) {
                c.ws.send(`42${JSON.stringify(["request_auth_challenge"])}`);
            }
            // Wait briefly for the server to process the burst in order
            await new Promise((resolve) => setTimeout(resolve, 100));
            const res = await c.emitWithAck("auth_response", alice.signAuth(crypto.randomBytes(32).toString("base64")));
            assert.deepStrictEqual(res, { status: "error", error: "rate_limited" });
            c.close();
        });

        await test("Live delete_message rejects stale timestamps", async () => {
            const staleDel = alice.signDelete(bob.userId, "seq-1", undefined, Date.now() - DELETE_MAX_SKEW_MS - 10000);
            const res = await aliceSock.emitWithAck("delete_message", staleDel);
            assert.deepStrictEqual(res, { status: "error", error: "invalid_timestamp" });
        });

        await test("Re-authenticating as a different userId clears the old activeSockets entry", async () => {
            const charlie = createTestIdentity("c0ffee1122334455");
            const dave = createTestIdentity("d00d112233445566");
            const shared = makeClient();
            await shared.connect();
            const c1 = await shared.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await shared.emitWithAck("auth_response", charlie.signAuth(c1.nonce)), {
                status: "authenticated"
            });

            shared.ws.send(`42${JSON.stringify(["request_auth_challenge"])}`);
            const c2 = await shared.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await shared.emitWithAck("auth_response", dave.signAuth(c2.nonce)), {
                status: "authenticated"
            });

            // A message sent to charlie must now be queued offline, not delivered to shared
            const ack = await aliceSock.emitWithAck("send_message", {
                protocol: 2,
                receiverId: charlie.userId,
                senderId: alice.userId,
                messageId: "post-switch-1",
                envelope: "opaque-after-switch"
            });
            assert.deepStrictEqual(ack, { status: "queued" });
            shared.close();
        });

        await test("GET /i/:lookupId returns neutral HTML (no Vanish branding) and does NOT consume invite", async () => {
            const lookupId = "InvLive0001";
            const sealedBlob = "opaque-invite-blob-1";
            const expiresAtMs = Date.now() + 5 * 60 * 1000;
            const createRes = await aliceSock.emitWithAck("create_invite", { lookupId, sealedBlob, expiresAtMs });
            assert.deepStrictEqual(createRes, { status: "ok", expiresAtMs });

            const preview1 = await httpGet(port, `/i/${lookupId}`);
            assert.strictEqual(preview1.statusCode, 200);
            assert.ok(preview1.body.includes("Open this code in your app."));
            assert.strictEqual(/vanish/i.test(preview1.body), false, "HTML must not contain Vanish branding");

            // Unknown lookupId returns identical neutral page (no existence oracle)
            const previewMissing = await httpGet(port, "/i/DoesNotExist99");
            assert.strictEqual(previewMissing.statusCode, 200);
            assert.strictEqual(previewMissing.body, preview1.body);

            // Second bot fetch still leaves invite untouched for peek_invite
            await httpGet(port, `/i/${lookupId}`);
            const bobSock = makeClient();
            await bobSock.connect();
            const { nonce } = await bobSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await bobSock.emitWithAck("auth_response", bob.signAuth(nonce)), {
                status: "authenticated"
            });

            const peek1 = await bobSock.emitWithAck("peek_invite", lookupId);
            assert.deepStrictEqual(peek1, { status: "ok", sealedBlob, expiresAtMs });
            const peek2 = await bobSock.emitWithAck("peek_invite", lookupId);
            assert.deepStrictEqual(peek2, { status: "ok", sealedBlob, expiresAtMs });

            // Atomic single-use accept delivers invite_accepted live to Alice
            const acceptRes = await bobSock.emitWithAck("accept_invite", {
                lookupId,
                sealedAcceptBlob: "opaque-accept-blob-1"
            });
            assert.deepStrictEqual(acceptRes, { status: "accepted" });

            const acceptedEvent = await aliceSock.waitForEvent("invite_accepted");
            assert.deepStrictEqual(acceptedEvent, {
                lookupId,
                sealedAcceptBlob: "opaque-accept-blob-1"
            });

            // Second accept and subsequent peek both return already_used
            const accept2 = await bobSock.emitWithAck("accept_invite", {
                lookupId,
                sealedAcceptBlob: "opaque-accept-blob-2"
            });
            assert.deepStrictEqual(accept2, { status: "error", error: "already_used" });
            const peekAfter = await bobSock.emitWithAck("peek_invite", lookupId);
            assert.deepStrictEqual(peekAfter, { status: "error", error: "already_used" });
            bobSock.close();
        });

        await test("An invite with a PIN works over the network, for old and new request formats", async () => {
            const lookupId = "InvPin00001";
            const proof = crypto.randomBytes(32);
            const pinProofB64 = proof.toString("base64");
            const expiresAtMs = Date.now() + 5 * 60 * 1000;
            const joiner = makeClient();
            await joiner.connect();
            const { nonce } = await joiner.waitForEvent("auth_challenge");
            const identity = createTestIdentity("99887766aabbccdd");
            assert.strictEqual((await joiner.emitWithAck("auth_response", identity.signAuth(nonce))).status, "authenticated");

            const created = await aliceSock.emitWithAck("create_invite", {
                lookupId, sealedBlob: "pin-blob", expiresAtMs,
                pinHashB64: crypto.createHash("sha256").update(proof).digest("base64")
            });
            assert.deepStrictEqual(created, { status: "ok", expiresAtMs, pinProtected: true });
            assert.deepStrictEqual(await joiner.emitWithAck("peek_invite", lookupId), { status: "error", error: "pin_required" });
            assert.deepStrictEqual(await joiner.emitWithAck("peek_invite", null), { status: "error", error: "not_found" });
            assert.strictEqual((await joiner.emitWithAck("peek_invite", { lookupId, pinProofB64 })).sealedBlob, "pin-blob");
            assert.strictEqual(
                (await joiner.emitWithAck("accept_invite", { lookupId, sealedAcceptBlob: "x" })).error,
                "pin_required"
            );
            assert.deepStrictEqual(
                await joiner.emitWithAck("accept_invite", { lookupId, sealedAcceptBlob: "pin-accept", pinProofB64 }),
                { status: "accepted" }
            );
            assert.deepStrictEqual(await aliceSock.waitForEvent("invite_accepted"), { lookupId, sealedAcceptBlob: "pin-accept" });
            joiner.close();
        });

        await test("Offline creator receives queued invite_accepted upon next auth_response", async () => {
            const creator = createTestIdentity("11223344aabbccdd");
            const joiner = createTestIdentity("eeff001122334455");
            const lookupId = "InvOffline1";
            const expiresAtMs = Date.now() + 5 * 60 * 1000;

            const creatorSock1 = makeClient();
            await creatorSock1.connect();
            const c1 = await creatorSock1.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await creatorSock1.emitWithAck("auth_response", creator.signAuth(c1.nonce)), {
                status: "authenticated"
            });
            assert.deepStrictEqual(
                await creatorSock1.emitWithAck("create_invite", { lookupId, sealedBlob: "offline-sealed", expiresAtMs }),
                { status: "ok", expiresAtMs }
            );
            creatorSock1.close();
            await creatorSock1.waitForDisconnect();
            await new Promise((r) => setTimeout(r, 50));

            const joinerSock = makeClient();
            await joinerSock.connect();
            const j1 = await joinerSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await joinerSock.emitWithAck("auth_response", joiner.signAuth(j1.nonce)), {
                status: "authenticated"
            });
            assert.deepStrictEqual(
                await joinerSock.emitWithAck("accept_invite", { lookupId, sealedAcceptBlob: "offline-accept-blob" }),
                { status: "accepted" }
            );
            joinerSock.close();

            // Creator reconnects and immediately receives invite_accepted
            const creatorSock2 = makeClient();
            await creatorSock2.connect();
            const c2 = await creatorSock2.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await creatorSock2.emitWithAck("auth_response", creator.signAuth(c2.nonce)), {
                status: "authenticated"
            });
            const event = await creatorSock2.waitForEvent("invite_accepted");
            assert.deepStrictEqual(event, { lookupId, sealedAcceptBlob: "offline-accept-blob" });
            creatorSock2.close();
        });

        await test("Per-user active invite cap (max 10) and oversized/invalid payloads are rejected", async () => {
            const capUser = createTestIdentity("cafe0000babe0001");
            const capSock = makeClient();
            await capSock.connect();
            const ch = await capSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await capSock.emitWithAck("auth_response", capUser.signAuth(ch.nonce)), {
                status: "authenticated"
            });

            const expiresAtMs = Date.now() + 5 * 60 * 1000;
            for (let i = 0; i < MAX_ACTIVE_INVITES_PER_CREATOR; i += 1) {
                const res = await capSock.emitWithAck("create_invite", {
                    lookupId: `CapInvite${String(i).padStart(2, "0")}`,
                    sealedBlob: `blob-${i}`,
                    expiresAtMs
                });
                assert.strictEqual(res.status, "ok");
            }
            const overflow = await capSock.emitWithAck("create_invite", {
                lookupId: "CapInvite99",
                sealedBlob: "blob-overflow",
                expiresAtMs
            });
            assert.deepStrictEqual(overflow, { status: "error", error: "invite_limit_exceeded" });

            const oversized = await capSock.emitWithAck("create_invite", {
                lookupId: "Oversized01",
                sealedBlob: "z".repeat(MAX_INVITE_BLOB_BYTES + 1),
                expiresAtMs
            });
            assert.deepStrictEqual(oversized, { status: "error", error: "invalid_blob" });

            const badExpiry = await capSock.emitWithAck("create_invite", {
                lookupId: "BadExpiry01",
                sealedBlob: "tiny",
                expiresAtMs: Date.now() + 1000
            });
            assert.deepStrictEqual(badExpiry, { status: "error", error: "invalid_expiry" });

            const unauthSock = makeClient();
            await unauthSock.connect();
            await unauthSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(
                await unauthSock.emitWithAck("create_invite", { lookupId: "UnauthInv1", sealedBlob: "x", expiresAtMs }),
                { status: "error", error: "unauthenticated" }
            );
            assert.deepStrictEqual(
                await unauthSock.emitWithAck("accept_invite", { lookupId: "UnauthInv1", sealedAcceptBlob: "x" }),
                { status: "error", error: "unauthenticated" }
            );
            assert.deepStrictEqual(
                await unauthSock.emitWithAck("peek_invite", "UnauthInv1"),
                { status: "error", error: "unauthenticated" }
            );
            unauthSock.close();
            capSock.close();
        });

        await test("Live delivery ACK: client replying { ok: true } gets delivered and queue stays empty", async () => {
            const sender = createTestIdentity("aa01010101010101");
            const receiver = createTestIdentity("bb02020202020202");

            const sSock = makeClient();
            await sSock.connect();
            const sCh = await sSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await sSock.emitWithAck("auth_response", sender.signAuth(sCh.nonce)), {
                status: "authenticated"
            });

            const rSock = makeClient({ messageAckMode: "ok" });
            await rSock.connect();
            const rCh = await rSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await rSock.emitWithAck("auth_response", receiver.signAuth(rCh.nonce)), {
                status: "authenticated"
            });

            const sendRes = await sSock.emitWithAck("send_message", {
                protocol: 2,
                receiverId: receiver.userId,
                senderId: sender.userId,
                messageId: "live-ack-1",
                envelope: "opaque-live-ack"
            });
            assert.deepStrictEqual(sendRes, { status: "delivered" });
            const received = await rSock.waitForEvent("new_message");
            assert.strictEqual(received.messageId, "live-ack-1");

            // Reconnect receiver and confirm queue is empty (no duplicate delivery)
            rSock.close();
            await rSock.waitForDisconnect();
            const rSock2 = makeClient({ messageAckMode: "ok" });
            await rSock2.connect();
            const rCh2 = await rSock2.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await rSock2.emitWithAck("auth_response", receiver.signAuth(rCh2.nonce)), {
                status: "authenticated"
            });
            let gotDuplicate = false;
            try {
                await rSock2.waitForEvent("new_message", 300);
                gotDuplicate = true;
            } catch {
                gotDuplicate = false;
            }
            assert.strictEqual(gotDuplicate, false, "Queue must stay empty after live { ok: true } ACK");

            sSock.close();
            rSock2.close();
        });

        await test("Live delivery ACK: non-replying client times out after 3s and server auto-queues", async () => {
            const sender = createTestIdentity("aa03030303030303");
            const receiver = createTestIdentity("bb04040404040404");

            const sSock = makeClient();
            await sSock.connect();
            const sCh = await sSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await sSock.emitWithAck("auth_response", sender.signAuth(sCh.nonce)), {
                status: "authenticated"
            });

            const silentSock = makeClient({ messageAckMode: "silent" });
            await silentSock.connect();
            const rCh = await silentSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await silentSock.emitWithAck("auth_response", receiver.signAuth(rCh.nonce)), {
                status: "authenticated"
            });

            const startedAt = Date.now();
            const sendRes = await sSock.emitWithAck("send_message", {
                protocol: 2,
                receiverId: receiver.userId,
                senderId: sender.userId,
                messageId: "live-timeout-1",
                envelope: "opaque-timeout"
            }, DELIVERY_ACK_TIMEOUT_MS + 2500);
            const elapsed = Date.now() - startedAt;
            assert.deepStrictEqual(sendRes, { status: "queued" });
            assert.ok(elapsed >= DELIVERY_ACK_TIMEOUT_MS - 150, `Expected ~3s ACK wait, got ${elapsed}ms`);

            silentSock.close();
            await silentSock.waitForDisconnect();

            // Reconnect with normal ACK mode -> queued message is delivered
            const ackSock = makeClient({ messageAckMode: "ok" });
            await ackSock.connect();
            const rCh2 = await ackSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await ackSock.emitWithAck("auth_response", receiver.signAuth(rCh2.nonce)), {
                status: "authenticated"
            });
            const flushed = await ackSock.waitForEvent("new_message");
            assert.strictEqual(flushed.messageId, "live-timeout-1");

            sSock.close();
            ackSock.close();
        });

        await test("Offline flush keeps message queued without ACK, deletes ONLY after { ok: true }", async () => {
            const sender = createTestIdentity("aa05050505050505");
            const receiver = createTestIdentity("bb06060606060606");

            const sSock = makeClient();
            await sSock.connect();
            const sCh = await sSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await sSock.emitWithAck("auth_response", sender.signAuth(sCh.nonce)), {
                status: "authenticated"
            });

            assert.deepStrictEqual(
                await sSock.emitWithAck("send_message", {
                    protocol: 2,
                    receiverId: receiver.userId,
                    senderId: sender.userId,
                    messageId: "flush-persist-1",
                    envelope: "opaque-flush-persist"
                }),
                { status: "queued" }
            );

            // Attempt 1: receiver connects but does NOT ACK -> wait for 3s timeout, then disconnect
            const silentSock = makeClient({ messageAckMode: "silent" });
            await silentSock.connect();
            const ch1 = await silentSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await silentSock.emitWithAck("auth_response", receiver.signAuth(ch1.nonce)), {
                status: "authenticated"
            });
            const received1 = await silentSock.waitForEvent("new_message");
            assert.strictEqual(received1.messageId, "flush-persist-1");
            await new Promise((r) => setTimeout(r, DELIVERY_ACK_TIMEOUT_MS + 300));
            silentSock.close();
            await silentSock.waitForDisconnect();

            // Attempt 2: receiver connects and sends { ok: true } -> message MUST still be queued and delivered!
            const okSock = makeClient({ messageAckMode: "ok" });
            await okSock.connect();
            const ch2 = await okSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await okSock.emitWithAck("auth_response", receiver.signAuth(ch2.nonce)), {
                status: "authenticated"
            });
            const received2 = await okSock.waitForEvent("new_message");
            assert.strictEqual(received2.messageId, "flush-persist-1");
            await new Promise((r) => setTimeout(r, 150));
            okSock.close();
            await okSock.waitForDisconnect();

            // Attempt 3: receiver reconnects -> message MUST now be deleted from queue!
            const checkSock = makeClient({ messageAckMode: "ok" });
            await checkSock.connect();
            const ch3 = await checkSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await checkSock.emitWithAck("auth_response", receiver.signAuth(ch3.nonce)), {
                status: "authenticated"
            });
            let gotAgain = false;
            try {
                await checkSock.waitForEvent("new_message", 300);
                gotAgain = true;
            } catch {
                gotAgain = false;
            }
            assert.strictEqual(gotAgain, false, "Message must be deleted ONLY after { ok: true } ACK");

            sSock.close();
            checkSock.close();
        });

        await test("Non-ok ACK ({ ok: false }) keeps live and flushed messages queued safely", async () => {
            const sender = createTestIdentity("aa07070707070707");
            const receiver = createTestIdentity("bb08080808080808");

            const sSock = makeClient();
            await sSock.connect();
            const sCh = await sSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await sSock.emitWithAck("auth_response", sender.signAuth(sCh.nonce)), {
                status: "authenticated"
            });

            // Live send with { ok: false } ACK -> server must auto-queue
            const falseSock = makeClient({ messageAckMode: "false" });
            await falseSock.connect();
            const ch1 = await falseSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await falseSock.emitWithAck("auth_response", receiver.signAuth(ch1.nonce)), {
                status: "authenticated"
            });

            const liveRes = await sSock.emitWithAck("send_message", {
                protocol: 2,
                receiverId: receiver.userId,
                senderId: sender.userId,
                messageId: "false-ack-1",
                envelope: "opaque-false-ack"
            });
            assert.deepStrictEqual(liveRes, { status: "queued" });
            falseSock.close();
            await falseSock.waitForDisconnect();

            // Flush attempt with { ok: false } ACK -> must STILL stay queued
            const falseFlushSock = makeClient({ messageAckMode: "false" });
            await falseFlushSock.connect();
            const ch2 = await falseFlushSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await falseFlushSock.emitWithAck("auth_response", receiver.signAuth(ch2.nonce)), {
                status: "authenticated"
            });
            const mFlushFalse = await falseFlushSock.waitForEvent("new_message");
            assert.strictEqual(mFlushFalse.messageId, "false-ack-1");
            await new Promise((r) => setTimeout(r, 150));
            falseFlushSock.close();
            await falseFlushSock.waitForDisconnect();

            // Final reconnect with { ok: true } ACK -> delivers and deletes
            const okSock = makeClient({ messageAckMode: "ok" });
            await okSock.connect();
            const ch3 = await okSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await okSock.emitWithAck("auth_response", receiver.signAuth(ch3.nonce)), {
                status: "authenticated"
            });
            const mFlushOk = await okSock.waitForEvent("new_message");
            assert.strictEqual(mFlushOk.messageId, "false-ack-1");
            await new Promise((r) => setTimeout(r, 150));
            okSock.close();
            await okSock.waitForDisconnect();

            // Confirm empty after { ok: true }
            const checkSock = makeClient({ messageAckMode: "ok" });
            await checkSock.connect();
            const ch4 = await checkSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await checkSock.emitWithAck("auth_response", receiver.signAuth(ch4.nonce)), {
                status: "authenticated"
            });
            let gotDuplicate = false;
            try {
                await checkSock.waitForEvent("new_message", 300);
                gotDuplicate = true;
            } catch {
                gotDuplicate = false;
            }
            assert.strictEqual(gotDuplicate, false, "Queue must be empty after eventual { ok: true } ACK");

            sSock.close();
            checkSock.close();
        });

        await test("WebRTC call signaling relays offer/answer/ice/control and rejects spoofed, missing-fp, and offline calls", async () => {
            const caller = createTestIdentity("ca11a11ce0000001");
            const callee = createTestIdentity("ca11b0b000000002");
            const offlineUser = createTestIdentity("ca110ff110000003");
            const sampleSdp = "v=0\r\no=- 42 2 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 11:22:33:44:55:66:77:88:99:00:AA:BB:CC:DD:EE:FF:11:22:33:44:55:66:77:88:99:00:AA:BB:CC:DD:EE:FF\r\n";
            const sampleIce = JSON.stringify({ candidate: "candidate:1 1 udp 2130706431 192.0.2.1 55555 typ host", sdpMid: "0", sdpMLineIndex: 0 });
            const callId = "call_live_00001";

            // Unauthenticated call_offer rejected
            const unauth = makeClient();
            await unauth.connect();
            await unauth.waitForEvent("auth_challenge");
            assert.deepStrictEqual(
                await unauth.emitWithAck("call_offer", caller.signCallOffer(callId, callee.userId, "audio", sampleSdp)),
                { ok: false, error: "unauthenticated" }
            );
            unauth.close();

            const callerSock = makeClient();
            await callerSock.connect();
            const cCh = await callerSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await callerSock.emitWithAck("auth_response", caller.signAuth(cCh.nonce)), {
                status: "authenticated"
            });

            // Offline recipient returns user_offline and is NOT queued in offlineMessages
            const offlineOffer = caller.signCallOffer(callId, offlineUser.userId, "video", sampleSdp);
            assert.deepStrictEqual(await callerSock.emitWithAck("call_offer", offlineOffer), {
                ok: false,
                error: "user_offline"
            });
            const offlineSock = makeClient();
            await offlineSock.connect();
            const oCh = await offlineSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await offlineSock.emitWithAck("auth_response", offlineUser.signAuth(oCh.nonce)), {
                status: "authenticated"
            });
            let receivedQueuedOffer = false;
            try {
                await offlineSock.waitForEvent("call_offer", 250);
                receivedQueuedOffer = true;
            } catch {
                receivedQueuedOffer = false;
            }
            assert.strictEqual(receivedQueuedOffer, false, "Call offers must never be queued offline");
            offlineSock.close();

            // Authenticate callee
            const calleeSock = makeClient();
            await calleeSock.connect();
            const bCh = await calleeSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(await calleeSock.emitWithAck("auth_response", callee.signAuth(bCh.nonce)), {
                status: "authenticated"
            });

            // Spoofed `from` rejected
            const spoofedOffer = callee.signCallOffer(callId, caller.userId, "audio", sampleSdp);
            assert.deepStrictEqual(await callerSock.emitWithAck("call_offer", spoofedOffer), {
                ok: false,
                error: "invalid_routing"
            });

            // Missing DTLS fingerprint rejected
            const noFpOffer = caller.signCallOffer(callId, callee.userId, "audio", "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n");
            assert.deepStrictEqual(await callerSock.emitWithAck("call_offer", noFpOffer), {
                ok: false,
                error: "missing_fingerprint"
            });

            // Valid call_offer relayed verbatim
            const validOffer = caller.signCallOffer(callId, callee.userId, "video", sampleSdp);
            assert.deepStrictEqual(await callerSock.emitWithAck("call_offer", validOffer), { ok: true });
            const receivedOffer = await calleeSock.waitForEvent("call_offer");
            assert.deepStrictEqual(receivedOffer, validOffer);

            // Valid call_answer relayed verbatim
            const validAnswer = callee.signCallAnswer(callId, caller.userId, sampleSdp);
            assert.deepStrictEqual(await calleeSock.emitWithAck("call_answer", validAnswer), { ok: true });
            const receivedAnswer = await callerSock.waitForEvent("call_answer");
            assert.deepStrictEqual(receivedAnswer, validAnswer);

            // Valid call_ice relayed verbatim
            const validIce = caller.signCallIce(callId, callee.userId, sampleIce);
            assert.deepStrictEqual(await callerSock.emitWithAck("call_ice", validIce), { ok: true });
            const receivedIce = await calleeSock.waitForEvent("call_ice");
            assert.deepStrictEqual(receivedIce, validIce);

            // Valid call_control relayed verbatim
            const validControl = callee.signCallControl(callId, caller.userId, "end");
            assert.deepStrictEqual(await calleeSock.emitWithAck("call_control", validControl), { ok: true });
            const receivedControl = await callerSock.waitForEvent("call_control");
            assert.deepStrictEqual(receivedControl, validControl);

            callerSock.close();
            calleeSock.close();
        });

        await test("A phone that changes networks gets its call again, but not a finished one, and old apps get no repeats", async () => {
            const caller = createTestIdentity("ca11a11ce0000011");
            const callee = createTestIdentity("ca11b0b000000012");
            const sdp = "v=0\r\na=fingerprint:sha-256 11:22:33:44:55:66:77:88:99:00:AA:BB:CC:DD:EE:FF:11:22:33:44:55:66:77:88:99:00:AA:BB:CC:DD:EE:FF\r\n";
            const ice = JSON.stringify({ sdp: "candidate:1 1 udp 2130706431 192.0.2.1 55555 typ host", sdpMid: "0", sdpMLineIndex: 0 });
            const callId = "call_live_00002";
            const signIn = async (identity, extra = {}) => {
                const sock = makeClient();
                await sock.connect();
                const challenge = await sock.waitForEvent("auth_challenge");
                assert.deepStrictEqual(
                    await sock.emitWithAck("auth_response", { ...identity.signAuth(challenge.nonce), ...extra }),
                    { status: "authenticated" }
                );
                return sock;
            };
            const getsNothing = (sock, event) => assert.rejects(sock.waitForEvent(event, 250));

            const callerSock = await signIn(caller);
            const oldConnection = await signIn(callee);
            const offer = caller.signCallOffer(callId, callee.userId, "audio", sdp);
            const candidate = caller.signCallIce(callId, callee.userId, ice);
            assert.deepStrictEqual(await callerSock.emitWithAck("call_offer", offer), { ok: true });
            assert.deepStrictEqual(await callerSock.emitWithAck("call_ice", candidate), { ok: true });

            const oldApp = await signIn(callee);
            await getsNothing(oldApp, "call_offer");

            const newApp = await signIn(callee, { redeliverCalls: true });
            assert.deepStrictEqual(await newApp.waitForEvent("call_offer"), offer);
            assert.deepStrictEqual(await newApp.waitForEvent("call_ice"), candidate);

            const cancel = caller.signCallControl(callId, callee.userId, "cancel");
            assert.deepStrictEqual(await callerSock.emitWithAck("call_control", cancel), { ok: true });
            const afterCancel = await signIn(callee, { redeliverCalls: true });
            assert.deepStrictEqual(await afterCancel.waitForEvent("call_control"), cancel);
            await getsNothing(afterCancel, "call_offer");

            for (const sock of [callerSock, oldConnection, oldApp, newApp, afterCancel]) sock.close();
        });
    } finally {
        for (const c of clients) c.close();
        const exitCode = await new Promise((resolve) => {
            const killTimer = setTimeout(() => {
                proc.kill("SIGKILL");
                resolve(-1);
            }, 3000);
            proc.once("exit", (code) => {
                clearTimeout(killTimer);
                resolve(code);
            });
            proc.kill("SIGTERM");
        });
        assert.strictEqual(exitCode, 0, `Expected graceful SIGTERM exit 0, got ${exitCode}`);
        console.log("  PASS: Graceful SIGTERM shutdown exited with code 0");
        passed += 1;
    }

    // Separate restart persistence integration tests using an isolated temp file
    const persistTmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "vanish-keys-int-"));
    const persistFile = path.join(persistTmpDir, "state", "pinned_keys.json");
    const stopProc = async (p) => {
        if (!p || p.exitCode !== null) return;
        const code = await new Promise((resolve) => {
            const killTimer = setTimeout(() => {
                p.kill("SIGKILL");
                resolve(-1);
            }, 3000);
            p.once("exit", (exit) => {
                clearTimeout(killTimer);
                resolve(exit);
            });
            p.kill("SIGTERM");
        });
        assert.strictEqual(code, 0, `Expected graceful SIGTERM exit 0, got ${code}`);
    };

    try {
        await test("Pinned keys persist across server restarts and contain ONLY public keys", async () => {
            const secretMsgMarker = "SUPER_SECRET_MSG_NEVER_PERSIST_991";
            const secretInviteMarker = "SUPER_SECRET_INVITE_NEVER_PERSIST_992";
            const persistUser = createTestIdentity("1234abcd5678ef90");
            const offlineTarget = createTestIdentity("fedcba9876543210");
            const hijacker = createTestIdentity(persistUser.userId);

            // Process #1: authenticate, send offline message, create invite, shut down
            const port1 = await getFreePort();
            const proc1 = await startServer(port1, persistFile);
            const c1 = new MiniSocketIOClient(port1);
            try {
                await c1.connect();
                const ch1 = await c1.waitForEvent("auth_challenge");
                assert.deepStrictEqual(
                    await c1.emitWithAck("auth_response", persistUser.signAuth(ch1.nonce)),
                    { status: "authenticated" }
                );
                assert.deepStrictEqual(
                    await c1.emitWithAck("send_message", {
                        protocol: 2,
                        receiverId: offlineTarget.userId,
                        senderId: persistUser.userId,
                        messageId: "persist-msg-1",
                        envelope: secretMsgMarker
                    }),
                    { status: "queued" }
                );
                assert.strictEqual(
                    (await c1.emitWithAck("create_invite", {
                        lookupId: "PersistInv1",
                        sealedBlob: secretInviteMarker,
                        expiresAtMs: Date.now() + 5 * 60 * 1000
                    })).status,
                    "ok"
                );
            } finally {
                c1.close();
                await stopProc(proc1);
            }

            // Inspect persisted file: ONLY userId -> ed25519PublicKeyB64, mode 0600, no temp files
            assert.strictEqual(fs.existsSync(persistFile), true);
            assert.deepStrictEqual(fs.readdirSync(path.dirname(persistFile)), ["pinned_keys.json"]);
            assert.strictEqual(fs.statSync(persistFile).mode & 0o777, 0o600);
            const rawJson = fs.readFileSync(persistFile, "utf8");
            assert.strictEqual(rawJson.includes(secretMsgMarker), false);
            assert.strictEqual(rawJson.includes(secretInviteMarker), false);
            assert.strictEqual(rawJson.includes("PersistInv1"), false);
            assert.strictEqual(rawJson.includes(offlineTarget.userId), false);
            const parsed = JSON.parse(rawJson);
            assert.deepStrictEqual(parsed, {
                [persistUser.userId]: persistUser.bundle.ed25519PublicKeyB64
            });

            // Process #2 (brand-new server): hijacker rejected, original key accepted
            const port2 = await getFreePort();
            const proc2 = await startServer(port2, persistFile);
            const cBad = new MiniSocketIOClient(port2);
            const cGood = new MiniSocketIOClient(port2);
            try {
                await cBad.connect();
                const chBad = await cBad.waitForEvent("auth_challenge");
                assert.deepStrictEqual(
                    await cBad.emitWithAck("auth_response", hijacker.signAuth(chBad.nonce)),
                    { status: "error", error: "identity_key_mismatch" }
                );

                await cGood.connect();
                const chGood = await cGood.waitForEvent("auth_challenge");
                assert.deepStrictEqual(
                    await cGood.emitWithAck("auth_response", persistUser.signAuth(chGood.nonce)),
                    { status: "authenticated" }
                );
            } finally {
                cBad.close();
                cGood.close();
                await stopProc(proc2);
            }
        });

        await test("Server starts cleanly when PINNED_KEYS_FILE contains corrupt JSON", async () => {
            const corruptFile = path.join(persistTmpDir, "corrupt_live.json");
            fs.writeFileSync(corruptFile, "{corrupt-json", "utf8");
            const port = await getFreePort();
            const procCorrupt = await startServer(port, corruptFile);
            const client = new MiniSocketIOClient(port);
            try {
                await client.connect();
                const ch = await client.waitForEvent("auth_challenge");
                const fresh = createTestIdentity("abcdef0123456789");
                assert.deepStrictEqual(
                    await client.emitWithAck("auth_response", fresh.signAuth(ch.nonce)),
                    { status: "authenticated" }
                );
            } finally {
                client.close();
                await stopProc(procCorrupt);
            }
        });
    } finally {
        fs.rmSync(persistTmpDir, { recursive: true, force: true });
    }

    await runHardeningTests(test);

    // In-process FCM wake-up ping tests (uses injected setWakePingSender)
    const wakePings = [];
    setWakePingSender((payload) => {
        wakePings.push(payload);
        return Promise.resolve("mock-msg-id");
    });

    await new Promise((resolve) => inProcessServer.listen(0, "127.0.0.1", resolve));
    const fcmPort = inProcessServer.address().port;
    const fcmClients = [];
    const makeFcmClient = (opts) => {
        const c = new MiniSocketIOClient(fcmPort, opts);
        fcmClients.push(c);
        return c;
    };

    try {
        const sender = createTestIdentity("fcm_sender_0001");
        const recipient = createTestIdentity("fcm_recip_00002");
        const validToken = "fcm_token_valid_" + "A".repeat(40);

        await test("isValidFcmToken and sendWakePing validate tokens and auto-delete on permanent errors", async () => {
            assert.strictEqual(isValidFcmToken(validToken), true);
            assert.strictEqual(isValidFcmToken("short_token"), false);
            assert.strictEqual(isValidFcmToken("x".repeat(4097)), false);
            assert.strictEqual(isValidFcmToken("has whitespace " + "a".repeat(20)), false);
            assert.strictEqual(isValidFcmToken(12345), false);
            assert.strictEqual(isValidFcmToken(null), false);

            const errUser = "fcm_err_user_001";
            fcmTokens.set(errUser, validToken);
            setWakePingSender(() => Promise.reject({ code: "messaging/registration-token-not-registered" }));
            assert.strictEqual(sendWakePing(errUser), true);
            await new Promise((r) => setTimeout(r, 20));
            assert.strictEqual(fcmTokens.has(errUser), false);

            fcmTokens.set(errUser, validToken);
            setWakePingSender(() => Promise.reject({ code: "invalid-registration-token" }));
            assert.strictEqual(sendWakePing(errUser), true);
            await new Promise((r) => setTimeout(r, 20));
            assert.strictEqual(fcmTokens.has(errUser), false);

            // Restore collector
            wakePings.length = 0;
            setWakePingSender((payload) => {
                wakePings.push(payload);
                return Promise.resolve("mock-msg-id");
            });
        });

        await test("register_fcm_token requires auth, rejects invalid tokens, and stores valid token", async () => {
            const unauth = makeFcmClient();
            await unauth.connect();
            await unauth.waitForEvent("auth_challenge");
            assert.deepStrictEqual(
                await unauth.emitWithAck("register_fcm_token", { token: validToken }),
                { ok: false, error: "unauthenticated" }
            );
            assert.deepStrictEqual(
                await unauth.emitWithAck("clear_fcm_token", {}),
                { ok: false, error: "unauthenticated" }
            );
            unauth.close();

            const recSock = makeFcmClient();
            await recSock.connect();
            const ch = await recSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(
                await recSock.emitWithAck("auth_response", recipient.signAuth(ch.nonce)),
                { status: "authenticated" }
            );

            assert.deepStrictEqual(
                await recSock.emitWithAck("register_fcm_token", { token: "too_short" }),
                { ok: false, error: "invalid_token" }
            );
            assert.deepStrictEqual(
                await recSock.emitWithAck("register_fcm_token", { token: "bad token " + "x".repeat(30) }),
                { ok: false, error: "invalid_token" }
            );
            assert.deepStrictEqual(
                await recSock.emitWithAck("register_fcm_token", {}),
                { ok: false, error: "invalid_token" }
            );
            assert.strictEqual(fcmTokens.has(recipient.userId), false);

            assert.deepStrictEqual(
                await recSock.emitWithAck("register_fcm_token", { token: validToken }),
                { ok: true }
            );
            assert.strictEqual(fcmTokens.get(recipient.userId), validToken);
            recSock.close();
            await recSock.waitForDisconnect();
            await new Promise((r) => setTimeout(r, 30));
        });

        await test("Offline send_message triggers strictly zero-metadata wake ping", async () => {
            wakePings.length = 0;
            const sendSock = makeFcmClient();
            await sendSock.connect();
            const ch = await sendSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(
                await sendSock.emitWithAck("auth_response", sender.signAuth(ch.nonce)),
                { status: "authenticated" }
            );

            const res = await sendSock.emitWithAck("send_message", {
                protocol: 2,
                receiverId: recipient.userId,
                senderId: sender.userId,
                messageId: "fcm-msg-offline-1",
                envelope: "SECRET_CIPHERTEXT_ENVELOPE"
            });
            assert.deepStrictEqual(res, { status: "queued" });
            assert.strictEqual(wakePings.length, 1);
            assert.deepStrictEqual(wakePings[0], {
                token: validToken,
                data: { type: "wake" },
                android: { priority: "high" }
            });
            assert.deepStrictEqual(Object.keys(wakePings[0].data), ["type"]);
            sendSock.close();
        });

        await test("Online send_message with ok ACK sends zero wake pings", async () => {
            wakePings.length = 0;
            const recSock = makeFcmClient({ messageAckMode: "ok" });
            const sendSock = makeFcmClient();
            await recSock.connect();
            const rCh = await recSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(
                await recSock.emitWithAck("auth_response", recipient.signAuth(rCh.nonce)),
                { status: "authenticated" }
            );
            // Consume flushed offline message
            await recSock.waitForEvent("new_message");

            await sendSock.connect();
            const sCh = await sendSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(
                await sendSock.emitWithAck("auth_response", sender.signAuth(sCh.nonce)),
                { status: "authenticated" }
            );

            wakePings.length = 0;
            const res = await sendSock.emitWithAck("send_message", {
                protocol: 2,
                receiverId: recipient.userId,
                senderId: sender.userId,
                messageId: "fcm-msg-online-1",
                envelope: "LIVE_CIPHERTEXT_ENVELOPE"
            });
            assert.deepStrictEqual(res, { status: "delivered" });
            assert.strictEqual(wakePings.length, 0);

            sendSock.close();
            recSock.close();
            await recSock.waitForDisconnect();
            await new Promise((r) => setTimeout(r, 30));
        });

        await test("Offline call_offer triggers wake ping while still returning user_offline", async () => {
            wakePings.length = 0;
            const sendSock = makeFcmClient();
            await sendSock.connect();
            const sCh = await sendSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(
                await sendSock.emitWithAck("auth_response", sender.signAuth(sCh.nonce)),
                { status: "authenticated" }
            );

            const sampleSdp = "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99\r\n";
            const offer = sender.signCallOffer("call_fcm_001", recipient.userId, "audio", sampleSdp);
            assert.deepStrictEqual(
                await sendSock.emitWithAck("call_offer", offer),
                { ok: false, error: "user_offline" }
            );
            assert.strictEqual(wakePings.length, 1);
            assert.deepStrictEqual(wakePings[0], {
                token: validToken,
                data: { type: "wake" },
                android: { priority: "high" }
            });
            sendSock.close();
        });

        await test("Repeated call offers cannot spam an offline phone with wake pings", async () => {
            const target = "fcm_call_spam_01";
            fcmTokens.set(target, validToken);
            wakePings.length = 0;
            assert.strictEqual(sendWakePing(target), true);
            assert.strictEqual(sendWakePing(target, { force: true }), true, "a call must not wait for the message cooldown");
            for (let i = 0; i < 20; i += 1) assert.strictEqual(sendWakePing(target, { force: true }), false);
            assert.strictEqual(wakePings.length, 2);
            await new Promise((resolve) => setTimeout(resolve, CALL_WAKE_COOLDOWN_MS + 50));
            assert.strictEqual(sendWakePing(target, { force: true }), true);
            fcmTokens.delete(target);
        });

        await test("clear_fcm_token stops all wake pings immediately (Ghost Mode ON)", async () => {
            const recSock = makeFcmClient();
            await recSock.connect();
            const rCh = await recSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(
                await recSock.emitWithAck("auth_response", recipient.signAuth(rCh.nonce)),
                { status: "authenticated" }
            );
            assert.deepStrictEqual(await recSock.emitWithAck("clear_fcm_token", {}), { ok: true });
            assert.strictEqual(fcmTokens.has(recipient.userId), false);
            recSock.close();
            await recSock.waitForDisconnect();
            await new Promise((r) => setTimeout(r, 30));

            wakePings.length = 0;
            const sendSock = makeFcmClient();
            await sendSock.connect();
            const sCh = await sendSock.waitForEvent("auth_challenge");
            assert.deepStrictEqual(
                await sendSock.emitWithAck("auth_response", sender.signAuth(sCh.nonce)),
                { status: "authenticated" }
            );

            assert.deepStrictEqual(
                await sendSock.emitWithAck("send_message", {
                    protocol: 2,
                    receiverId: recipient.userId,
                    senderId: sender.userId,
                    messageId: "fcm-msg-ghost-1",
                    envelope: "GHOST_MODE_ENVELOPE"
                }),
                { status: "queued" }
            );
            const sampleSdp = "v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99\r\n";
            const offer = sender.signCallOffer("call_fcm_ghost_1", recipient.userId, "video", sampleSdp);
            assert.deepStrictEqual(
                await sendSock.emitWithAck("call_offer", offer),
                { ok: false, error: "user_offline" }
            );
            assert.strictEqual(wakePings.length, 0);
            sendSock.close();
        });
    } finally {
        for (const c of fcmClients) c.close();
        setWakePingSender(null);
        await new Promise((resolve) => inProcessIo.close(() => inProcessServer.close(resolve)));
    }

    console.log(`\nAll ${passed} tests passed.`);
}

runTests().catch((err) => {
    console.error("TEST FAILED:", err);
    process.exit(1);
});

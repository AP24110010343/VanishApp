package com.example.vanish.call

import com.example.vanish.engine.RatchetPrimitives
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallEngineTest {

    private val validFingerprint =
        "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:" +
            "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"

    private val sampleVideoSdpCrlf = listOf(
        "v=0",
        "o=- 123456 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "m=audio 9 UDP/TLS/RTP/SAVPF 111",
        "c=IN IP4 0.0.0.0",
        "a=fingerprint:sha-256 $validFingerprint",
        "a=rtpmap:111 opus/48000/2",
        "a=fmtp:111 minptime=10;useinbandfec=1",
        "m=video 9 UDP/TLS/RTP/SAVPF 96 98",
        "c=IN IP4 0.0.0.0",
        "b=AS:1000",
        "a=fingerprint:sha-256 $validFingerprint",
        "a=rtpmap:96 H264/90000",
        "a=fmtp:96 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f",
        "a=rtpmap:98 VP9/90000",
        ""
    ).joinToString("\r\n")

    private val sampleAudioOnlySdp = listOf(
        "v=0",
        "o=- 123456 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "m=audio 9 UDP/TLS/RTP/SAVPF 111",
        "c=IN IP4 0.0.0.0",
        "a=fingerprint:sha-256 $validFingerprint",
        "a=rtpmap:111 opus/48000/2"
    ).joinToString("\n")

    @Test
    fun sha256HexAndCanonicalStringsMatchExactFormat() {
        val emptyHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        assertEquals(emptyHash, CallSignalingCrypto.sha256Hex(""))

        val sdp = "v=0\r\na=fingerprint:sha-256 $validFingerprint\r\n"
        val sdpHash = CallSignalingCrypto.sha256Hex(sdp)
        val ts = 1700000000000L

        assertEquals(
            "vanish-call-v1|offer|call_1234|alice|bob|video|$ts|$sdpHash",
            CallSignalingCrypto.offerCanonical("call_1234", "alice", "bob", "video", ts, sdp)
        )
        assertEquals(
            "vanish-call-v1|answer|call_1234|bob|alice|$ts|$sdpHash",
            CallSignalingCrypto.answerCanonical("call_1234", "bob", "alice", ts, sdp)
        )
        assertEquals(
            "vanish-call-v1|ice|call_1234|alice|bob|$ts|${CallSignalingCrypto.sha256Hex("cand1")}",
            CallSignalingCrypto.iceCanonical("call_1234", "alice", "bob", ts, "cand1")
        )
        assertEquals(
            "vanish-call-v1|end|call_1234|alice|bob|hangup|$ts",
            CallSignalingCrypto.controlCanonical("call_1234", "alice", "bob", "hangup", ts)
        )
    }

    @Test
    fun generateCallIdProducesValidUniqueUrlSafeIds() {
        val a = CallSignalingCrypto.generateCallId()
        val b = CallSignalingCrypto.generateCallId()
        assertEquals(22, a.length)
        assertTrue(CallSignalingCrypto.isValidCallId(a))
        assertTrue(CallSignalingCrypto.isValidCallId(b))
        assertNotEquals(a, b)
    }

    @Test
    fun dtlsFingerprintValidationDetectsValidAndRejectsMalformed() {
        assertTrue(CallSignalingCrypto.hasValidDtlsFingerprint(sampleAudioOnlySdp))
        assertEquals(validFingerprint, CallSignalingCrypto.extractDtlsFingerprint(sampleAudioOnlySdp))

        assertTrue(CallSignalingCrypto.hasValidDtlsFingerprint(sampleVideoSdpCrlf))

        // Missing fingerprint
        assertFalse(CallSignalingCrypto.hasValidDtlsFingerprint("v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"))
        assertNull(CallSignalingCrypto.extractDtlsFingerprint("v=0\r\n"))

        // Too short / malformed
        assertFalse(CallSignalingCrypto.hasValidDtlsFingerprint("a=fingerprint:sha-256 AA:BB:CC\r\n"))
        assertFalse(CallSignalingCrypto.hasValidDtlsFingerprint("a=fingerprint:sha-1 $validFingerprint\r\n"))
        assertFalse(CallSignalingCrypto.hasValidDtlsFingerprint("a=fingerprint:sha-256 ZZ:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99\r\n"))
    }

    @Test
    fun callValidationEnforcesIdsSkewSizesAndSelfCall() {
        val now = 1_700_000_000_000L
        val callId = "AbCdEfGh_123456"

        assertFalse(CallSignalingCrypto.isValidCallId("short"))
        assertFalse(CallSignalingCrypto.isValidCallId("bad call id!"))
        assertFalse(CallSignalingCrypto.isValidCallId("a".repeat(49)))
        assertTrue(CallSignalingCrypto.isValidCallId("a".repeat(48)))

        assertTrue(CallSignalingCrypto.isTimestampFresh(now, now))
        assertTrue(CallSignalingCrypto.isTimestampFresh(now - CallSignalingCrypto.CALL_SIGNAL_MAX_SKEW_MS, now))
        assertFalse(CallSignalingCrypto.isTimestampFresh(now - CallSignalingCrypto.CALL_SIGNAL_MAX_SKEW_MS - 1, now))
        assertFalse(CallSignalingCrypto.isTimestampFresh(now + CallSignalingCrypto.CALL_SIGNAL_MAX_SKEW_MS + 1, now))
        assertFalse(CallSignalingCrypto.isTimestampFresh(0L, now))

        // Valid offer
        assertTrue(
            CallSignalingCrypto.isValidOfferInputs(callId, "alice", "bob", "video", now, sampleVideoSdpCrlf, now)
        )
        // Self-call rejected
        assertFalse(
            CallSignalingCrypto.isValidOfferInputs(callId, "alice", "alice", "video", now, sampleVideoSdpCrlf, now)
        )
        // Invalid mediaType rejected
        assertFalse(
            CallSignalingCrypto.isValidOfferInputs(callId, "alice", "bob", "screen", now, sampleVideoSdpCrlf, now)
        )
        // Oversized SDP rejected
        val hugeSdp = sampleAudioOnlySdp + "\n" + "a".repeat(CallSignalingCrypto.MAX_SDP_BYTES)
        assertFalse(
            CallSignalingCrypto.isValidOfferInputs(callId, "alice", "bob", "audio", now, hugeSdp, now)
        )
        assertFalse(
            CallSignalingCrypto.isValidAnswerInputs(callId, "bob", "alice", now, hugeSdp, now)
        )
        // Oversized ICE rejected
        assertTrue(
            CallSignalingCrypto.isValidIceInputs(callId, "alice", "bob", now, "candidate:1 1 udp 2122260223 192.0.2.1 54400 typ host", now)
        )
        assertFalse(
            CallSignalingCrypto.isValidIceInputs(callId, "alice", "bob", now, "c".repeat(CallSignalingCrypto.MAX_ICE_BYTES + 1), now)
        )
        // Control actions
        assertTrue(CallSignalingCrypto.isValidControlInputs(callId, "alice", "bob", "end", now, now))
        assertFalse(CallSignalingCrypto.isValidControlInputs(callId, "alice", "bob", "mute", now, now))
    }

    @Test
    fun tuneOpusUpdatesExistingAndInsertsMissingWhilePreservingCrlf() {
        val tunedCrlf = CallQualityProfile.tuneOpusInSdp(sampleVideoSdpCrlf, CallQualityProfile.ULTRA_WIFI)
        assertTrue("CRLF line endings must be preserved", tunedCrlf.contains("\r\n"))
        assertFalse(
            "Should not introduce bare LF",
            tunedCrlf.replace("\r\n", "").contains("\n")
        )
        assertTrue(tunedCrlf.contains("a=fmtp:111 "))
        assertTrue(tunedCrlf.contains("maxaveragebitrate=160000"))
        assertTrue(tunedCrlf.contains("stereo=1"))
        assertTrue(tunedCrlf.contains("sprop-stereo=1"))
        assertTrue(tunedCrlf.contains("useinbandfec=1"))
        assertTrue(tunedCrlf.contains("usedtx=0"))
        assertTrue(tunedCrlf.endsWith("\r\n"))

        val tunedInserted = CallQualityProfile.tuneOpusInSdp(sampleAudioOnlySdp, CallQualityProfile.BALANCED)
        assertFalse("Original LF SDP should stay LF", tunedInserted.contains("\r\n"))
        assertTrue(tunedInserted.contains("a=fmtp:111 "))
        assertTrue(tunedInserted.contains("maxaveragebitrate=96000"))
        assertTrue(tunedInserted.contains("stereo=0"))
        assertTrue(tunedInserted.contains("sprop-stereo=0"))
    }

    @Test
    fun tuneVideoBitrateSetsBandwidthAndCodecHintsWithoutClobberingParams() {
        val tuned = CallQualityProfile.tuneVideoBitrateInSdp(sampleVideoSdpCrlf, CallQualityProfile.EXTREME_4K)
        assertTrue(tuned.contains("b=AS:35000\r\n"))
        assertTrue(tuned.contains("b=TIAS:35000000\r\n"))
        assertFalse("Old b=AS:1000 should be replaced", tuned.contains("b=AS:1000\r\n"))

        // Existing H264 parameters must remain intact
        assertTrue(tuned.contains("profile-level-id=42e01f"))
        assertTrue(tuned.contains("packetization-mode=1"))
        assertTrue(tuned.contains("level-asymmetry-allowed=1"))
        assertTrue(tuned.contains("x-google-min-bitrate=4000"))
        assertTrue(tuned.contains("x-google-start-bitrate=10000"))
        assertTrue(tuned.contains("x-google-max-bitrate=35000"))

        // Missing VP9 fmtp should be inserted
        assertTrue(tuned.contains("a=fmtp:98 x-google-min-bitrate=4000;x-google-start-bitrate=10000;x-google-max-bitrate=35000"))

        // Audio-only SDP must be a clean no-op
        assertEquals(
            sampleAudioOnlySdp,
            CallQualityProfile.tuneVideoBitrateInSdp(sampleAudioOnlySdp, CallQualityProfile.ULTRA_WIFI)
        )

        // Combined tuneSdp for audio-only should only tune Opus
        val combinedAudio = CallQualityProfile.tuneSdp(sampleAudioOnlySdp, CallQualityProfile.ULTRA_WIFI, isVideo = false)
        assertTrue(combinedAudio.contains("maxaveragebitrate=160000"))
        assertFalse(combinedAudio.contains("b=AS:"))
    }

    @Test
    fun ed25519SignVerifyRoundtripRejectsTamperedSdpAndWrongKey() {
        val alice = RatchetPrimitives.generateEd25519KeyPair()
        val eve = RatchetPrimitives.generateEd25519KeyPair()
        val callId = CallSignalingCrypto.generateCallId()
        val ts = System.currentTimeMillis()

        val canonical = CallSignalingCrypto.offerCanonical(
            callId, "alice", "bob", "video", ts, sampleVideoSdpCrlf
        )
        val sig = RatchetPrimitives.signEd25519(
            alice.privateKey,
            canonical.toByteArray(Charsets.UTF_8)
        )
        val sigB64 = RatchetPrimitives.b64Encode(sig)
        assertNotNull(sigB64)

        // Valid signature verifies
        assertTrue(
            RatchetPrimitives.verifyEd25519(
                alice.publicKey,
                canonical.toByteArray(Charsets.UTF_8),
                RatchetPrimitives.b64Decode(sigB64)
            )
        )

        // Tampered SDP fails
        val tamperedSdp = sampleVideoSdpCrlf.replace(validFingerprint, validFingerprint.replace("AA:", "FF:"))
        val tamperedCanonical = CallSignalingCrypto.offerCanonical(
            callId, "alice", "bob", "video", ts, tamperedSdp
        )
        assertFalse(
            RatchetPrimitives.verifyEd25519(
                alice.publicKey,
                tamperedCanonical.toByteArray(Charsets.UTF_8),
                sig
            )
        )

        // Wrong key fails
        assertFalse(
            RatchetPrimitives.verifyEd25519(
                eve.publicKey,
                canonical.toByteArray(Charsets.UTF_8),
                sig
            )
        )

        alice.wipePrivate()
        eve.wipePrivate()
    }

    private class InMemoryReplayStore : ReplayBackingStore {
        val map = LinkedHashMap<String, Long>()
        override fun getAll(): Map<String, Long> = LinkedHashMap(map)
        override fun put(key: String, timestampMs: Long) { map[key] = timestampMs }
        override fun remove(key: String) { map.remove(key) }
        override fun clear() { map.clear() }
    }

    @Test
    fun replayGuardAcceptsFreshAndRejectsDuplicateImmediately() {
        val store = InMemoryReplayStore()
        val guard = CallReplayGuard(backingStore = store)
        val now = System.currentTimeMillis()
        val callId = "call_fresh_123456"

        assertTrue(guard.checkAndRecord(callId, now))
        assertFalse(guard.checkAndRecord(callId, now))
        assertFalse(guard.checkAndRecord(callId, now + 5_000L))
    }

    @Test
    fun replayGuardAllowsReuseOnlyAfterTtlExpires() {
        val store = InMemoryReplayStore()
        val ttlMs = 6 * 60_000L
        val guard = CallReplayGuard(backingStore = store, ttlMs = ttlMs)
        val now = System.currentTimeMillis()
        val callId = "call_ttl_test_1234"

        assertTrue(guard.checkAndRecord(callId, now))
        assertFalse(guard.checkAndRecord(callId, now + ttlMs))
        assertTrue(guard.checkAndRecord(callId, now + ttlMs + 1L))
    }

    @Test
    fun replayGuardPersistsOnlySha256HashAcrossRestart() {
        val store = InMemoryReplayStore()
        val now = System.currentTimeMillis()
        val rawCallId = "secret_call_id_987654"
        val expectedHash = CallSignalingCrypto.sha256Hex(rawCallId)

        val firstSession = CallReplayGuard(backingStore = store)
        assertTrue(firstSession.checkAndRecord(rawCallId, now))

        // Verify ONLY SHA-256 hex key is stored, never the raw callId
        assertFalse("Raw callId must never be persisted on disk", store.map.containsKey(rawCallId))
        assertTrue("SHA-256 hash of callId must be persisted", store.map.containsKey(expectedHash))

        // Simulate app restart with a fresh CallReplayGuard instance sharing the backing store
        val restartedSession = CallReplayGuard(backingStore = store)
        assertFalse("Replayed callId must remain blocked after restart", restartedSession.checkAndRecord(rawCallId, now + 30_000L))
    }

    @Test
    fun replayGuardEnforcesMax200BoundAndClear() {
        val store = InMemoryReplayStore()
        val guard = CallReplayGuard(backingStore = store, maxEntries = 200)
        val now = System.currentTimeMillis()

        for (i in 0 until 205) {
            assertTrue(guard.checkAndRecord("call_id_seq_$i", now + i))
        }

        assertEquals(200, store.map.size)
        // Oldest 5 entries (0..4) should have been evicted so entry 0 is accepted again
        assertTrue(guard.checkAndRecord("call_id_seq_0", now + 300))
        // Recent entry 204 must still be blocked
        assertFalse(guard.checkAndRecord("call_id_seq_204", now + 301))

        // Panic wipe clear removes everything
        guard.clear()
        assertEquals(0, store.map.size)
        assertTrue(guard.checkAndRecord("call_id_seq_204", now + 302))
    }
}

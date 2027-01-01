package com.example.vanish.engine

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

class VanishEngineSecurityTest {

    // ------------------------------------------------------------------
    // 1. X25519 + Ed25519 + IdentityBundle + Safety Number
    // ------------------------------------------------------------------
    @Test
    fun x25519_agreement_and_low_order_point_rejected() {
        val alice = RatchetPrimitives.generateX25519KeyPair()
        val bob = RatchetPrimitives.generateX25519KeyPair()

        val s1 = RatchetPrimitives.computeX25519SharedSecret(alice.privateKey, bob.publicKey)
        val s2 = RatchetPrimitives.computeX25519SharedSecret(bob.privateKey, alice.publicKey)
        assertArrayEquals(s1, s2)

        // All-zero public key is a low-order Curve25519 point -> must be rejected
        try {
            RatchetPrimitives.computeX25519SharedSecret(alice.privateKey, ByteArray(32))
            fail("Expected SecurityVerificationException for low-order X25519 key")
        } catch (_: SecurityVerificationException) {
            // Expected
        }
    }

    @Test
    fun identity_bundle_signature_verification_and_tamper_detection() {
        val x = RatchetPrimitives.generateX25519KeyPair()
        val ed = RatchetPrimitives.generateEd25519KeyPair()
        val r0 = RatchetPrimitives.generateX25519KeyPair()

        val bundle = RatchetPrimitives.createSignedIdentityBundle("alice01", x.publicKey, ed, r0.publicKey)
        assertTrue(RatchetPrimitives.verifyIdentityBundle(bundle))

        // Tamper with X25519 key -> must fail signature verification
        val fakeX = RatchetPrimitives.generateX25519KeyPair()
        val tampered = bundle.copy(x25519PublicKeyB64 = fakeX.publicKeyB64())
        assertFalse(RatchetPrimitives.verifyIdentityBundle(tampered))

        // Tamper with userId -> must fail
        assertFalse(RatchetPrimitives.verifyIdentityBundle(bundle.copy(userId = "mallory")))
    }

    @Test
    fun safety_number_is_symmetric_and_60_digits() {
        val aX = RatchetPrimitives.generateX25519KeyPair()
        val aEd = RatchetPrimitives.generateEd25519KeyPair()
        val bX = RatchetPrimitives.generateX25519KeyPair()
        val bEd = RatchetPrimitives.generateEd25519KeyPair()

        val fpA = RatchetPrimitives.computeSafetyNumber("alice", aX.publicKey, aEd.publicKey, "bob", bX.publicKey, bEd.publicKey)
        val fpB = RatchetPrimitives.computeSafetyNumber("bob", bX.publicKey, bEd.publicKey, "alice", aX.publicKey, aEd.publicKey)

        assertEquals(fpA, fpB)
        assertEquals(12, fpA.split(" ").size)
        assertEquals(60, fpA.replace(" ", "").length)

        // Changing 1 key produces a completely different safety number
        val cX = RatchetPrimitives.generateX25519KeyPair()
        val fpMitm = RatchetPrimitives.computeSafetyNumber("alice", aX.publicKey, aEd.publicKey, "bob", cX.publicKey, bEd.publicKey)
        assertNotEquals(fpA, fpMitm)
    }

    // ------------------------------------------------------------------
    // 2. Signal Double Ratchet (FS, PCS, Out-of-Order, Replay, AAD, DoS, Padding)
    // ------------------------------------------------------------------
    private fun createPairedRatchets(): Pair<DoubleRatchet, DoubleRatchet> {
        val aX = RatchetPrimitives.generateX25519KeyPair()
        val aEd = RatchetPrimitives.generateEd25519KeyPair()
        val aR0 = RatchetPrimitives.generateX25519KeyPair()
        val bX = RatchetPrimitives.generateX25519KeyPair()
        val bEd = RatchetPrimitives.generateEd25519KeyPair()
        val bR0 = RatchetPrimitives.generateX25519KeyPair()

        val dhA = RatchetPrimitives.computeX25519SharedSecret(aX.privateKey, bX.publicKey)
        val dhB = RatchetPrimitives.computeX25519SharedSecret(bX.privateKey, aX.publicKey)
        assertArrayEquals(dhA, dhB)

        val root = RatchetPrimitives.hkdfSha256(dhA, ByteArray(32), RatchetPrimitives.INFO_ROOT_X3DH, 32)
        val alice = DoubleRatchet.initSymmetric("alice", "bob", aEd.publicKey, bEd.publicKey, root, aR0, bR0.publicKey)
        val bob = DoubleRatchet.initSymmetric("bob", "alice", bEd.publicKey, aEd.publicKey, root, bR0, aR0.publicKey)
        return alice to bob
    }

    @Test
    fun double_ratchet_bidirectional_and_dh_rotates_on_every_turn() {
        val (alice, bob) = createPairedRatchets()

        val e1 = alice.encrypt("Hello Bob!", "msg1", false)
        assertEquals("Hello Bob!", bob.decrypt(e1))

        val e2 = bob.encrypt("Hey Alice!", "msg2", true)
        assertEquals("Hey Alice!", alice.decrypt(e2))

        val e3 = alice.encrypt("Did our DH keys rotate?", "msg3", false)
        assertEquals("Did our DH keys rotate?", bob.decrypt(e3))

        val e4 = bob.encrypt("Yes, self-healing works!", "msg4", false)
        assertEquals("Yes, self-healing works!", alice.decrypt(e4))

        // Verify DH ratchet actually rotated across turns (post-compromise security)
        assertNotEquals(e1.dhPubB64, e3.dhPubB64)
        assertNotEquals(e2.dhPubB64, e4.dhPubB64)
    }

    @Test
    fun double_ratchet_handles_simultaneous_first_messages() {
        val (alice, bob) = createPairedRatchets()

        // Both speak BEFORE receiving the other's first message
        val a0 = alice.encrypt("First from Alice", "a0", false)
        val b0 = bob.encrypt("First from Bob", "b0", false)

        assertEquals("First from Alice", bob.decrypt(a0))
        assertEquals("First from Bob", alice.decrypt(b0))

        // Subsequent replies rotate DH cleanly
        val a1 = alice.encrypt("Second from Alice", "a1", false)
        val b1 = bob.encrypt("Second from Bob", "b1", false)
        assertEquals("Second from Alice", bob.decrypt(a1))
        assertEquals("Second from Bob", alice.decrypt(b1))
    }

    @Test
    fun double_ratchet_out_of_order_and_replay_rejection() {
        val (alice, bob) = createPairedRatchets()

        val m0 = alice.encrypt("zero", "m0", false)
        val m1 = alice.encrypt("one", "m1", false)
        val m2 = alice.encrypt("two", "m2", false)

        // Deliver out of order: m2, then m0, then m1
        assertEquals("two", bob.decrypt(m2))
        assertEquals("zero", bob.decrypt(m0))
        assertEquals("one", bob.decrypt(m1))

        // Replaying m0 must fail even with a changed messageId
        try {
            bob.decrypt(m0.copy(messageId = "replayed_fake_id"))
            fail("Expected ReplayDetectedException")
        } catch (_: ReplayDetectedException) {
            // Expected
        }
    }

    @Test
    fun double_ratchet_aad_tamper_ciphertext_flip_and_atomic_rollback() {
        val (alice, bob) = createPairedRatchets()
        val m0 = alice.encrypt("Top secret payload", "m0", false)

        // Flip blur flag (header metadata) -> AAD mismatch
        try {
            bob.decrypt(m0.copy(isBlurred = true))
            fail("Expected SecurityVerificationException on isBlurred tamper")
        } catch (_: SecurityVerificationException) { }

        // Flip timestamp -> AAD mismatch
        try {
            bob.decrypt(m0.copy(timestampMs = m0.timestampMs + 1))
            fail("Expected SecurityVerificationException on timestamp tamper")
        } catch (_: SecurityVerificationException) { }

        // Flip 1 byte in ciphertext -> Poly1305 tag failure
        val rawCt = Base64.getDecoder().decode(m0.ciphertextB64)
        rawCt[rawCt.size - 1] = (rawCt[rawCt.size - 1].toInt() xor 0xFF).toByte()
        try {
            bob.decrypt(m0.copy(ciphertextB64 = Base64.getEncoder().encodeToString(rawCt)))
            fail("Expected SecurityVerificationException on ciphertext flip")
        } catch (_: SecurityVerificationException) { }

        // Atomic rollback: legitimate m0 MUST STILL decrypt cleanly!
        assertEquals("Top secret payload", bob.decrypt(m0))
    }

    @Test
    fun double_ratchet_key_change_detection_and_dos_skip_limit() {
        val (alice, bob) = createPairedRatchets()
        val m0 = alice.encrypt("hello", "m0", false)

        // Attacker swaps senderEd25519PubB64
        val attackerEd = RatchetPrimitives.generateEd25519KeyPair()
        try {
            bob.decrypt(m0.copy(senderEd25519PubB64 = attackerEd.publicKeyB64()))
            fail("Expected IdentityKeyChangedException")
        } catch (_: IdentityKeyChangedException) { }

        // Attacker sends absurd message number gap -> DoS limit blocks CPU/RAM exhaustion
        try {
            bob.decrypt(m0.copy(messageNumber = 99999))
            fail("Expected RatchetLimitException")
        } catch (_: RatchetLimitException) { }
    }

    @Test
    fun double_ratchet_padding_hides_message_length() {
        val (alice, bob) = createPairedRatchets()
        val shortMsg = alice.encrypt("hi", "s1", false)
        val longMsg = alice.encrypt("A".repeat(200), "s2", false)

        val shortLen = Base64.getDecoder().decode(shortMsg.ciphertextB64).size
        val longLen = Base64.getDecoder().decode(longMsg.ciphertextB64).size
        assertEquals(shortLen, longLen) // Both fall in the same 256-byte bucket!
        assertEquals("hi", bob.decrypt(shortMsg))
        assertEquals("A".repeat(200), bob.decrypt(longMsg))
    }

    @Test
    fun double_ratchet_serialization_round_trip() {
        val (alice, bob) = createPairedRatchets()
        val m0 = alice.encrypt("before restart", "r0", false)
        assertEquals("before restart", bob.decrypt(m0))

        // Simulate app kill + restore from EncryptedSharedPreferences JSON
        val aliceRestored = DoubleRatchet(RatchetSessionState.fromJson(alice.exportStateJson()))
        val bobRestored = DoubleRatchet(RatchetSessionState.fromJson(bob.exportStateJson()))

        val m1 = bobRestored.encrypt("after restart", "r1", false)
        assertEquals("after restart", aliceRestored.decrypt(m1))
    }

    // ------------------------------------------------------------------
    // 3. Light Touch Protocol (5-level & 2-level, noise, slip, MITM)
    // ------------------------------------------------------------------
    @Test
    fun light_touch_5_level_and_2_level_with_simulated_camera_noise() {
        val aX = RatchetPrimitives.generateX25519KeyPair()
        val aEd = RatchetPrimitives.generateEd25519KeyPair()
        val bX = RatchetPrimitives.generateX25519KeyPair()
        val bEd = RatchetPrimitives.generateEd25519KeyPair()

        val commitA = LightTouchProtocol.computeKeyCommit(aX.publicKey, aEd.publicKey, bX.publicKey, bEd.publicKey)
        val commitB = LightTouchProtocol.computeKeyCommit(bX.publicKey, bEd.publicKey, aX.publicKey, aEd.publicKey)
        assertArrayEquals(commitA, commitB)

        val secretA = RatchetPrimitives.randomBytes(LightTouchProtocol.SECRET_BYTES)
        val secretB = RatchetPrimitives.randomBytes(LightTouchProtocol.SECRET_BYTES)
        val rng = Random(42)

        for (mode in LightTouchProtocol.Mode.values()) {
            val symbols = LightTouchProtocol.encodeFrame(secretA, commitA, mode)
            val decoder = LightTouchProtocol.FrameDecoder(mode)
            var result: LightTouchProtocol.DecodedFrame? = null

            // Simulate imperfect selfie camera: dark floor 0.08, bright ceiling 0.72, ±0.03 jitter
            val blackFloor = 0.08f
            val ceiling = 0.72f
            for (sym in symbols) {
                val baseLum = blackFloor + (sym.toFloat() / mode.maxLevel) * (ceiling - blackFloor)
                val noisyLum = baseLum + (rng.nextFloat() - 0.5f) * 0.04f
                val event = decoder.onLuminanceSample(noisyLum)
                if (event is LightTouchProtocol.DecodeEvent.Success) {
                    result = event.frame
                }
            }
            assertNotNull("Light Touch failed to decode in mode $mode", result)
            assertArrayEquals(secretA, result!!.secret)
            assertTrue(LightTouchProtocol.verifyKeyCommit(commitB, result.keyCommitTrunc))
        }

        // Verify derived final root keys match symmetrically & depend on BOTH optical secrets
        val dh = RatchetPrimitives.computeX25519SharedSecret(aX.privateKey, bX.publicKey)
        val rkA = LightTouchProtocol.deriveLightTouchRootKey(dh, secretA, secretB, aEd.publicKey, bEd.publicKey)
        val rkB = LightTouchProtocol.deriveLightTouchRootKey(dh, secretB, secretA, bEd.publicKey, aEd.publicKey)
        assertArrayEquals(rkA, rkB)

        val differentSecret = RatchetPrimitives.randomBytes(LightTouchProtocol.SECRET_BYTES)
        val rkDifferent = LightTouchProtocol.deriveLightTouchRootKey(dh, secretA, differentSecret, aEd.publicKey, bEd.publicKey)
        assertFalse(rkA.contentEquals(rkDifferent))
    }

    @Test
    fun light_touch_detects_slip_and_mitm_commitment() {
        val secret = RatchetPrimitives.randomBytes(LightTouchProtocol.SECRET_BYTES)
        val commit = RatchetPrimitives.randomBytes(LightTouchProtocol.KEY_COMMIT_BYTES)
        val symbols = LightTouchProtocol.encodeFrame(secret, commit, LightTouchProtocol.Mode.FIVE_LEVEL_GRAY)

        val decoder = LightTouchProtocol.FrameDecoder(LightTouchProtocol.Mode.FIVE_LEVEL_GRAY)
        var restarted = false
        for ((idx, sym) in symbols.withIndex()) {
            // Simulate phone slip (sudden dark readings) halfway through frame
            val lum = if (idx in 25..28) 0.01f else (sym.toFloat() / 4f)
            if (decoder.onLuminanceSample(lum) is LightTouchProtocol.DecodeEvent.Restart) {
                restarted = true
                break
            }
        }
        assertTrue("Expected slip detector to trigger Restart", restarted)

        // MITM key commitment mismatch check
        val wrongCommit = commit.clone().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFalse(LightTouchProtocol.verifyKeyCommit(commit, wrongCommit))
    }

    // ------------------------------------------------------------------
    // 4. ReplayGuard (bounded eviction, timestamp skew, persistence)
    // ------------------------------------------------------------------
    @Test
    fun replay_guard_bounded_eviction_and_persistence() {
        val guard = ReplayGuard(maxEntries = 100)
        val now = System.currentTimeMillis()

        // Insert 150 IDs -> oldest 50 evicted, newest 100 retained (no catastrophic clear!)
        for (i in 0 until 150) {
            guard.checkAndMark("msg_$i", now, now)
        }
        assertEquals(100, guard.size())
        assertTrue(guard.isSeen("msg_149"))
        assertFalse(guard.isSeen("msg_0"))

        // Duplicate recent message blocked
        try {
            guard.checkAndMark("msg_149", now, now)
            fail("Expected ReplayDetectedException")
        } catch (_: ReplayDetectedException) { }

        // Stale timestamp rejected
        try {
            guard.validateTimestamp(now - 30L * 24 * 60 * 60 * 1000, now)
            fail("Expected MessageStaleException")
        } catch (_: MessageStaleException) { }

        // Persistence round-trip
        val restored = ReplayGuard(maxEntries = 100)
        restored.loadFromJson(guard.toJson())
        assertTrue(restored.isSeen("msg_149"))
        assertEquals(100, restored.size())
    }

    // ------------------------------------------------------------------
    // 5. Hardening Regression Tests
    // ------------------------------------------------------------------
    @Test
    fun double_ratchet_encrypt_atomic_rollback_on_oversized_plaintext() {
        val (alice, bob) = createPairedRatchets()
        val beforeJson = alice.exportStateJson()
        val oversized = "A".repeat(RatchetPrimitives.MAX_PLAINTEXT_BYTES + 1)

        try {
            alice.encrypt(oversized, "too_big", false)
            fail("Expected SecurityVerificationException for oversized plaintext")
        } catch (_: SecurityVerificationException) {
            // Expected
        }

        // State must be completely untouched (no DH rotation, no ns/pn/cks advance)
        assertEquals(beforeJson, alice.exportStateJson())

        // Subsequent valid message encrypts at original counter 0 and decrypts cleanly
        val ok = alice.encrypt("valid after failure", "ok1", false)
        assertEquals(0, ok.messageNumber)
        assertEquals("valid after failure", bob.decrypt(ok))
    }

    @Test
    fun light_touch_immediate_abort_on_single_zero_in_5_level() {
        val secret = RatchetPrimitives.randomBytes(LightTouchProtocol.SECRET_BYTES)
        val commit = RatchetPrimitives.randomBytes(LightTouchProtocol.KEY_COMMIT_BYTES)
        val symbols = LightTouchProtocol.encodeFrame(secret, commit, LightTouchProtocol.Mode.FIVE_LEVEL_GRAY)

        val decoder = LightTouchProtocol.FrameDecoder(LightTouchProtocol.Mode.FIVE_LEVEL_GRAY)
        // Feed preamble (9 symbols) + 3 valid data symbols
        for (i in 0 until 12) {
            val event = decoder.onLuminanceSample(symbols[i].toFloat() / 4f)
            assertFalse("Unexpected early restart at $i: $event", event is LightTouchProtocol.DecodeEvent.Restart)
        }
        // Single 0 sample during RECEIVING must abort immediately
        val abortEvent = decoder.onLuminanceSample(0.0f)
        assertTrue("Expected immediate Restart on single 0 sample, got $abortEvent", abortEvent is LightTouchProtocol.DecodeEvent.Restart)
    }

    @Test
    fun light_touch_immediate_abort_on_manchester_violation() {
        val secret = RatchetPrimitives.randomBytes(LightTouchProtocol.SECRET_BYTES)
        val commit = RatchetPrimitives.randomBytes(LightTouchProtocol.KEY_COMMIT_BYTES)
        val symbols = LightTouchProtocol.encodeFrame(secret, commit, LightTouchProtocol.Mode.TWO_LEVEL_MANCHESTER)

        // Test illegal (0, 0) pair
        run {
            val decoder = LightTouchProtocol.FrameDecoder(LightTouchProtocol.Mode.TWO_LEVEL_MANCHESTER)
            // Feed preamble (9 chips) + 2 valid chip pairs (4 chips)
            for (i in 0 until 13) {
                val event = decoder.onLuminanceSample(symbols[i].toFloat())
                assertFalse("Unexpected early restart at $i: $event", event is LightTouchProtocol.DecodeEvent.Restart)
            }
            assertFalse(decoder.onLuminanceSample(0.0f) is LightTouchProtocol.DecodeEvent.Restart)
            val abort00 = decoder.onLuminanceSample(0.0f)
            assertTrue("Expected immediate Restart on Manchester (0,0), got $abort00", abort00 is LightTouchProtocol.DecodeEvent.Restart)
        }

        // Test illegal (1, 1) pair
        run {
            val decoder = LightTouchProtocol.FrameDecoder(LightTouchProtocol.Mode.TWO_LEVEL_MANCHESTER)
            for (i in 0 until 13) {
                val event = decoder.onLuminanceSample(symbols[i].toFloat())
                assertFalse("Unexpected early restart at $i: $event", event is LightTouchProtocol.DecodeEvent.Restart)
            }
            assertFalse(decoder.onLuminanceSample(1.0f) is LightTouchProtocol.DecodeEvent.Restart)
            val abort11 = decoder.onLuminanceSample(1.0f)
            assertTrue("Expected immediate Restart on Manchester (1,1), got $abort11", abort11 is LightTouchProtocol.DecodeEvent.Restart)
        }
    }

    @Test
    fun light_touch_rejects_bad_preamble_alignment_and_key_sizes() {
        val secret = RatchetPrimitives.randomBytes(LightTouchProtocol.SECRET_BYTES)
        val commit = RatchetPrimitives.randomBytes(LightTouchProtocol.KEY_COMMIT_BYTES)
        val symbols = LightTouchProtocol.encodeFrame(secret, commit, LightTouchProtocol.Mode.FIVE_LEVEL_GRAY)

        // Shift preamble off by 1: feed a dark sample then skip index 0
        val misaligned = listOf(0) + listOf(4, 4, 0, 4, 0, 4, 2, 0)
        val decoder = LightTouchProtocol.FrameDecoder(LightTouchProtocol.Mode.FIVE_LEVEL_GRAY)
        var lastEvent: LightTouchProtocol.DecodeEvent? = null
        for (sym in misaligned) {
            lastEvent = decoder.onLuminanceSample(sym.toFloat() / 4f)
        }
        assertTrue("Expected Restart on misaligned preamble, got $lastEvent", lastEvent is LightTouchProtocol.DecodeEvent.Restart)

        // Corrupt mid-level (2) sample in 5-level preamble
        val badMid = listOf(0, 4, 0, 4, 0, 4, 4, 0, 4)
        val midDecoder = LightTouchProtocol.FrameDecoder(LightTouchProtocol.Mode.FIVE_LEVEL_GRAY)
        var midEvent: LightTouchProtocol.DecodeEvent? = null
        for (sym in badMid) {
            midEvent = midDecoder.onLuminanceSample(sym.toFloat() / 4f)
        }
        assertTrue("Expected Restart on bad mid-level sample, got $midEvent", midEvent is LightTouchProtocol.DecodeEvent.Restart)

        // Valid 5-level frame with non-linear gamma mid-level still decodes cleanly
        val gammaDecoder = LightTouchProtocol.FrameDecoder(LightTouchProtocol.Mode.FIVE_LEVEL_GRAY)
        var gammaResult: LightTouchProtocol.DecodedFrame? = null
        val gamma = 1.6f
        for (sym in symbols) {
            val linear = sym.toFloat() / 4f
            val curved = Math.pow(linear.toDouble(), 1.0 / gamma).toFloat()
            val event = gammaDecoder.onLuminanceSample(curved)
            if (event is LightTouchProtocol.DecodeEvent.Success) gammaResult = event.frame
        }
        assertNotNull("Expected gamma-adjusted 5-level decode to succeed", gammaResult)
        assertArrayEquals(secret, gammaResult!!.secret)

        // Key commit rejects non-32-byte keys
        val k32 = ByteArray(32) { 1 }
        try {
            LightTouchProtocol.computeKeyCommit(ByteArray(16), k32, k32, k32)
            fail("Expected IllegalArgumentException for wrong key size")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun identity_bundle_rejects_pipe_whitespace_and_non_canonical_base64() {
        val x = RatchetPrimitives.generateX25519KeyPair()
        val ed = RatchetPrimitives.generateEd25519KeyPair()
        val r0 = RatchetPrimitives.generateX25519KeyPair()

        // Pipe delimiter injection in userId
        val pipeBundle = RatchetPrimitives.createSignedIdentityBundle("alice|bob", x.publicKey, ed, r0.publicKey)
        assertFalse(RatchetPrimitives.verifyIdentityBundle(pipeBundle))

        // Whitespace in userId
        val spaceBundle = RatchetPrimitives.createSignedIdentityBundle("alice bob", x.publicKey, ed, r0.publicKey)
        assertFalse(RatchetPrimitives.verifyIdentityBundle(spaceBundle))

        // Too-short userId
        val shortBundle = RatchetPrimitives.createSignedIdentityBundle("ab", x.publicKey, ed, r0.publicKey)
        assertFalse(RatchetPrimitives.verifyIdentityBundle(shortBundle))

        // Non-canonical Base64 (trailing whitespace / non-canonical trailing pad bits)
        val valid = RatchetPrimitives.createSignedIdentityBundle("alice01", x.publicKey, ed, r0.publicKey)
        assertTrue(RatchetPrimitives.verifyIdentityBundle(valid))
        assertFalse(RatchetPrimitives.verifyIdentityBundle(valid.copy(x25519PublicKeyB64 = valid.x25519PublicKeyB64 + "\n")))
        assertFalse(RatchetPrimitives.verifyIdentityBundle(valid.copy(ed25519PublicKeyB64 = valid.ed25519PublicKeyB64 + " ")))
        assertFalse(RatchetPrimitives.verifyIdentityBundle(valid.copy(ratchetPublicKeyB64 = valid.ratchetPublicKeyB64.trimEnd('='))))
        assertFalse(RatchetPrimitives.verifyIdentityBundle(valid.copy(signatureB64 = valid.signatureB64 + "\n")))

        // Flip an unused low padding bit in the 32-byte key's Base64 encoding (32 bytes = 43 chars + '=')
        val b64Chars = valid.x25519PublicKeyB64.toCharArray()
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val lastIdx = alphabet.indexOf(b64Chars[42])
        b64Chars[42] = alphabet[lastIdx xor 1]
        val nonCanonicalPadBits = String(b64Chars)
        assertNotEquals(valid.x25519PublicKeyB64, nonCanonicalPadBits)
        assertArrayEquals(
            RatchetPrimitives.b64Decode(valid.x25519PublicKeyB64),
            RatchetPrimitives.b64Decode(nonCanonicalPadBits)
        )
        assertFalse(RatchetPrimitives.verifyIdentityBundle(valid.copy(x25519PublicKeyB64 = nonCanonicalPadBits)))
    }

    @Test
    fun replay_guard_clear_resets_seen_ids() {
        val guard = ReplayGuard(maxEntries = 100)
        val now = System.currentTimeMillis()
        guard.checkAndMark("msg_1", now, now)
        guard.checkAndMark("msg_2", now, now)
        assertEquals(2, guard.size())
        assertTrue(guard.isSeen("msg_1"))

        guard.clear()
        assertEquals(0, guard.size())
        assertFalse(guard.isSeen("msg_1"))
        assertFalse(guard.isSeen("msg_2"))

        // ID can be accepted again after explicit clear (e.g. panic wipe)
        guard.checkAndMark("msg_1", now, now)
        assertEquals(1, guard.size())
    }

    @Test
    fun light_touch_gamma_precompensation_and_ips_lcd_dark_floor() {
        val fiveLevels = (0..4).map { LightTouchProtocol.levelToGreen(it, 4) }
        assertEquals(listOf(0, 136, 186, 224, 255), fiveLevels)

        val twoLevels = (0..1).map { LightTouchProtocol.levelToGreen(it, 1) }
        assertEquals(listOf(0, 255), twoLevels)

        // Default decoder (TWO_LEVEL_MANCHESTER, darkThreshold=0.28f) decodes IPS LCD backlit floor (0.24f -> 0.72f)
        val secret = RatchetPrimitives.randomBytes(LightTouchProtocol.SECRET_BYTES)
        val commit = RatchetPrimitives.randomBytes(LightTouchProtocol.KEY_COMMIT_BYTES)
        val symbols = LightTouchProtocol.encodeFrame(secret, commit, LightTouchProtocol.Mode.TWO_LEVEL_MANCHESTER)
        val decoder = LightTouchProtocol.FrameDecoder()
        var decoded: LightTouchProtocol.DecodedFrame? = null
        for (sym in symbols) {
            val lum = 0.24f + sym * (0.72f - 0.24f)
            val event = decoder.onLuminanceSample(lum)
            if (event is LightTouchProtocol.DecodeEvent.Success) decoded = event.frame
        }
        assertNotNull("Expected IPS LCD backlit floor decode to succeed", decoded)
        assertArrayEquals(secret, decoded!!.secret)
    }
}

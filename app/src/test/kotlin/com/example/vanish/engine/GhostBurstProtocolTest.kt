package com.example.vanish.engine

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class GhostBurstProtocolTest {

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
    fun real_and_dummy_inner_payload_round_trip_and_legacy_compat() {
        val realText = "Meet at 21:00 — bring the key"
        val wrappedReal = GhostBurstProtocol.wrapRealPayload(realText)
        val unwrappedReal = GhostBurstProtocol.unwrapInnerPayload(wrappedReal)
        assertFalse(unwrappedReal.isDummy)
        assertEquals(realText, unwrappedReal.text)

        // Empty real message stays real
        val unwrappedEmpty = GhostBurstProtocol.unwrapInnerPayload(GhostBurstProtocol.wrapRealPayload(""))
        assertFalse(unwrappedEmpty.isDummy)
        assertEquals("", unwrappedEmpty.text)

        // Dummy payloads always unwrap to isDummy=true, text="" and stay <= 252 UTF-8 bytes
        repeat(100) {
            val dummy = GhostBurstProtocol.wrapDummyPayload()
            val bytes = dummy.toByteArray(Charsets.UTF_8)
            assertTrue("Dummy exceeded 252 bytes: ${bytes.size}", bytes.size <= GhostBurstProtocol.MAX_SINGLE_BUCKET_RAW_BYTES)
            val unwrapped = GhostBurstProtocol.unwrapInnerPayload(dummy)
            assertTrue(unwrapped.isDummy)
            assertEquals("", unwrapped.text)
        }

        // Legacy unwrapped message (no VGB2 magic header) stays real with original text
        val legacy = "hello from v1/legacy sender"
        val unwrappedLegacy = GhostBurstProtocol.unwrapInnerPayload(legacy)
        assertFalse(unwrappedLegacy.isDummy)
        assertEquals(legacy, unwrappedLegacy.text)
    }

    @Test
    fun dummy_and_short_real_messages_produce_identical_ciphertext_bucket_size() {
        val (alice, bob) = createPairedRatchets()
        val decoder = Base64.getDecoder()

        val realEnv = alice.encrypt(GhostBurstProtocol.wrapRealPayload("hi"), "real1", false)
        val dummyEnv = alice.encrypt(GhostBurstProtocol.wrapDummyPayload(), "dummy1", false)
        val maxSingleReal = "a".repeat(245) // 7-byte magic + 245 = 252 bytes -> still 256B bucket
        val maxSingleEnv = alice.encrypt(GhostBurstProtocol.wrapRealPayload(maxSingleReal), "real2", false)

        val realCtLen = decoder.decode(realEnv.ciphertextB64).size
        val dummyCtLen = decoder.decode(dummyEnv.ciphertextB64).size
        val maxSingleCtLen = decoder.decode(maxSingleEnv.ciphertextB64).size

        // 24B XChaCha20 nonce + 256B padded plaintext + 16B Poly1305 tag = 296B
        assertEquals(296, realCtLen)
        assertEquals(realCtLen, dummyCtLen)
        assertEquals(realCtLen, maxSingleCtLen)

        // All decrypt cleanly in sequence
        assertEquals(GhostBurstProtocol.InnerPayload(false, "hi"), GhostBurstProtocol.unwrapInnerPayload(bob.decrypt(realEnv)))
        assertEquals(GhostBurstProtocol.InnerPayload(true, ""), GhostBurstProtocol.unwrapInnerPayload(bob.decrypt(dummyEnv)))
        assertEquals(GhostBurstProtocol.InnerPayload(false, maxSingleReal), GhostBurstProtocol.unwrapInnerPayload(bob.decrypt(maxSingleEnv)))
    }

    @Test
    fun isWithinSingleBucket_detects_252_byte_threshold() {
        val exactMax = "x".repeat(245) // 7B header + 245B = 252B
        val oneOver = "x".repeat(246)  // 7B header + 246B = 253B -> jumps to 512B bucket

        assertTrue(GhostBurstProtocol.isWithinSingleBucket("short message"))
        assertTrue(GhostBurstProtocol.isWithinSingleBucket(exactMax))
        assertFalse(GhostBurstProtocol.isWithinSingleBucket(oneOver))

        // Multi-byte UTF-8 characters counted by byte length, not String.length
        val multiByteFits = "é".repeat(122) // 122 * 2 = 244B (+ 7B header = 251B)
        val multiByteOver = "é".repeat(123) // 123 * 2 = 246B (+ 7B header = 253B)
        assertTrue(GhostBurstProtocol.isWithinSingleBucket(multiByteFits))
        assertFalse(GhostBurstProtocol.isWithinSingleBucket(multiByteOver))
    }

    @Test
    fun jittered_delay_stays_within_bounds_for_all_paces() {
        for (pace in GhostBurstProtocol.Pace.values()) {
            val seen = mutableSetOf<Long>()
            repeat(500) {
                val delay = GhostBurstProtocol.nextJitteredDelayMs(pace)
                assertTrue(
                    "Delay $delay out of [${pace.minIntervalMs}, ${pace.maxIntervalMs}] for $pace",
                    delay in pace.minIntervalMs..pace.maxIntervalMs
                )
                seen.add(delay)
            }
            assertTrue("Expected jitter variation for $pace", seen.size > 10)
        }
    }

    @Test
    fun estimateBytes_matches_approx_1kb_per_packet() {
        // 30m @ ~1s -> 1800 packets * 1024 = 1,843,200 (~1.8 MB)
        assertEquals(
            1800L * 1024L,
            GhostBurstProtocol.estimateBytes(GhostBurstProtocol.Duration.MIN_30, GhostBurstProtocol.Pace.FAST_1S)
        )
        // 1h @ ~1s -> 3600 packets * 1024 = 3,686,400 (~3.6 MB)
        assertEquals(
            3600L * 1024L,
            GhostBurstProtocol.estimateBytes(GhostBurstProtocol.Duration.HOUR_1, GhostBurstProtocol.Pace.FAST_1S)
        )
        // 30m @ ~10s -> 180 packets * 1024 = 184,320 (~180 KB)
        assertEquals(
            180L * 1024L,
            GhostBurstProtocol.estimateBytes(GhostBurstProtocol.Duration.MIN_30, GhostBurstProtocol.Pace.LIGHT_10S)
        )
        // 15m @ ~2s -> 450 packets * 1024 = 460,800 (~450 KB)
        assertEquals(
            450L * 1024L,
            GhostBurstProtocol.estimateBytes(GhostBurstProtocol.Duration.MIN_15, GhostBurstProtocol.Pace.NORMAL_2S)
        )
        // 1h @ 10-30s (avg 20s) -> 180 packets * 1024 = 184,320 (~180 KB)
        assertEquals(
            180L * 1024L,
            GhostBurstProtocol.estimateBytes(GhostBurstProtocol.Duration.HOUR_1, GhostBurstProtocol.Pace.RANDOM_10_30S)
        )
    }

    @Test
    fun canAddBurst_enforces_server_rate_limit_budget() {
        assertEquals(40, GhostBurstProtocol.SERVER_RATE_LIMIT_PER_10S)
        assertEquals(30, GhostBurstProtocol.SAFE_BURST_BUDGET_PER_10S)

        val fast = GhostBurstProtocol.Pace.FAST_1S
        // 1st and 2nd FAST_1S (12.5 + 12.5 = 25 <= 30) allowed
        assertTrue(GhostBurstProtocol.canAddBurst(emptyList(), fast))
        assertTrue(GhostBurstProtocol.canAddBurst(listOf(fast), fast))
        // 3rd and 4th FAST_1S (37.5 / 50 > 30) blocked
        assertFalse(GhostBurstProtocol.canAddBurst(listOf(fast, fast), fast))
        assertFalse(GhostBurstProtocol.canAddBurst(listOf(fast, fast, fast), fast))

        // 2x FAST_1S (25) + LIGHT_10S (1.25) = 26.25 <= 30 allowed
        assertTrue(GhostBurstProtocol.canAddBurst(listOf(fast, fast), GhostBurstProtocol.Pace.LIGHT_10S))
        // 2x FAST_1S (25) + NORMAL_2S (6.25) = 31.25 > 30 blocked
        assertFalse(GhostBurstProtocol.canAddBurst(listOf(fast, fast), GhostBurstProtocol.Pace.NORMAL_2S))
    }

    @Test
    fun end_to_end_dummy_burst_rotates_dh_and_keeps_real_messages_synced() {
        val (alice, bob) = createPairedRatchets()

        // Alice sends dummy -> Bob decrypts dummy
        val aDummy1 = alice.encrypt(GhostBurstProtocol.wrapDummyPayload(), "d1", false)
        val bRecvD1 = GhostBurstProtocol.unwrapInnerPayload(bob.decrypt(aDummy1))
        assertTrue(bRecvD1.isDummy)
        assertEquals("", bRecvD1.text)

        // Bob replies with dummy -> Bob's DH key rotates on reply
        val bDummy1 = bob.encrypt(GhostBurstProtocol.wrapDummyPayload(), "d2", false)
        val aRecvD1 = GhostBurstProtocol.unwrapInnerPayload(alice.decrypt(bDummy1))
        assertTrue(aRecvD1.isDummy)

        // Alice sends real message -> DH key rotates again relative to aDummy1
        val aReal1 = alice.encrypt(GhostBurstProtocol.wrapRealPayload("secret check-in"), "r1", true)
        assertNotEquals(aDummy1.dhPubB64, aReal1.dhPubB64)
        val bRecvR1 = GhostBurstProtocol.unwrapInnerPayload(bob.decrypt(aReal1))
        assertFalse(bRecvR1.isDummy)
        assertEquals("secret check-in", bRecvR1.text)

        // Bob replies with real message -> DH key rotates relative to bDummy1
        val bReal1 = bob.encrypt(GhostBurstProtocol.wrapRealPayload("all clear"), "r2", false)
        assertNotEquals(bDummy1.dhPubB64, bReal1.dhPubB64)
        val aRecvR1 = GhostBurstProtocol.unwrapInnerPayload(alice.decrypt(bReal1))
        assertFalse(aRecvR1.isDummy)
        assertEquals("all clear", aRecvR1.text)

        // Out-of-order dummy + real still decrypt and classify accurately
        val aDummy2 = alice.encrypt(GhostBurstProtocol.wrapDummyPayload(), "d3", false)
        val aReal2 = alice.encrypt(GhostBurstProtocol.wrapRealPayload("after dummy"), "r3", false)
        val bRecvR2 = GhostBurstProtocol.unwrapInnerPayload(bob.decrypt(aReal2))
        val bRecvD2 = GhostBurstProtocol.unwrapInnerPayload(bob.decrypt(aDummy2))
        assertFalse(bRecvR2.isDummy)
        assertEquals("after dummy", bRecvR2.text)
        assertTrue(bRecvD2.isDummy)
        assertEquals("", bRecvD2.text)
    }
}

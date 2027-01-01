package com.example.vanish.engine

import com.example.vanish.engine.RatchetPrimitives.b64Decode
import com.example.vanish.engine.RatchetPrimitives.b64Encode
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class QuantumSafeInviteTest {

    private data class TestIdentity(
        val userId: String,
        val displayName: String,
        val x25519: RatchetPrimitives.KeyPairBytes,
        val ed25519: RatchetPrimitives.KeyPairBytes,
        val r0: RatchetPrimitives.KeyPairBytes,
        val bundle: IdentityBundle
    )

    private fun newIdentity(userId: String, displayName: String): TestIdentity {
        val x = RatchetPrimitives.generateX25519KeyPair()
        val ed = RatchetPrimitives.generateEd25519KeyPair()
        val r0 = RatchetPrimitives.generateX25519KeyPair()
        val bundle = RatchetPrimitives.createSignedIdentityBundle(userId, x.publicKey, ed, r0.publicKey)
        return TestIdentity(userId, displayName, x, ed, r0, bundle)
    }

    // ------------------------------------------------------------------
    // 1. ML-KEM-768 FIPS 203 Encapsulate / Decapsulate
    // ------------------------------------------------------------------
    @Test
    fun mlkem768_round_trip_matches_and_has_expected_lengths() {
        val kp = QuantumSafeInvite.generateMlKem768KeyPair()
        assertEquals(QuantumSafeInvite.ML_KEM_768_PUB_BYTES, kp.publicKey.size)
        assertEquals(QuantumSafeInvite.ML_KEM_768_PRIV_BYTES, kp.privateKey.size)

        val enc = QuantumSafeInvite.mlKem768Encapsulate(kp.publicKey)
        assertEquals(QuantumSafeInvite.ML_KEM_768_CIPHERTEXT_BYTES, enc.ciphertext.size)
        assertEquals(QuantumSafeInvite.ML_KEM_768_SHARED_SECRET_BYTES, enc.sharedSecret.size)

        val decSecret = QuantumSafeInvite.mlKem768Decapsulate(kp.privateKey, enc.ciphertext)
        assertArrayEquals(enc.sharedSecret, decSecret)

        // Flip 1 bit in ciphertext -> ML-KEM implicit rejection derives a DIFFERENT shared secret
        val tamperedCt = enc.ciphertext.copyOf()
        tamperedCt[0] = (tamperedCt[0].toInt() xor 0x01).toByte()
        val rejectedSecret = QuantumSafeInvite.mlKem768Decapsulate(kp.privateKey, tamperedCt)
        assertFalse(enc.sharedSecret.contentEquals(rejectedSecret))
    }

    @Test
    fun mlkem768_rejects_invalid_key_and_ciphertext_lengths() {
        val kp = QuantumSafeInvite.generateMlKem768KeyPair()
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.mlKem768Encapsulate(ByteArray(32))
        }
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.mlKem768Decapsulate(ByteArray(64), ByteArray(QuantumSafeInvite.ML_KEM_768_CIPHERTEXT_BYTES))
        }
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.mlKem768Decapsulate(kp.privateKey, ByteArray(16))
        }
    }

    // ------------------------------------------------------------------
    // 2. Full Hybrid PQ Invite -> Accept -> Double Ratchet Messaging
    // ------------------------------------------------------------------
    @Test
    fun full_alice_bob_hybrid_pq_invite_and_double_ratchet_succeeds() {
        val alice = newIdentity("alice_01", "Alice")
        val bob = newIdentity("bob_02", "Bob")
        val pin = "4829"
        val lookupId = QuantumSafeInvite.generateLookupId()
        val inviteSecret = QuantumSafeInvite.generateInviteSecret()
        val stealthCode = QuantumSafeInvite.formatStealthCode(lookupId, inviteSecret)
        val expiresAtMs = System.currentTimeMillis() + QuantumSafeInvite.EXPIRY_1_HOUR_MS

        // Alice generates ML-KEM-768 keypair and seals invite blob
        val aliceKem = QuantumSafeInvite.generateMlKem768KeyPair()
        val sealedInvite = QuantumSafeInvite.sealInvitePayload(
            lookupId = lookupId,
            inviteSecret = inviteSecret,
            optionalPin = pin,
            expiresAtMs = expiresAtMs,
            payload = QuantumSafeInvite.InvitePayload(
                displayName = alice.displayName,
                bundle = alice.bundle,
                mlKemPubB64 = aliceKem.publicKeyB64()
            )
        )

        // Bob parses stealth code, opens invite, encapsulates ML-KEM-768, derives hybrid root key & seals accept
        val parsed = QuantumSafeInvite.parseInviteInput("  $stealthCode \n")
        assertNotNull(parsed)
        assertEquals(lookupId, parsed!!.lookupId)
        assertArrayEquals(inviteSecret, parsed.inviteSecret)

        val openedInvite = QuantumSafeInvite.openInvitePayload(
            lookupId = parsed.lookupId,
            inviteSecret = parsed.inviteSecret,
            optionalPin = pin,
            expiresAtMs = expiresAtMs,
            sealedBlob = sealedInvite
        )
        assertEquals("Alice", openedInvite.displayName)
        assertEquals(alice.bundle, openedInvite.bundle)

        val enc = QuantumSafeInvite.mlKem768Encapsulate(b64Decode(openedInvite.mlKemPubB64))
        val bobDh = RatchetPrimitives.computeX25519SharedSecret(bob.x25519.privateKey, openedInvite.bundle.x25519PublicKeyBytes())
        val bobHybridRoot = QuantumSafeInvite.deriveHybridRootKey(
            x25519DhSecret = bobDh,
            mlKemSharedSecret = enc.sharedSecret,
            myEd25519Pub = bob.ed25519.publicKey,
            peerEd25519Pub = openedInvite.bundle.ed25519PublicKeyBytes()
        )
        val sealedAccept = QuantumSafeInvite.sealAcceptPayload(
            lookupId = parsed.lookupId,
            inviteSecret = parsed.inviteSecret,
            optionalPin = pin,
            payload = QuantumSafeInvite.AcceptPayload(
                displayName = bob.displayName,
                bundle = bob.bundle,
                mlKemCiphertextB64 = b64Encode(enc.ciphertext)
            )
        )

        // Alice opens accept blob, decapsulates ML-KEM-768, derives hybrid root key
        val openedAccept = QuantumSafeInvite.openAcceptPayload(
            lookupId = lookupId,
            inviteSecret = inviteSecret,
            optionalPin = pin,
            sealedAcceptBlob = sealedAccept
        )
        assertEquals("Bob", openedAccept.displayName)
        assertEquals(bob.bundle, openedAccept.bundle)

        val aliceKemSecret = QuantumSafeInvite.mlKem768Decapsulate(
            aliceKem.privateKey,
            b64Decode(openedAccept.mlKemCiphertextB64)
        )
        val aliceDh = RatchetPrimitives.computeX25519SharedSecret(alice.x25519.privateKey, openedAccept.bundle.x25519PublicKeyBytes())
        val aliceHybridRoot = QuantumSafeInvite.deriveHybridRootKey(
            x25519DhSecret = aliceDh,
            mlKemSharedSecret = aliceKemSecret,
            myEd25519Pub = alice.ed25519.publicKey,
            peerEd25519Pub = openedAccept.bundle.ed25519PublicKeyBytes()
        )

        // BOTH derive the exact same Hybrid Root Key
        assertArrayEquals(enc.sharedSecret, aliceKemSecret)
        assertArrayEquals(aliceHybridRoot, bobHybridRoot)

        // Full Double Ratchet bidirectional + simultaneous first sends work cleanly
        val aliceRatchet = DoubleRatchet.initSymmetric(
            myUserId = alice.userId,
            peerUserId = bob.userId,
            myEd25519Pub = alice.ed25519.publicKey,
            peerEd25519Pub = bob.ed25519.publicKey,
            sharedRootKey = aliceHybridRoot,
            myInitialRatchetKeyPair = alice.r0,
            peerInitialRatchetPub = bob.r0.publicKey
        )
        val bobRatchet = DoubleRatchet.initSymmetric(
            myUserId = bob.userId,
            peerUserId = alice.userId,
            myEd25519Pub = bob.ed25519.publicKey,
            peerEd25519Pub = alice.ed25519.publicKey,
            sharedRootKey = bobHybridRoot,
            myInitialRatchetKeyPair = bob.r0,
            peerInitialRatchetPub = alice.r0.publicKey
        )

        val a0 = aliceRatchet.encrypt("Quantum-safe hello!", "m1", false)
        val b0 = bobRatchet.encrypt("Simultaneous reply!", "m2", true)
        assertEquals("Quantum-safe hello!", bobRatchet.decrypt(a0))
        assertEquals("Simultaneous reply!", aliceRatchet.decrypt(b0))

        val a1 = aliceRatchet.encrypt("Turn 2 post-quantum!", "m3", false)
        assertEquals("Turn 2 post-quantum!", bobRatchet.decrypt(a1))
        val b1 = bobRatchet.encrypt("DH rotated cleanly!", "m4", false)
        assertEquals("DH rotated cleanly!", aliceRatchet.decrypt(b1))
        // In simultaneous first sends, Role A rotated on turn 0 (a0) and Role B rotates on turn 1 (b1),
        // so at least one party's DH public key must have rotated between turn 0 and turn 1.
        assertTrue(a0.dhPubB64 != a1.dhPubB64 || b0.dhPubB64 != b1.dhPubB64)
    }

    @Test
    fun hybrid_root_key_depends_on_both_x25519_and_mlkem_secrets() {
        val alice = newIdentity("alice_01", "Alice")
        val bob = newIdentity("bob_02", "Bob")
        val xSecret = RatchetPrimitives.randomBytes(32)
        val pqSecret = RatchetPrimitives.randomBytes(32)

        val baseline = QuantumSafeInvite.deriveHybridRootKey(xSecret, pqSecret, alice.ed25519.publicKey, bob.ed25519.publicKey)
        val swapped = QuantumSafeInvite.deriveHybridRootKey(xSecret, pqSecret, bob.ed25519.publicKey, alice.ed25519.publicKey)
        assertArrayEquals(baseline, swapped)

        val changedX = QuantumSafeInvite.deriveHybridRootKey(RatchetPrimitives.randomBytes(32), pqSecret, alice.ed25519.publicKey, bob.ed25519.publicKey)
        val changedPq = QuantumSafeInvite.deriveHybridRootKey(xSecret, RatchetPrimitives.randomBytes(32), alice.ed25519.publicKey, bob.ed25519.publicKey)
        assertFalse(baseline.contentEquals(changedX))
        assertFalse(baseline.contentEquals(changedPq))
    }

    // ------------------------------------------------------------------
    // 3. Optional 4-digit PIN enforcement
    // ------------------------------------------------------------------
    @Test
    fun wrong_pin_or_missing_pin_fails_decryption() {
        val alice = newIdentity("alice_01", "Alice")
        val kem = QuantumSafeInvite.generateMlKem768KeyPair()
        val lookupId = QuantumSafeInvite.generateLookupId()
        val secret = QuantumSafeInvite.generateInviteSecret()
        val expiresAtMs = System.currentTimeMillis() + QuantumSafeInvite.EXPIRY_10_MIN_MS

        val sealed = QuantumSafeInvite.sealInvitePayload(
            lookupId, secret, "1234", expiresAtMs,
            QuantumSafeInvite.InvitePayload("Alice", alice.bundle, kem.publicKeyB64())
        )

        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.openInvitePayload(lookupId, secret, "1235", expiresAtMs, sealed)
        }
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.openInvitePayload(lookupId, secret, "", expiresAtMs, sealed)
        }
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.openInvitePayload(lookupId, secret, "12a4", expiresAtMs, sealed)
        }
        assertThrows(IllegalArgumentException::class.java) {
            QuantumSafeInvite.normalizePin("123")
        }
        assertThrows(IllegalArgumentException::class.java) {
            QuantumSafeInvite.normalizePin("12345")
        }
        assertEquals("", QuantumSafeInvite.normalizePin("   "))
        assertEquals("0042", QuantumSafeInvite.normalizePin("0042"))
    }

    // ------------------------------------------------------------------
    // 4. Stealth Code & `#`-Fragment Link Parsing
    // ------------------------------------------------------------------
    @Test
    fun parse_invite_input_accepts_stealth_code_and_fragment_urls() {
        val lookupId = QuantumSafeInvite.generateLookupId()
        val secret = QuantumSafeInvite.generateInviteSecret()
        val secretB64Url = QuantumSafeInvite.encodeInviteSecret(secret)
        val stealth = QuantumSafeInvite.formatStealthCode(lookupId, secret)

        // Zero "vanish" branding in canonical stealth code
        assertFalse(stealth.lowercase().contains("vanish"))
        assertEquals(QuantumSafeInvite.LOOKUP_ID_LENGTH, lookupId.length)
        assertEquals(QuantumSafeInvite.INVITE_SECRET_B64URL_LENGTH, secretB64Url.length)

        val p1 = QuantumSafeInvite.parseInviteInput("  $stealth  ")
        assertEquals(QuantumSafeInvite.ParsedInvite(lookupId, secret), p1)

        val p2 = QuantumSafeInvite.parseInviteInput("https://relay.example.com/$lookupId#$secretB64Url")
        assertEquals(QuantumSafeInvite.ParsedInvite(lookupId, secret), p2)

        val p3 = QuantumSafeInvite.parseInviteInput("  https://relay.example.com/i/$lookupId/?ref=1#$secretB64Url\n")
        assertEquals(QuantumSafeInvite.ParsedInvite(lookupId, secret), p3)

        val p4 = QuantumSafeInvite.parseInviteInput("https://relay.example.com/#$lookupId.$secretB64Url")
        assertEquals(QuantumSafeInvite.ParsedInvite(lookupId, secret), p4)

        // Reject malformed inputs
        assertNull(QuantumSafeInvite.parseInviteInput(""))
        assertNull(QuantumSafeInvite.parseInviteInput("short.$secretB64Url"))
        assertNull(QuantumSafeInvite.parseInviteInput("$lookupId.tooshort"))
        assertNull(QuantumSafeInvite.parseInviteInput("$lookupId.$secretB64Url.extra"))
        assertNull(QuantumSafeInvite.parseInviteInput("https://example.com/$lookupId#a#b"))
        assertNull(QuantumSafeInvite.parseInviteInput("not a code $stealth"))
        // Non-canonical trailing base64url bits (16 bytes -> last char has 4 zero padding bits)
        val rawChars = secretB64Url.toCharArray()
        val badSecretBytes = Base64.getUrlDecoder().decode(secretB64Url)
        assertEquals(16, badSecretBytes.size)
        val lastIdx = rawChars.lastIndex
        rawChars[lastIdx] = if (rawChars[lastIdx] == 'A') 'B' else 'A'
        if (Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(String(rawChars))) != String(rawChars)) {
            assertNull(QuantumSafeInvite.parseInviteInput("$lookupId.${String(rawChars)}"))
        }
    }

    // ------------------------------------------------------------------
    // 5. 4-Emoji Short Auth String
    // ------------------------------------------------------------------
    @Test
    fun four_emojis_is_symmetric_distinct_alphabet_and_sensitive_to_1bit_change() {
        assertEquals(64, QuantumSafeInvite.SAS_EMOJIS.size)
        assertEquals(64, QuantumSafeInvite.SAS_EMOJIS.distinct().size)

        val alice = newIdentity("alice_01", "Alice")
        val bob = newIdentity("bob_02", "Bob")

        val eAlice = QuantumSafeInvite.computeFourEmojis(
            alice.userId, alice.x25519.publicKey, alice.ed25519.publicKey,
            bob.userId, bob.x25519.publicKey, bob.ed25519.publicKey
        )
        val eBob = QuantumSafeInvite.computeFourEmojis(
            bob.userId, bob.x25519.publicKey, bob.ed25519.publicKey,
            alice.userId, alice.x25519.publicKey, alice.ed25519.publicKey
        )
        assertEquals(eAlice, eBob)
        assertEquals(4, eAlice.split(" ").size)
        assertTrue(eAlice.split(" ").all { it in QuantumSafeInvite.SAS_EMOJIS })

        // Verify 1-bit flip in X25519 public key changes the SAS (check across multiple samples to avoid 1/2^24 fluke)
        var changedCount = 0
        for (bit in 0 until 8) {
            val flippedX = bob.x25519.publicKey.copyOf()
            flippedX[0] = (flippedX[0].toInt() xor (1 shl bit)).toByte()
            val eFlipped = QuantumSafeInvite.computeFourEmojis(
                alice.userId, alice.x25519.publicKey, alice.ed25519.publicKey,
                bob.userId, flippedX, bob.ed25519.publicKey
            )
            if (eFlipped != eAlice) changedCount++
        }
        assertEquals(8, changedCount)

        // UserId change also changes SAS
        val eWrongId = QuantumSafeInvite.computeFourEmojis(
            alice.userId, alice.x25519.publicKey, alice.ed25519.publicKey,
            "mallory_99", bob.x25519.publicKey, bob.ed25519.publicKey
        )
        assertNotEquals(eAlice, eWrongId)
    }

    // ------------------------------------------------------------------
    // 6. Tamper Detection & AAD Binding
    // ------------------------------------------------------------------
    @Test
    fun tampered_lookupId_expiry_blob_or_swap_throws_security_exception() {
        val alice = newIdentity("alice_01", "Alice")
        val kem = QuantumSafeInvite.generateMlKem768KeyPair()
        val lookupId = QuantumSafeInvite.generateLookupId()
        val otherLookupId = QuantumSafeInvite.generateLookupId()
        val secret = QuantumSafeInvite.generateInviteSecret()
        val expiresAtMs = System.currentTimeMillis() + QuantumSafeInvite.EXPIRY_24_HOURS_MS

        val sealed = QuantumSafeInvite.sealInvitePayload(
            lookupId, secret, "", expiresAtMs,
            QuantumSafeInvite.InvitePayload("Alice", alice.bundle, kem.publicKeyB64())
        )

        // Tampered lookupId
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.openInvitePayload(otherLookupId, secret, "", expiresAtMs, sealed)
        }
        // Tampered expiresAtMs
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.openInvitePayload(lookupId, secret, "", expiresAtMs + 1000L, sealed)
        }
        // Tampered sealedBlob
        val raw = b64Decode(sealed)
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.openInvitePayload(lookupId, secret, "", expiresAtMs, b64Encode(raw))
        }
        // Wrong invite secret
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.openInvitePayload(lookupId, QuantumSafeInvite.generateInviteSecret(), "", expiresAtMs, sealed)
        }
        // Cross-domain swap: invite blob cannot be opened as accept blob
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.openAcceptPayload(lookupId, secret, "", sealed)
        }
        // Tampered identity bundle refused on seal
        val forgedBundle = alice.bundle.copy(x25519PublicKeyB64 = RatchetPrimitives.generateX25519KeyPair().publicKeyB64())
        assertThrows(SecurityVerificationException::class.java) {
            QuantumSafeInvite.sealInvitePayload(
                lookupId, secret, "", expiresAtMs,
                QuantumSafeInvite.InvitePayload("Alice", forgedBundle, kem.publicKeyB64())
            )
        }
    }

    @Test
    fun expiry_constants_match_expected_durations() {
        assertEquals(600_000L, QuantumSafeInvite.EXPIRY_10_MIN_MS)
        assertEquals(3_600_000L, QuantumSafeInvite.EXPIRY_1_HOUR_MS)
        assertEquals(86_400_000L, QuantumSafeInvite.EXPIRY_24_HOURS_MS)
    }
}

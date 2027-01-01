package com.example.vanish.engine

import org.junit.Assert.*
import org.junit.Test

/** Each test plays the attacker. */
class AttackTest {
    private class Person(val id: String) {
        val x = RatchetPrimitives.generateX25519KeyPair().publicKey
        val ed = RatchetPrimitives.randomBytes(32)
    }

    @Test fun `someone in the middle can fake the emojis but not the number`() {
        val alice = Person("alice001")
        val bob = Person("bobbob01")
        val fakeX = RatchetPrimitives.generateX25519KeyPair().publicKey
        val fakeEd = RatchetPrimitives.randomBytes(32)
        // The attacker is free to pick a new ID each time, so no new keys are even needed.
        val seenByAlice = HashMap<String, String>()
        repeat(20_000) {
            val id = "toAlice$it"
            seenByAlice[QuantumSafeInvite.computeFourEmojis(alice.id, alice.x, alice.ed, id, fakeX, fakeEd)] = id
        }
        var match: Pair<String, String>? = null
        for (i in 0 until 20_000) {
            val id = "toBob$i"
            val other = seenByAlice[QuantumSafeInvite.computeFourEmojis(bob.id, bob.x, bob.ed, id, fakeX, fakeEd)] ?: continue
            match = other to id
            break
        }
        assertNotNull("this is why the emojis alone are not proof", match)
        val (toAlice, toBob) = match!!
        assertNotEquals(
            RatchetPrimitives.computeSafetyNumber(alice.id, alice.x, alice.ed, toAlice, fakeX, fakeEd),
            RatchetPrimitives.computeSafetyNumber(bob.id, bob.x, bob.ed, toBob, fakeX, fakeEd)
        )
    }

    @Test fun `both honest sides see the same number`() {
        val a = Person("alice001")
        val b = Person("bobbob01")
        assertEquals(
            RatchetPrimitives.computeSafetyNumber(a.id, a.x, a.ed, b.id, b.x, b.ed),
            RatchetPrimitives.computeSafetyNumber(b.id, b.x, b.ed, a.id, a.x, a.ed)
        )
    }

    @Test fun `what the relay stores about a PIN does not reveal it`() {
        val secret = QuantumSafeInvite.generateInviteSecret()
        val stored = QuantumSafeInvite.hashPinProof(QuantumSafeInvite.derivePinProof(secret, "4821"))
        // The relay tries every PIN, but does not have the secret from the link.
        val guess = QuantumSafeInvite.generateInviteSecret()
        for (pin in 0..9999) {
            val candidate = QuantumSafeInvite.derivePinProof(guess, "%04d".format(pin))
            assertNotEquals(stored, QuantumSafeInvite.hashPinProof(candidate))
        }
        assertEquals(stored, QuantumSafeInvite.hashPinProof(QuantumSafeInvite.derivePinProof(secret, "4821")))
        assertNotEquals(stored, QuantumSafeInvite.hashPinProof(QuantumSafeInvite.derivePinProof(secret, "4822")))
        // Nor may the proof that is sent to the relay be the key that opens the invite.
        assertNotEquals(
            RatchetPrimitives.b64Encode(QuantumSafeInvite.deriveInviteKey(secret, "4821")),
            QuantumSafeInvite.derivePinProof(secret, "4821")
        )
    }

    @Test fun `a PIN proof needs a real PIN`() {
        val secret = QuantumSafeInvite.generateInviteSecret()
        for (bad in listOf("", "123", "12345", "abcd", "١٢٣٤")) {
            assertThrows(IllegalArgumentException::class.java) { QuantumSafeInvite.derivePinProof(secret, bad) }
        }
    }

    @Test fun `only JPEG pictures reach the decoder`() {
        fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() } + ByteArray(64)
        assertTrue(EncryptedMediaHelper.isJpeg(bytes(0xFF, 0xD8, 0xFF, 0xE0)))
        assertFalse("WebP", EncryptedMediaHelper.isJpeg("RIFF0000WEBPVP8L".toByteArray()))
        assertFalse("DNG", EncryptedMediaHelper.isJpeg(bytes(0x49, 0x49, 0x2A, 0x00)))
        assertFalse("PNG", EncryptedMediaHelper.isJpeg(bytes(0x89, 0x50, 0x4E, 0x47)))
        assertFalse("HEIC", EncryptedMediaHelper.isJpeg(bytes(0, 0, 0, 0x18, 0x66, 0x74, 0x79, 0x70)))
        assertFalse(EncryptedMediaHelper.isJpeg(ByteArray(0)))
        assertFalse(EncryptedMediaHelper.isJpeg(byteArrayOf(-1, -40, -1)))
    }

    @Test fun `a name can't be disguised with invisible or reversing characters`() {
        assertEquals("Mom", QuantumSafeInvite.sanitizeDisplayName("M\u200Bo\u202Em\u2066\u0000"))
        assertEquals("Mom Dad", QuantumSafeInvite.sanitizeDisplayName(" Mom\r\n\tDad "))
        assertEquals("", QuantumSafeInvite.sanitizeDisplayName("\u202E\u2060 \uFEFF"))
        assertEquals("joined emoji stay whole", "👩‍💻 శ్రీ", QuantumSafeInvite.sanitizeDisplayName("👩‍💻 శ్రీ"))
    }
}

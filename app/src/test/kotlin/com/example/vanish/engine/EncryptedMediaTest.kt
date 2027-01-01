package com.example.vanish.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64

class EncryptedMediaTest {

    @Test
    fun imagePayloadWrapAndExtractRoundTrip() {
        val sampleBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val b64 = EncryptedMediaHelper.encodeBase64(sampleBytes)
        val wrapped = GhostBurstProtocol.wrapImagePayload(b64)

        assertTrue(GhostBurstProtocol.isImagePayload(wrapped))
        assertEquals(b64, GhostBurstProtocol.extractImageB64(wrapped))
        assertArrayEquals(sampleBytes, Base64.getDecoder().decode(GhostBurstProtocol.extractImageB64(wrapped)))
    }

    @Test
    fun nonImagePayloadSafety() {
        val plain = "hello vanish"
        assertFalse(GhostBurstProtocol.isImagePayload(plain))
        assertNull(GhostBurstProtocol.extractImageB64(plain))

        val empty = ""
        assertFalse(GhostBurstProtocol.isImagePayload(empty))
        assertNull(GhostBurstProtocol.extractImageB64(empty))

        // Partial prefix should not match
        val almost = "\u0000VIMG1"
        assertFalse(GhostBurstProtocol.isImagePayload(almost))
        assertNull(GhostBurstProtocol.extractImageB64(almost))
    }

    @Test
    fun payloadSizeSafeEnforcesMaxPlaintextBoundary() {
        // 44 KiB raw JPEG -> Base64 (~59 KiB) must be safe even with VIMG1 + VGB2 headers
        val raw44k = ByteArray(EncryptedMediaHelper.MAX_IMAGE_RAW_BYTES)
        val b64Safe = EncryptedMediaHelper.encodeBase64(raw44k)
        assertTrue(EncryptedMediaHelper.isPayloadSizeSafe(b64Safe))

        // Exact boundary check against RatchetPrimitives.MAX_PLAINTEXT_BYTES (64 KiB)
        val headerOverhead = GhostBurstProtocol.MAGIC_IMAGE.toByteArray(Charsets.UTF_8).size +
            GhostBurstProtocol.wrapRealPayload("").toByteArray(Charsets.UTF_8).size
        val exactMax = "A".repeat(RatchetPrimitives.MAX_PLAINTEXT_BYTES - headerOverhead)
        assertTrue(EncryptedMediaHelper.isPayloadSizeSafe(exactMax))

        val oneOver = "A".repeat(RatchetPrimitives.MAX_PLAINTEXT_BYTES - headerOverhead + 1)
        assertFalse(EncryptedMediaHelper.isPayloadSizeSafe(oneOver))

        // 65 KiB must be rejected
        assertFalse(EncryptedMediaHelper.isPayloadSizeSafe("B".repeat(65 * 1024)))
    }

    @Test
    fun doubleRatchetRoundTrips44KbEncryptedImagePayload() {
        val aliceEd = RatchetPrimitives.generateEd25519KeyPair()
        val bobEd = RatchetPrimitives.generateEd25519KeyPair()
        val aliceR0 = RatchetPrimitives.generateX25519KeyPair()
        val bobR0 = RatchetPrimitives.generateX25519KeyPair()
        val rootKey = RatchetPrimitives.randomBytes(32)

        val alice = DoubleRatchet.initSymmetric(
            myUserId = "alice",
            peerUserId = "bob",
            myEd25519Pub = aliceEd.publicKey,
            peerEd25519Pub = bobEd.publicKey,
            sharedRootKey = rootKey,
            myInitialRatchetKeyPair = aliceR0,
            peerInitialRatchetPub = bobR0.publicKey
        )
        val bob = DoubleRatchet.initSymmetric(
            myUserId = "bob",
            peerUserId = "alice",
            myEd25519Pub = bobEd.publicKey,
            peerEd25519Pub = aliceEd.publicKey,
            sharedRootKey = rootKey,
            myInitialRatchetKeyPair = bobR0,
            peerInitialRatchetPub = aliceR0.publicKey
        )

        // Simulate a 44 KiB compressed JPEG
        val fakeJpeg = ByteArray(EncryptedMediaHelper.MAX_IMAGE_RAW_BYTES)
        SecureRandom().nextBytes(fakeJpeg)
        val b64 = EncryptedMediaHelper.encodeBase64(fakeJpeg)
        assertTrue(EncryptedMediaHelper.isPayloadSizeSafe(b64))

        // Mimic VanishEngine.encryptOutgoingMessage: wrapRealPayload(wrapImagePayload(b64))
        val imagePayload = GhostBurstProtocol.wrapImagePayload(b64)
        val wirePlaintext = GhostBurstProtocol.wrapRealPayload(imagePayload)

        val envelope = alice.encrypt(
            plaintext = wirePlaintext,
            messageId = "img_test_001",
            isBlurred = false
        )
        // Confirm wire JSON comfortably fits under relay server's 128 KiB cap
        val wireJsonBytes = envelope.toJson().toByteArray(Charsets.UTF_8).size
        assertTrue("Wire JSON ($wireJsonBytes B) must be < 128 KiB", wireJsonBytes < 128 * 1024)

        val decrypted = bob.decrypt(envelope)
        val inner = GhostBurstProtocol.unwrapInnerPayload(decrypted)
        assertFalse(inner.isDummy)
        assertTrue(GhostBurstProtocol.isImagePayload(inner.text))

        val extractedB64 = GhostBurstProtocol.extractImageB64(inner.text)
        assertEquals(b64, extractedB64)
        assertArrayEquals(fakeJpeg, Base64.getDecoder().decode(extractedB64))
    }
}

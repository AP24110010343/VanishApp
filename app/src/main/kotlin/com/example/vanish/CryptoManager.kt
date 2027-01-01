package com.example.vanish

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.example.vanish.engine.RatchetPrimitives
import com.example.vanish.engine.RatchetPrimitives.wipe
import com.example.vanish.engine.VanishEngine
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-Backed Tink + Keystore Manager for VanishApp (v2).
 *
 * - Local storage encryption: Tink AES-256-GCM wrapped in Android Keystore master key
 * - Database passphrase:      256-bit random key inside EncryptedSharedPreferences (StrongBox preferred)
 * - Messaging crypto:         Delegated to [VanishEngine] (X25519 + Ed25519 + Double Ratchet + XChaCha20-Poly1305)
 * - Legacy P-256 ECDH:        Retained ONLY for reading historical v1 messages
 */
class CryptoManager private constructor() {
    private val aead: Aead
    private val keyPair: KeyPair by lazy { getOrGeneratePersistentKeys() }

    init {
        try {
            AeadConfig.register()
            val keysetHandle = AndroidKeysetManager.Builder()
                .withSharedPref(VanishApp.getContext(), "vanish_keyset", "vanish_prefs")
                .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                .withMasterKeyUri("android-keystore://vanish_master_key")
                .build()
                .keysetHandle
            aead = keysetHandle.getPrimitive(Aead::class.java)
        } catch (e: Exception) {
            throw RuntimeException("Forensic Security Error: Failed to initialize Tink keyset", e)
        }
    }

    private fun getOrGeneratePersistentKeys(): KeyPair {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias("identity_key")) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            val builder = KeyGenParameterSpec.Builder(
                "identity_key",
                KeyProperties.PURPOSE_AGREE_KEY
            ).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    builder.setIsStrongBoxBacked(true)
                    kpg.initialize(builder.build())
                    kpg.generateKeyPair()
                } catch (_: Exception) {
                    // Device lacks StrongBox HSM — fall back cleanly to TEE-backed Keystore
                    val fallbackSpec = KeyGenParameterSpec.Builder(
                        "identity_key",
                        KeyProperties.PURPOSE_AGREE_KEY
                    ).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).build()
                    kpg.initialize(fallbackSpec)
                    kpg.generateKeyPair()
                }
            } else {
                kpg.initialize(builder.build())
                kpg.generateKeyPair()
            }
        }
        val entry = ks.getEntry("identity_key", null) as KeyStore.PrivateKeyEntry
        val certificate = ks.getCertificate("identity_key")
        return KeyPair(certificate.publicKey, entry.privateKey)
    }

    /**
     * Hardened HKDF-SHA256 derivation for legacy v1 P-256 ECDH reads.
     * Note: all new v2 messaging uses X25519 + Double Ratchet in [VanishEngine].
     */
    fun generateSharedSecret(remotePublicKeyBytes: ByteArray): ByteArray {
        val keyFactory = KeyFactory.getInstance("EC")
        val remotePublicKey = keyFactory.generatePublic(X509EncodedKeySpec(remotePublicKeyBytes))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(keyPair.private)
        agreement.doPhase(remotePublicKey, true)
        val sharedRaw = agreement.generateSecret()
        return try {
            // Upgrade from bare SHA-256 to RFC 5869 HKDF-SHA256 with domain separation
            RatchetPrimitives.hkdfSha256(
                ikm = sharedRaw,
                salt = ByteArray(32),
                info = "Vanish-v1-Legacy-ECDH".toByteArray(Charsets.UTF_8),
                outputLength = 32
            )
        } finally {
            sharedRaw.wipe()
        }
    }

    fun getPublicKey(): ByteArray = keyPair.public.encoded

    fun getPublicKeyB64(): String = Base64.encodeToString(keyPair.public.encoded, Base64.NO_WRAP)

    fun encryptWithSharedSecret(plaintext: String, sharedSecret: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = ByteArray(12)
        SecureRandom().nextBytes(iv)
        val spec = GCMParameterSpec(128, iv)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sharedSecret, "AES"), spec)
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    fun decryptWithSharedSecret(ciphertextB64: String, sharedSecret: ByteArray): String {
        return try {
            val combined = Base64.decode(ciphertextB64, Base64.DEFAULT)
            if (combined.size < 28) return "[Message Encrypted]"
            val iv = combined.sliceArray(0 until 12)
            val ciphertext = combined.sliceArray(12 until combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val spec = GCMParameterSpec(128, iv)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sharedSecret, "AES"), spec)
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Exception) {
            "[Message Encrypted]"
        }
    }

    fun encrypt(plaintext: String): String = encrypt(plaintext, null)

    fun encrypt(plaintext: String, associatedData: ByteArray?): String {
        return try {
            val ciphertext = aead.encrypt(plaintext.toByteArray(Charsets.UTF_8), associatedData)
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        } catch (e: Exception) {
            throw SecurityException("Encryption failed", e)
        }
    }

    fun decrypt(ciphertext: String): String = decrypt(ciphertext, null)

    fun decrypt(ciphertext: String, associatedData: ByteArray?): String {
        return try {
            val decoded = Base64.decode(ciphertext, Base64.DEFAULT)
            val decrypted = aead.decrypt(decoded, associatedData)
            String(decrypted, Charsets.UTF_8)
        } catch (_: Exception) {
            "[Message Encrypted]"
        }
    }

    fun getDatabasePassphrase(): ByteArray {
        val context = VanishApp.getContext()
        val masterKey = MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        val securePrefs = EncryptedSharedPreferences.create(
            context,
            "vanish_secure_vault_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )

        var pass = securePrefs.getString("db_passphrase_v3", null)
        if (pass == null) {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            pass = Base64.encodeToString(bytes, Base64.NO_WRAP)
            bytes.wipe()
            securePrefs.edit().putString("db_passphrase_v3", pass).commit()
        }
        return Base64.decode(pass, Base64.DEFAULT)
    }

    companion object {
        @Volatile private var instance: CryptoManager? = null
        fun getInstance(): CryptoManager = instance ?: synchronized(this) {
            instance ?: CryptoManager().also { instance = it }
        }

        fun initialize() {
            getInstance()
            // Warm up VanishEngine v2 identity vault
            VanishEngine.getInstance(VanishApp.getContext()).getMyIdentityBundle()
        }
    }
}

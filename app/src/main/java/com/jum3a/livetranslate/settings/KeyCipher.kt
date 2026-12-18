package com.jum3a.livetranslate.settings

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts the API keys before they are saved. Null means "can't here": the caller keeps plain text. */
interface KeyCipher {
    fun encrypt(plain: String): String?
    fun decrypt(stored: String): String?

    companion object {
        const val PREFIX = "enc1:"
        fun isEncrypted(stored: String) = stored.startsWith(PREFIX)
    }
}

/**
 * AES-256-GCM with a key that lives in the phone's Android Keystore (hardware-backed on most
 * phones) and never leaves it, so the saved keys can't be read by copying the app's files.
 */
class KeystoreCipher : KeyCipher {
    private val key: SecretKey? by lazy {
        runCatching {
            val ks = KeyStore.getInstance(STORE).apply { load(null) }
            (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
                ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).apply {
                    init(
                        KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build(),
                    )
                }.generateKey()
        }.getOrNull()
    }

    override fun encrypt(plain: String): String? {
        val k = key ?: return null
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, k) }
            val out = cipher.iv + cipher.doFinal(plain.toByteArray())
            KeyCipher.PREFIX + Base64.encodeToString(out, Base64.NO_WRAP)
        }.getOrNull()
    }

    override fun decrypt(stored: String): String? {
        val k = key ?: return null
        return runCatching {
            val data = Base64.decode(stored.removePrefix(KeyCipher.PREFIX), Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORM).apply {
                init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, data, 0, IV_BYTES))
            }
            String(cipher.doFinal(data, IV_BYTES, data.size - IV_BYTES))
        }.getOrNull()
    }

    private companion object {
        const val STORE = "AndroidKeyStore"
        const val ALIAS = "alo_api_keys"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}

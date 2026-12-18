package com.jum3a.livetranslate.settings

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingsStoreTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Reversible stand-in for the Android Keystore, which Robolectric doesn't have. */
    private class FakeCipher : KeyCipher {
        override fun encrypt(plain: String) = KeyCipher.PREFIX + plain.reversed()
        override fun decrypt(stored: String) = stored.removePrefix(KeyCipher.PREFIX).reversed()
    }

    private class BrokenCipher : KeyCipher {
        override fun encrypt(plain: String) = KeyCipher.PREFIX + "x"
        override fun decrypt(stored: String): String? = null
    }

    @Test
    fun `keys are saved encrypted and read back`() {
        val store = SettingsStore(context, FakeCipher())
        store.update { it.copy(apiKey = "gsk_123", claudeKey = "sk-ant-456", githubToken = "github_pat_789") }
        assertTrue(KeyCipher.isEncrypted(prefs.getString("apiKey", "")!!))
        assertFalse(prefs.all.values.any { it.toString().contains("gsk_123") })
        val again = SettingsStore(context, FakeCipher()).value
        assertEquals("gsk_123", again.apiKey)
        assertEquals("sk-ant-456", again.claudeKey)
        assertEquals("github_pat_789", again.githubToken)
    }

    @Test
    fun `plain keys from older versions are encrypted on first load`() {
        prefs.edit().putString("apiKey", "gsk_old").commit()
        val store = SettingsStore(context, FakeCipher())
        assertEquals("gsk_old", store.value.apiKey)
        assertTrue(KeyCipher.isEncrypted(prefs.getString("apiKey", "")!!))
    }

    @Test
    fun `a cipher that can't decrypt never loses the key`() {
        val store = SettingsStore(context, BrokenCipher())
        store.update { it.copy(apiKey = "gsk_keep") }
        assertEquals("gsk_keep", prefs.getString("apiKey", ""))
        assertEquals("gsk_keep", SettingsStore(context, BrokenCipher()).value.apiKey)
    }
}

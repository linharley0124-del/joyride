package inc.`fun`.joyride

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties.BLOCK_MODE_GCM
import android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE
import android.security.keystore.KeyProperties.PURPOSE_DECRYPT
import android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
import android.util.Base64
import java.security.Key
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** Encrypts and stores the user's Gemini API key and model selection in Android Keystore. */
class GeminiConfig(context: Context) {
    companion object {
        const val DEFAULT_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
        private const val PREFS_NAME = "gemini_settings"
        private const val KEY_API_KEY = "api_key_enc"
        private const val KEY_MODEL = "model"
        private const val KEYSTORE_ALIAS = "joyride.gemini.key"

        fun normalizeApiKey(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
            return trimmed
        }

        fun normalizeModel(raw: String?): String {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return DEFAULT_MODEL
            return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
        }

        fun maskApiKey(key: String): String {
            if (key.length <= 8) return "••••••••"
            return key.take(4) + "••••••••" + key.takeLast(4)
        }
    }

    private val store = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val hasApiKey: Boolean
        get() = !store.getString(KEY_API_KEY, null).isNullOrEmpty()

    private fun key(): Key {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return keys.getKey(KEYSTORE_ALIAS, null) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(KEYSTORE_ALIAS, PURPOSE_ENCRYPT or PURPOSE_DECRYPT)
                    .setBlockModes(BLOCK_MODE_GCM)
                    .setEncryptionPaddings(ENCRYPTION_PADDING_NONE)
                    .build()
            )
            generateKey()
        }
    }

    fun saveApiKey(raw: String): Boolean {
        val normalized = normalizeApiKey(raw) ?: return false
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.iv + cipher.doFinal(normalized.toByteArray(Charsets.UTF_8))
        val encoded = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        return store.edit().putString(KEY_API_KEY, encoded).commit()
    }

    fun apiKey(): String? {
        val encoded = store.getString(KEY_API_KEY, null) ?: return null
        return runCatching {
            val data = Base64.decode(encoded, Base64.NO_WRAP)
            if (data.size <= 12) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOf(12)))
            normalizeApiKey(String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8))
        }.getOrNull()
    }

    fun maskedApiKey(): String? = apiKey()?.let(::maskApiKey)

    fun clearApiKey() {
        store.edit().remove(KEY_API_KEY).apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEYSTORE_ALIAS)
        }
    }

    fun model(): String = normalizeModel(store.getString(KEY_MODEL, DEFAULT_MODEL))

    fun saveModel(raw: String?) {
        store.edit().putString(KEY_MODEL, normalizeModel(raw)).apply()
    }
}

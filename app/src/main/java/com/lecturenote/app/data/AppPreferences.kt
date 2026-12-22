package com.lecturenote.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Local-only encrypted preferences storing the user's Gemini API key and preferred text model.
 */
class AppPreferences(context: Context) {

    private val prefs: SharedPreferences = createSecurePrefs(context)

    private val _apiKey = MutableStateFlow(prefs.getString(KEY_API_KEY, "") ?: "")
    val apiKey: StateFlow<String> = _apiKey.asStateFlow()

    private val _textModel = MutableStateFlow(
        prefs.getString(KEY_TEXT_MODEL, DEFAULT_TEXT_MODEL) ?: DEFAULT_TEXT_MODEL
    )
    val textModel: StateFlow<String> = _textModel.asStateFlow()

    fun setApiKey(value: String) {
        val trimmed = value.trim()
        prefs.edit().putString(KEY_API_KEY, trimmed).apply()
        _apiKey.value = trimmed
    }

    fun setTextModel(model: String) {
        val chosen = model.trim().ifEmpty { DEFAULT_TEXT_MODEL }
        prefs.edit().putString(KEY_TEXT_MODEL, chosen).apply()
        _textModel.value = chosen
    }

    private fun createSecurePrefs(context: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Throwable) {
            // Rare fallback if Keystore fails on custom ROMs
            context.getSharedPreferences("${PREFS_NAME}_fallback", Context.MODE_PRIVATE)
        }
    }

    companion object {
        private const val PREFS_NAME = "lecture_note_secure_prefs"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_TEXT_MODEL = "gemini_text_model"

        const val DEFAULT_TEXT_MODEL = "gemini-3.8-flash"
        const val LITE_TEXT_MODEL = "gemini-3.5-flash-lite"
        const val LIVE_ASR_MODEL = "models/gemini-transcribe-live-1"
    }
}

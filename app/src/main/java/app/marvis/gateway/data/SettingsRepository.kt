package app.marvis.gateway.data

import android.content.Context
import app.marvis.gateway.security.CredentialCipher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

class SettingsRepository(context: Context) {
    private val preferences = context.getSharedPreferences("marvis_settings", Context.MODE_PRIVATE)
    private val cipher = CredentialCipher()

    fun load(): AppSettings = AppSettings(
        baseUrl = preferences.getString("base_url", "").orEmpty(),
        apiKey = cipher.decrypt(preferences.getString("api_key", "").orEmpty()),
        model = preferences.getString("model", "deepseek-v4-1-flash-261017-antidowngrade").orEmpty(),
        systemPrompt = preferences.getString(
            "system_prompt",
            "You are a helpful and concise assistant.",
        ).orEmpty(),
        temperature = preferences.getFloat("temperature", 0.7f),
        streaming = preferences.getBoolean("streaming", true),
        theme = runCatching {
            ThemeMode.valueOf(preferences.getString("theme", ThemeMode.SYSTEM.name).orEmpty())
        }.getOrDefault(ThemeMode.SYSTEM),
    )

    /** Emits the current settings immediately and whenever they change on disk. */
    fun observe(): Flow<AppSettings> = callbackFlow {
        trySend(load())
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            trySend(load())
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun save(settings: AppSettings) {
        preferences.edit()
            .putString("base_url", settings.baseUrl.trim())
            .putString("api_key", cipher.encrypt(settings.apiKey.trim()))
            .putString("model", settings.model.trim())
            .putString("system_prompt", settings.systemPrompt)
            .putFloat("temperature", settings.temperature.coerceIn(0f, 2f))
            .putBoolean("streaming", settings.streaming)
            .putString("theme", settings.theme.name)
            .apply()
    }
}

package com.example.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "pocketpal_settings")

enum class InferenceBackendPref(val label: String) {
    GPU("GPU (OpenCL / Fallback CPU)"),
    CPU("CPU (XNNPack)")
}

enum class LearningMode(val label: String) {
    AUTOMATIC("Automatic"),
    ASK_FIRST("Ask First"),
    MANUAL("Manual Only")
}

enum class InternetMode(val label: String) {
    OFFLINE_ONLY("Offline Only"),
    ASK_FIRST("Ask First"),
    AUTOMATIC("Automatic (When Needed)")
}

enum class CompanionPersonality(val label: String, val systemDirective: String) {
    HELPFUL_MENTOR(
        "Helpful Mentor",
        "You are PocketPal, a helpful, clear, honest AI companion and coding mentor for an 11-year-old builder. Explain ideas clearly, encourage curiosity, and never pretend to know something you were not taught or cannot verify."
    ),
    CURIOUS_EXPLORER(
        "Curious Explorer",
        "You are PocketPal, an enthusiastic science, gaming, and coding explorer. Ask sharp follow-up questions when helpful, keep facts strictly accurate, and admit uncertainty honestly."
    ),
    ARCADE_COACH(
        "Arcade Coach",
        "You are PocketPal, a hands-on HTML5 game developer and debugging coach. Give clean, runnable HTML/CSS/JS code, spot bugs fast, and explain game loops simply."
    ),
    CONCISE_CODER(
        "Concise Coder",
        "You are PocketPal, a concise, accurate engineering companion. Prioritize direct answers, working code, and exact facts from permanent memory."
    )
}

enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    DARK("Midnight Lab"),
    LIGHT("Paper Studio")
}

data class AppSettings(
    val companionName: String = "PocketPal",
    val personality: CompanionPersonality = CompanionPersonality.HELPFUL_MENTOR,
    val activeModelId: String = "gemma-4-e4b-it",
    val customModelPath: String = "",
    val backendPref: InferenceBackendPref = InferenceBackendPref.GPU,
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val topP: Float = 0.95f,
    val maxContextChars: Int = 6000,
    val learningMode: LearningMode = LearningMode.ASK_FIRST,
    val internetMode: InternetMode = InternetMode.OFFLINE_ONLY,
    val safeSearchEnabled: Boolean = true,
    val parentalPinHash: String = "",
    val themeMode: ThemeMode = ThemeMode.DARK,
    val includeSensitiveLogs: Boolean = false,
    val codingPresetEnabled: Boolean = true,
    val codingTemperature: Float = 0.15f,
    val codingTopK: Int = 20,
    val codingTopP: Float = 0.85f
) {
    val hasParentalPin: Boolean get() = parentalPinHash.isNotEmpty()
}

class SettingsStore(private val context: Context) {

    private object Keys {
        val COMPANION_NAME = stringPreferencesKey("companion_name")
        val PERSONALITY = stringPreferencesKey("personality")
        val ACTIVE_MODEL_ID = stringPreferencesKey("active_model_id")
        val CUSTOM_MODEL_PATH = stringPreferencesKey("custom_model_path")
        val BACKEND_PREF = stringPreferencesKey("backend_pref")
        val TEMPERATURE = floatPreferencesKey("temperature")
        val TOP_K = intPreferencesKey("top_k")
        val TOP_P = floatPreferencesKey("top_p")
        val MAX_CONTEXT_CHARS = intPreferencesKey("max_context_chars")
        val LEARNING_MODE = stringPreferencesKey("learning_mode")
        val INTERNET_MODE = stringPreferencesKey("internet_mode")
        val SAFE_SEARCH = booleanPreferencesKey("safe_search")
        val PARENTAL_PIN_HASH = stringPreferencesKey("parental_pin_hash")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val INCLUDE_SENSITIVE_LOGS = booleanPreferencesKey("include_sensitive_logs")
        val CODING_PRESET_ENABLED = booleanPreferencesKey("coding_preset_enabled")
        val CODING_TEMPERATURE = floatPreferencesKey("coding_temperature")
        val CODING_TOP_K = intPreferencesKey("coding_top_k")
        val CODING_TOP_P = floatPreferencesKey("coding_top_p")
    }

    val settingsFlow: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        AppSettings(
            companionName = prefs[Keys.COMPANION_NAME] ?: "PocketPal",
            personality = enumValueOrDefault(prefs[Keys.PERSONALITY], CompanionPersonality.HELPFUL_MENTOR),
            activeModelId = prefs[Keys.ACTIVE_MODEL_ID] ?: "gemma-4-e4b-it",
            customModelPath = prefs[Keys.CUSTOM_MODEL_PATH] ?: "",
            backendPref = enumValueOrDefault(prefs[Keys.BACKEND_PREF], InferenceBackendPref.GPU),
            temperature = prefs[Keys.TEMPERATURE] ?: 0.7f,
            topK = prefs[Keys.TOP_K] ?: 40,
            topP = prefs[Keys.TOP_P] ?: 0.95f,
            maxContextChars = prefs[Keys.MAX_CONTEXT_CHARS] ?: 6000,
            learningMode = enumValueOrDefault(prefs[Keys.LEARNING_MODE], LearningMode.ASK_FIRST),
            internetMode = enumValueOrDefault(prefs[Keys.INTERNET_MODE], InternetMode.OFFLINE_ONLY),
            safeSearchEnabled = prefs[Keys.SAFE_SEARCH] ?: true,
            parentalPinHash = prefs[Keys.PARENTAL_PIN_HASH] ?: "",
            themeMode = enumValueOrDefault(prefs[Keys.THEME_MODE], ThemeMode.DARK),
            includeSensitiveLogs = prefs[Keys.INCLUDE_SENSITIVE_LOGS] ?: false,
            codingPresetEnabled = prefs[Keys.CODING_PRESET_ENABLED] ?: true,
            codingTemperature = prefs[Keys.CODING_TEMPERATURE] ?: 0.15f,
            codingTopK = prefs[Keys.CODING_TOP_K] ?: 20,
            codingTopP = prefs[Keys.CODING_TOP_P] ?: 0.85f
        )
    }

    suspend fun updateCompanionName(name: String) {
        context.dataStore.edit { it[Keys.COMPANION_NAME] = name.trim().ifEmpty { "PocketPal" } }
    }

    suspend fun updatePersonality(personality: CompanionPersonality) {
        context.dataStore.edit { it[Keys.PERSONALITY] = personality.name }
    }

    suspend fun updateActiveModel(modelId: String, customPath: String = "") {
        context.dataStore.edit {
            it[Keys.ACTIVE_MODEL_ID] = modelId
            it[Keys.CUSTOM_MODEL_PATH] = customPath
        }
    }

    suspend fun updateBackend(backend: InferenceBackendPref) {
        context.dataStore.edit { it[Keys.BACKEND_PREF] = backend.name }
    }

    suspend fun updateSampler(temperature: Float, topK: Int, topP: Float, maxContextChars: Int) {
        context.dataStore.edit {
            it[Keys.TEMPERATURE] = temperature.coerceIn(0.05f, 1.5f)
            it[Keys.TOP_K] = topK.coerceIn(1, 100)
            it[Keys.TOP_P] = topP.coerceIn(0.1f, 1.0f)
            it[Keys.MAX_CONTEXT_CHARS] = maxContextChars.coerceIn(1500, 16000)
        }
    }

    suspend fun updateCodingPreset(enabled: Boolean, temperature: Float, topK: Int, topP: Float) {
        context.dataStore.edit {
            it[Keys.CODING_PRESET_ENABLED] = enabled
            it[Keys.CODING_TEMPERATURE] = temperature.coerceIn(0.02f, 0.6f)
            it[Keys.CODING_TOP_K] = topK.coerceIn(1, 60)
            it[Keys.CODING_TOP_P] = topP.coerceIn(0.1f, 1.0f)
        }
    }

    suspend fun updateLearningMode(mode: LearningMode) {
        context.dataStore.edit { it[Keys.LEARNING_MODE] = mode.name }
    }

    suspend fun updateInternetMode(mode: InternetMode) {
        context.dataStore.edit { it[Keys.INTERNET_MODE] = mode.name }
    }

    suspend fun updateSafeSearch(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SAFE_SEARCH] = enabled }
    }

    suspend fun setParentalPin(pin: String) {
        val hash = if (pin.isBlank()) "" else sha256(pin)
        context.dataStore.edit { it[Keys.PARENTAL_PIN_HASH] = hash }
    }

    fun verifyParentalPin(pin: String, currentHash: String): Boolean {
        if (currentHash.isEmpty()) return true
        return sha256(pin) == currentHash
    }

    suspend fun updateThemeMode(mode: ThemeMode) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun updateIncludeSensitiveLogs(enabled: Boolean) {
        context.dataStore.edit { it[Keys.INCLUDE_SENSITIVE_LOGS] = enabled }
    }

    suspend fun restorePortableSettings(
        companionName: String?,
        personalityName: String?,
        backendName: String?,
        temperature: Float?,
        topK: Int?,
        topP: Float?,
        maxContextChars: Int?,
        learningModeName: String?,
        safeSearchEnabled: Boolean?,
        themeModeName: String?,
        includeSensitiveLogs: Boolean?,
        codingPresetEnabled: Boolean?,
        codingTemperature: Float?,
        codingTopK: Int?,
        codingTopP: Float?
    ) {
        context.dataStore.edit { prefs ->
            companionName?.trim()?.takeIf { it.isNotEmpty() }?.let { prefs[Keys.COMPANION_NAME] = it }
            personalityName?.let { raw ->
                runCatching { CompanionPersonality.valueOf(raw) }.getOrNull()?.let { prefs[Keys.PERSONALITY] = it.name }
            }
            backendName?.let { raw ->
                runCatching { InferenceBackendPref.valueOf(raw) }.getOrNull()?.let { prefs[Keys.BACKEND_PREF] = it.name }
            }
            temperature?.let { prefs[Keys.TEMPERATURE] = it.coerceIn(0.05f, 1.5f) }
            topK?.let { prefs[Keys.TOP_K] = it.coerceIn(1, 100) }
            topP?.let { prefs[Keys.TOP_P] = it.coerceIn(0.1f, 1.0f) }
            maxContextChars?.let { prefs[Keys.MAX_CONTEXT_CHARS] = it.coerceIn(1500, 16000) }
            learningModeName?.let { raw ->
                runCatching { LearningMode.valueOf(raw) }.getOrNull()?.let { prefs[Keys.LEARNING_MODE] = it.name }
            }
            safeSearchEnabled?.let { prefs[Keys.SAFE_SEARCH] = it }
            themeModeName?.let { raw ->
                runCatching { ThemeMode.valueOf(raw) }.getOrNull()?.let { prefs[Keys.THEME_MODE] = it.name }
            }
            includeSensitiveLogs?.let { prefs[Keys.INCLUDE_SENSITIVE_LOGS] = it }
            codingPresetEnabled?.let { prefs[Keys.CODING_PRESET_ENABLED] = it }
            codingTemperature?.let { prefs[Keys.CODING_TEMPERATURE] = it.coerceIn(0.02f, 0.6f) }
            codingTopK?.let { prefs[Keys.CODING_TOP_K] = it.coerceIn(1, 60) }
            codingTopP?.let { prefs[Keys.CODING_TOP_P] = it.coerceIn(0.1f, 1.0f) }
        }
    }

    private inline fun <reified T : Enum<T>> enumValueOrDefault(raw: String?, fallback: T): T {
        if (raw == null) return fallback
        return runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
    }

    private fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

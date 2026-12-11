package com.pixel.companion

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import java.io.File
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/**
 * All settings. Ordinary settings live in SharedPreferences; every API key lives in
 * EncryptedSharedPreferences whose master key is held by the Android Keystore.
 * Keys are never written to logs.
 */
class Prefs(ctx: Context) {
    private val app = ctx.applicationContext
    val sp: SharedPreferences = app.getSharedPreferences("pixel_settings", Context.MODE_PRIVATE)

    private var secure: SharedPreferences? = null
    private val memSecrets = HashMap<String, String>()
    @Volatile var secureStorageProblem: String? = null

    private fun secrets(): SharedPreferences? {
        secure?.let { return it }
        synchronized(this) {
            secure?.let { return it }
            fun create(): SharedPreferences = EncryptedSharedPreferences.create(
                "pixel_secrets", MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC), app,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            secure = try {
                create()
            } catch (e: Exception) {
                // A corrupted keystore entry is a known failure mode on some old tablets: reset once.
                try {
                    File(app.applicationInfo.dataDir, "shared_prefs/pixel_secrets.xml").delete()
                    create()
                } catch (e2: Exception) {
                    secureStorageProblem = "Secure storage unavailable (${e2.javaClass.simpleName}); keys are kept in memory only."
                    null
                }
            }
            return secure
        }
    }

    private fun secret(k: String): String = secrets()?.getString(k, "") ?: memSecrets[k] ?: ""
    private fun putSecret(k: String, v: String) {
        val s = secrets()
        if (s != null) s.edit().putString(k, v.trim()).apply() else memSecrets[k] = v.trim()
    }

    private fun str(k: String, d: String) = object : ReadWriteProperty<Any?, String> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getString(k, d) ?: d
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) { sp.edit().putString(k, value).apply() }
    }
    private fun bool(k: String, d: Boolean) = object : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getBoolean(k, d)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) { sp.edit().putBoolean(k, value).apply() }
    }
    private fun int(k: String, d: Int) = object : ReadWriteProperty<Any?, Int> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getInt(k, d)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) { sp.edit().putInt(k, value).apply() }
    }
    private fun flt(k: String, d: Float) = object : ReadWriteProperty<Any?, Float> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getFloat(k, d)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Float) { sp.edit().putFloat(k, value).apply() }
    }

    // ---- AI ----
    var aiProvider by str("ai_provider", "openai")            // openai | anthropic | gemini
    var openaiModel by str("openai_model", "gpt-4o-mini")
    var anthropicModel by str("anthropic_model", "claude-haiku-5-5")
    var geminiModel by str("gemini_model", "gemini-2.5-flash")
    var openaiKey: String get() = secret("openai") ; set(v) = putSecret("openai", v)
    var anthropicKey: String get() = secret("anthropic") ; set(v) = putSecret("anthropic", v)
    var geminiKey: String get() = secret("gemini") ; set(v) = putSecret("gemini", v)
    fun activeKey() = when (aiProvider) { "anthropic" -> anthropicKey; "gemini" -> geminiKey; else -> openaiKey }
    fun activeModel() = when (aiProvider) { "anthropic" -> anthropicModel; "gemini" -> geminiModel; else -> openaiModel }

    // ---- Voice ----
    var language by str("language", "en-US")
    var sttProvider by str("stt_provider", "android")          // android | openai
    var sttModel by str("stt_model", "whisper-1")
    var ttsProvider by str("tts_provider", "local")            // local | openai | elevenlabs
    var openaiVoice by str("openai_voice", "coral")
    var openaiTtsModel by str("openai_tts_model", "gpt-4o-mini-tts")
    var elevenKey: String get() = secret("eleven") ; set(v) = putSecret("eleven", v)
    var elevenVoiceId by str("eleven_voice", "EXAVITQu4vr4xnSDxMaL")
    var elevenModel by str("eleven_model", "eleven_flash_v2_5")
    var speechRate by flt("speech_rate", 1.0f)
    var reactionsLocalVoice by bool("reactions_local", true)
    var followUp by bool("follow_up", true)
    var micDeviceId by int("mic_device", 0)

    // ---- Wake word / mic ----
    var wakeEnabled by bool("wake_enabled", true)
    var picovoiceKey: String get() = secret("picovoice") ; set(v) = putSecret("picovoice", v)
    var wakeKeywordPath by str("wake_ppn", "")
    var wakeBuiltin by str("wake_builtin", "COMPUTER")
    var wakeSensitivity by flt("wake_sens", 0.6f)
    var micMuted by bool("mic_muted", false)

    // ---- Weather ----
    var city by str("city", "Seoul")
    var lat by flt("lat", 37.5665f)
    var lon by flt("lon", 126.9780f)
    var celsius by bool("celsius", true)
    var weatherCache by str("weather_cache", "")

    // ---- Search ----
    var searchProvider by str("search_provider", "news_rss")   // news_rss | tavily | brave
    var tavilyKey: String get() = secret("tavily") ; set(v) = putSecret("tavily", v)
    var braveKey: String get() = secret("brave") ; set(v) = putSecret("brave", v)

    // ---- Memory / persona ----
    var memoryEnabled by bool("memory_enabled", true)
    var historyTurns by int("history_turns", 8)
    var userName by str("user_name", "")
    var personaNote by str("persona_note", "")

    // ---- Notifications / companion ----
    var briefingEnabled by bool("briefing_enabled", false)
    var briefingHour by int("briefing_hour", 8)
    var briefingMinute by int("briefing_minute", 0)
    var briefingNews by bool("briefing_news", true)
    var weatherAlerts by bool("weather_alerts", true)
    var proactive by bool("proactive", false)

    // ---- Display ----
    var theme by str("theme", "dark")                          // dark | light | auto
    var brightness by int("brightness", -1)                    // -1 = system, else 1..100
    var animIntensity by flt("anim_intensity", 1.0f)
    var batterySaver by bool("battery_saver", false)
    var sleepMinutes by int("sleep_minutes", 5)
    var kiosk by bool("kiosk", false)
    var keepCpuAwake by bool("keep_cpu", true)
    var onboarded by bool("onboarded", false)

    fun hasAnyAiKey() = activeKey().isNotBlank()
    fun wipeAll() { sp.edit().clear().apply(); secrets()?.edit()?.clear()?.apply(); memSecrets.clear() }
}

package com.pixel.companion

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

/** Every setting in one scrolling screen, built in code (no XML layouts or support libraries). */
class SettingsActivity : Activity() {
    private lateinit var core: PixelCore
    private lateinit var p: Prefs
    private lateinit var pal: Palette
    private lateinit var box: LinearLayout
    private lateinit var wakeFileLabel: TextView
    private lateinit var briefingBtn: Button

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        core = (application as PixelApp).core; p = core.prefs; pal = Themes.resolve(p.theme)
        val sv = ScrollView(this).apply { setBackgroundColor(pal.bg) }
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(48)) }
        sv.addView(box); setContentView(sv)
        build()
    }

    override fun onPause() { super.onPause(); core.onSettingsChanged() }

    // ------------------------------------------------------------------ small UI helpers
    private fun header(t: String) = box.addView(TextView(this).apply {
        text = t; textSize = 18f; setTextColor(pal.accent); setPadding(0, dp(26), 0, dp(4)) })

    private fun note(t: String) = box.addView(TextView(this).apply { text = t; textSize = 12f; setTextColor(pal.sub); setPadding(0, dp(2), 0, dp(4)) })

    private fun label(t: String) = box.addView(TextView(this).apply { text = t; textSize = 13f; setTextColor(pal.sub); setPadding(0, dp(10), 0, 0) })

    private fun spinner(title: String, labels: List<String>, current: Int, onPick: (Int) -> Unit) {
        label(title)
        box.addView(Spinner(this).apply {
            adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_item, labels).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(current.coerceIn(0, labels.size - 1))
            var first = true
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(a: AdapterView<*>?, v: View?, pos: Int, id: Long) { if (first) { first = false; return }; onPick(pos) }
                override fun onNothingSelected(a: AdapterView<*>?) {}
            }
        })
    }

    private fun field(title: String, value: String, secret: Boolean = false, number: Boolean = false, onChange: (String) -> Unit) {
        label(title)
        box.addView(EditText(this).apply {
            setText(value); setTextColor(pal.text); setHintTextColor(pal.sub); setSingleLine()
            inputType = when { secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; number -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                else -> InputType.TYPE_CLASS_TEXT }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { onChange(s?.toString() ?: "") }
            })
        })
    }

    private fun toggle(title: String, value: Boolean, onChange: (Boolean) -> Unit) {
        box.addView(Switch(this).apply {
            text = title; isChecked = value; setTextColor(pal.text); setPadding(0, dp(10), 0, dp(4))
            setOnCheckedChangeListener { _: CompoundButton, c: Boolean -> onChange(c) }
        })
    }

    private fun slider(title: String, min: Int, max: Int, value: Int, fmt: (Int) -> String, onChange: (Int) -> Unit) {
        val tv = TextView(this).apply { setTextColor(pal.sub); textSize = 13f; setPadding(0, dp(10), 0, 0); text = "$title: ${fmt(value)}" }
        box.addView(tv)
        box.addView(SeekBar(this).apply {
            this.max = max - min; progress = value - min
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, user: Boolean) { tv.text = "$title: ${fmt(v + min)}"; if (user) onChange(v + min) }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
    }

    private fun button(t: String, onClick: () -> Unit): Button {
        val b = Button(this).apply { text = t; setOnClickListener { onClick() }; isAllCaps = false }
        box.addView(b); return b
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------------ screen
    private fun build() {
        box.addView(TextView(this).apply { text = "Pixel settings"; textSize = 26f; setTextColor(pal.text) })
        p.secureStorageProblem?.let { note("Warning: $it") }
        note("API keys are stored encrypted with a key held in the Android Keystore. They never appear in logs or source code.")

        // ---- AI ----
        header("AI brain")
        val provs = listOf("openai", "anthropic", "gemini")
        spinner("Provider", listOf("OpenAI", "Anthropic Claude", "Google Gemini"), provs.indexOf(p.aiProvider)) { p.aiProvider = provs[it] }
        field("OpenAI API key (also used for OpenAI voice & speech recognition)", p.openaiKey, secret = true) { p.openaiKey = it }
        field("OpenAI model", p.openaiModel) { p.openaiModel = it.trim() }
        field("Anthropic API key", p.anthropicKey, secret = true) { p.anthropicKey = it }
        field("Claude model", p.anthropicModel) { p.anthropicModel = it.trim() }
        field("Gemini API key", p.geminiKey, secret = true) { p.geminiKey = it }
        field("Gemini model", p.geminiModel) { p.geminiModel = it.trim() }
        note("Simple commands (time, volume, timers, apps, media) are handled on the tablet and never call the AI. Smaller/cheaper models are fine.")
        field("Your name (optional)", p.userName) { p.userName = it }
        field("Extra personality notes (optional)", p.personaNote) { p.personaNote = it }

        // ---- voice ----
        header("Voice")
        field("Language tag (e.g. en-US, ko-KR, es-ES)", p.language) { if (it.isNotBlank()) p.language = it.trim() }
        val stts = listOf("android", "openai")
        spinner("Speech recognition", listOf("Android built-in (free; may use Google's servers)", "OpenAI Whisper (needs OpenAI key)"), stts.indexOf(p.sttProvider)) { p.sttProvider = stts[it] }
        val ttss = listOf("local", "openai", "elevenlabs")
        spinner("Pixel's voice", listOf("Built-in Android voice (offline, robotic)", "OpenAI neural voice", "ElevenLabs neural voice"), ttss.indexOf(p.ttsProvider)) { p.ttsProvider = ttss[it] }
        val voices = listOf("coral", "alloy", "ash", "ballad", "echo", "fable", "nova", "onyx", "sage", "shimmer", "verse")
        spinner("OpenAI voice", voices, voices.indexOf(p.openaiVoice).coerceAtLeast(0)) { p.openaiVoice = voices[it] }
        field("OpenAI speech model (gpt-4o-mini-tts supports emotion styles)", p.openaiTtsModel) { p.openaiTtsModel = it.trim() }
        field("ElevenLabs API key", p.elevenKey, secret = true) { p.elevenKey = it }
        field("ElevenLabs voice ID", p.elevenVoiceId) { p.elevenVoiceId = it.trim() }
        slider("Speaking speed", 70, 130, (p.speechRate * 100).toInt(), { "${it / 100f}x" }) { p.speechRate = it / 100f }
        toggle("Use free built-in voice for touch/shake reactions (saves API cost)", p.reactionsLocalVoice) { p.reactionsLocalVoice = it }
        toggle("Keep listening after Pixel asks me a question", p.followUp) { p.followUp = it }

        // ---- wake word / mic ----
        header("Wake word & microphone")
        note("\"Hey Pixel\" is detected on the tablet with Picovoice Porcupine. Nothing is recorded or uploaded while waiting. Create a free AccessKey and train a custom \"Hey Pixel\" keyword (Android platform, .ppn file) at console.picovoice.ai. Until you do, Pixel can use a built-in test word, or you can just tap the mic.")
        toggle("Enable hands-free wake word", p.wakeEnabled) { p.wakeEnabled = it }
        field("Picovoice AccessKey", p.picovoiceKey, secret = true) { p.picovoiceKey = it }
        wakeFileLabel = TextView(this).apply { setTextColor(pal.sub); textSize = 12f; text = wakeFileText() }
        box.addView(wakeFileLabel)
        button("Choose \"Hey Pixel\" .ppn file") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_PPN)
        }
        button("Remove custom keyword") { File(p.wakeKeywordPath).delete(); p.wakeKeywordPath = ""; wakeFileLabel.text = wakeFileText() }
        val built = listOf("COMPUTER", "JARVIS", "BUMBLEBEE", "PORCUPINE")
        spinner("Built-in test word (used when no .ppn is chosen)", built, built.indexOf(p.wakeBuiltin).coerceAtLeast(0)) { p.wakeBuiltin = built[it] }
        slider("Wake sensitivity", 10, 95, (p.wakeSensitivity * 100).toInt(), { "$it%" }) { p.wakeSensitivity = it / 100f }
        toggle("Mute microphone (wake word and listening off)", p.micMuted) { core.setMuted(it) }
        val devs = inputDevices()
        spinner("Microphone for commands (Whisper mode only)", devs.map { it.second }, devs.indexOfFirst { it.first == p.micDeviceId }.coerceAtLeast(0)) { p.micDeviceId = devs[it].first }
        note("Android's own recognizer and the wake-word engine always use the system default microphone.")

        // ---- weather ----
        header("Weather & location")
        var cityText = p.city
        field("City", p.city) { cityText = it }
        button("Find this city") {
            thread {
                try {
                    val g = core.weather.geocode(cityText)
                    runOnUiThread {
                        if (g == null) toast("Couldn't find \"$cityText\"") else {
                            p.city = g.name; p.lat = g.lat.toFloat(); p.lon = g.lon.toFloat()
                            toast("Location set: ${g.name}, ${g.country}"); core.refreshWeather()
                        }
                    }
                } catch (e: Exception) { runOnUiThread { toast(Http.friendly(e)) } }
            }
        }
        toggle("Use Celsius / km/h", p.celsius) { p.celsius = it; core.refreshWeather() }

        // ---- search ----
        header("Internet search")
        val sps = listOf("news_rss", "tavily", "brave")
        spinner("Search provider", listOf("Google News headlines (free, no key, news only)", "Tavily (full web search)", "Brave Search (full web search)"), sps.indexOf(p.searchProvider)) { p.searchProvider = sps[it] }
        field("Tavily API key", p.tavilyKey, secret = true) { p.tavilyKey = it }
        field("Brave Search API key", p.braveKey, secret = true) { p.braveKey = it }

        // ---- memory ----
        header("Memory")
        toggle("Remember conversations and facts between sessions", p.memoryEnabled) { p.memoryEnabled = it }
        slider("Conversation context (turns sent to the AI)", 0, 16, p.historyTurns, { "$it" }) { p.historyTurns = it }
        button("View / delete memories, notes, to-dos, reminders") { startActivity(Intent(this, MemoryActivity::class.java)) }

        // ---- notifications ----
        header("Notifications & companion mode")
        toggle("Daily morning briefing", p.briefingEnabled) { p.briefingEnabled = it; core.reminders.scheduleBriefing() }
        briefingBtn = button("Briefing time: ${hhmm()}") {
            TimePickerDialog(this, { _, h, m -> p.briefingHour = h; p.briefingMinute = m; briefingBtn.text = "Briefing time: ${hhmm()}"; core.reminders.scheduleBriefing() },
                p.briefingHour, p.briefingMinute, android.text.format.DateFormat.is24HourFormat(this)).show()
        }
        toggle("Include tech/AI headlines in briefing", p.briefingNews) { p.briefingNews = it }
        toggle("Notify me when rain or snow starts", p.weatherAlerts) { p.weatherAlerts = it }
        toggle("Let Pixel occasionally chat on his own (never while you're talking)", p.proactive) { p.proactive = it }
        button("Test the briefing now") { core.runBriefing() }

        // ---- display ----
        header("Display & performance")
        val themes = listOf("dark", "light", "auto")
        spinner("Theme", listOf("Dark", "Light", "Auto (dark at night)"), themes.indexOf(p.theme)) { p.theme = themes[it]; recreate() }
        slider("Screen brightness (0 = system)", 0, 100, if (p.brightness < 0) 0 else p.brightness, { if (it == 0) "system" else "$it%" }) { p.brightness = if (it == 0) -1 else it }
        slider("Animation intensity", 0, 150, (p.animIntensity * 100).toInt(), { "$it%" }) { p.animIntensity = it / 100f }
        toggle("Battery saver (15 fps face, dimmer sleep)", p.batterySaver) { p.batterySaver = it }
        slider("Fall asleep after idle (0 = never)", 0, 60, p.sleepMinutes, { if (it == 0) "never" else "$it min" }) { p.sleepMinutes = it }
        toggle("Kiosk: pin Pixel to the screen (Android asks you to confirm)", p.kiosk) { p.kiosk = it; if (!it) try { stopLockTask() } catch (_: Exception) {} }
        toggle("Keep CPU awake for the wake word when the screen is off", p.keepCpuAwake) { p.keepCpuAwake = it }

        // ---- permissions ----
        header("Permissions Pixel can use")
        note("Pixel only does what Android officially allows. These are optional extras.")
        button("Microphone / notifications") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO).plus(if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()), 2) }
        button("Calendar (read-only, for briefings)") { requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), 3) }
        button("System-wide brightness control") { startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))) }
        button(if (core.device.isAdmin()) "Lock-screen permission: granted" else "Allow \"lock the screen\" (device admin)") { core.device.requestAdmin() }
        button("Exempt Pixel from battery optimisation (recommended)") {
            if (Build.VERSION.SDK_INT >= 23 && !(getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName))
                try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) } catch (_: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            else toast("Already exempt")
        }

        // ---- privacy ----
        header("Privacy")
        note("• Wake-word audio is processed on this tablet and discarded.\n• After \"Hey Pixel\" or a tap, one command is recorded. With Android recognition it goes to whichever recognizer is installed (usually Google); with Whisper it goes to OpenAI.\n• Your text goes to the AI provider you choose; replies go to your chosen voice provider.\n• Memory, notes and reminders stay on this tablet. Nothing is sent to the app's author.")
        button("Clear conversation history") { confirm("Clear all conversation history?") { core.clearHistory(); toast("History cleared") } }
        button("Delete EVERYTHING (memory, history, settings, keys)") {
            confirm("This erases all memories, notes, reminders, settings and API keys.") { core.db.wipeAll(); p.wipeAll(); toast("All data deleted"); finish() }
        }
    }

    private fun confirm(msg: String, ok: () -> Unit) = AlertDialog.Builder(this).setMessage(msg).setPositiveButton("Yes") { _, _ -> ok() }.setNegativeButton("Cancel", null).show()

    private fun hhmm() = "%02d:%02d".format(p.briefingHour, p.briefingMinute)
    private fun wakeFileText() = if (p.wakeKeywordPath.isNotBlank() && File(p.wakeKeywordPath).exists()) "Custom keyword loaded." else "No custom keyword: using the built-in test word."

    private fun inputDevices(): List<Pair<Int, String>> {
        val l = arrayListOf(0 to "System default")
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                val type = when (d.type) { AudioDeviceInfo.TYPE_BUILTIN_MIC -> "built-in"; AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headset"; AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"; else -> "type ${d.type}" }
                l += d.id to "${d.productName} ($type)"
            }
        } catch (_: Exception) {}
        return l
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PPN && resultCode == RESULT_OK && data?.data != null) {
            try {
                val out = File(filesDir, "hey_pixel.ppn")
                contentResolver.openInputStream(data.data!!)!!.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
                p.wakeKeywordPath = out.absolutePath
                wakeFileLabel.text = wakeFileText()
                toast("Keyword installed. If it doesn't trigger, make sure it was built for Android.")
            } catch (e: Exception) { toast("Couldn't read that file.") }
        }
    }

    companion object { private const val REQ_PPN = 77 }
}

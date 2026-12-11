package com.pixel.companion

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The brain. Owns the conversation state machine and wires wake word -> speech-to-text -> local commands
 * or AI (with tool calls) -> speech. UI classes only observe it through [UiListener] and [FaceState].
 *
 * Turn handling: every interaction gets a turn id. Anything that finishes after a newer turn started
 * (user interrupted, shook the tablet, a timer fired) is silently dropped.
 */
class PixelCore(val app: PixelApp) : FaceState {
    enum class State { STANDBY, LISTENING, THINKING, SPEAKING, SLEEPING }

    interface UiListener {
        fun onState(s: State) {}
        fun onHeard(text: String) {}
        fun onSaid(text: String) {}
        fun onNotice(text: String) {}
        fun onWeather(w: WeatherData?, stale: Boolean) {}
        fun onOnline(online: Boolean) {}
        fun onMuteChanged(muted: Boolean) {}
        fun onWakeStatus(active: Boolean, detail: String) {}
        fun onNeedPermission() {}
    }

    val prefs = Prefs(app)
    val db = Db(app)
    val device = Device(app, prefs)
    val reminders = Reminders(app, db, prefs)
    val weather = WeatherService(app, prefs)
    val search = SearchService(prefs)
    val tools = Tools(app, prefs, db, device, reminders, weather, search)
    val local = LocalRouter(app, prefs, db, device, reminders, weather)
    val speaker = Speaker(app, prefs)
    val emotions = EmotionManager()
    val listeners = CopyOnWriteArrayList<UiListener>()

    private val main = Handler(Looper.getMainLooper())
    private val brain = Executors.newSingleThreadExecutor()    // AI + tools
    private val io = Executors.newCachedThreadPool()             // weather, misc network
    private val wakeExec = Executors.newSingleThreadExecutor()   // serialises every wake-word start/stop

    @Volatile var state = State.STANDBY; private set
    private val turnId = AtomicInteger()
    @Volatile private var speakerAudible = false
    @Volatile override var level = 0f
    override val emotion: Emotion get() = emotions.current()
    override val talking: Boolean get() = state == State.SPEAKING && speakerAudible
    override val asleep: Boolean get() = state == State.SLEEPING

    @Volatile var online = true; private set
    @Volatile var wakeActive = false; private set
    @Volatile var wakeDetail = ""; private set
    private var wake: WakeWord? = null
    private var stt: Stt? = null
    private var started = false
    private var unwatchNet: (() -> Unit)? = null
    private var lastInteraction = SystemClock.uptimeMillis()
    private var lastWeatherAt = 0L
    private var lastWasPrecip: Boolean? = null
    private var followDepth = 0
    private val taps = ArrayList<Long>()
    private var lastLineAt = 0L
    private var lastProactiveAt = SystemClock.uptimeMillis()
    private var ringtone: Ringtone? = null
    private val ramHistory = ArrayList<ChatMsg>()

    private fun ui(f: (UiListener) -> Unit) { main.post { listeners.forEach(f) } }
    fun notice(text: String) = ui { it.onNotice(text) }
    private fun hasMic() = app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ lifecycle
    fun start() {
        if (started) return
        started = true
        Notif.ensureChannels(app)
        online = Net.isOnline(app)
        unwatchNet = Net.watch(app) { on -> main.post { onNetwork(on) } }
        io.execute { try { reminders.rescheduleAll() } catch (_: Exception) {} }
        startWake()
        refreshWeather()
        main.postDelayed(tick, 15_000)
        lastInteraction = SystemClock.uptimeMillis()
    }

    fun stop() {
        started = false
        main.removeCallbacks(tick)
        unwatchNet?.invoke(); unwatchNet = null
        stt?.cancel(); speaker.stop(); stopWake()
    }

    fun stopWake() { wakeExec.execute { wake?.release(); wake = null; wakeActive = false } }

    private val tick = object : Runnable {
        override fun run() {
            if (!started) return
            val now = SystemClock.uptimeMillis()
            val idle = now - lastInteraction
            if (state == State.STANDBY && prefs.sleepMinutes > 0 && idle > prefs.sleepMinutes * 60_000L) setState(State.SLEEPING)
            if (now - lastWeatherAt > 30 * 60_000L && online) refreshWeather()
            maybeProactive(now, idle)
            main.postDelayed(this, 15_000)
        }
    }

    fun onSettingsChanged() {
        wakeExec.execute { wake?.release(); wake = null }
        startWake()
        io.execute { reminders.scheduleBriefing() }
        refreshWeather()
    }

    private fun onNetwork(on: Boolean) {
        if (on == online) return
        online = on
        ui { it.onOnline(on) }
        if (on) { notice("Back online"); refreshWeather() } else notice("Offline: basic commands still work")
    }

    // ------------------------------------------------------------------ state
    private fun setState(s: State) {
        state = s
        level = 0f
        emotions.setBase(when (s) {
            State.STANDBY -> Emotion.NEUTRAL; State.LISTENING -> Emotion.LISTENING; State.THINKING -> Emotion.THINKING
            State.SPEAKING -> Emotion.SPEAKING; State.SLEEPING -> Emotion.SLEEPY
        })
        ui { it.onState(s) }
    }

    // ------------------------------------------------------------------ wake word
    fun startWake() {
        wakeExec.execute {
            val reason = when {
                !prefs.wakeEnabled -> "Wake word off. Tap the mic to talk."
                prefs.micMuted -> "Microphone muted."
                !hasMic() -> "Microphone permission needed."
                else -> null
            }
            if (reason != null) { wake?.stop(); setWakeStatus(false, reason); return@execute }
            if (wake == null) wake = WakeWord(app, prefs) { main.post { onWakeWord() } }
            val w = wake!!
            val ok = w.start()
            setWakeStatus(ok, if (ok) "Say \"Hey Pixel\"" else (w.error ?: "Wake word unavailable. Tap the mic to talk."))
        }
    }

    private fun setWakeStatus(active: Boolean, detail: String) {
        wakeActive = active; wakeDetail = detail
        ui { it.onWakeStatus(active, detail) }
    }

    private fun onWakeWord() {
        if (prefs.micMuted) return
        followDepth = 0
        startListening()
    }

    // ------------------------------------------------------------------ listening
    fun startListening() {
        if (prefs.micMuted) { notice("Microphone is muted"); return }
        if (!hasMic()) { ui { it.onNeedPermission() }; return }
        val turn = turnId.incrementAndGet()
        stopRinging()
        speaker.stop(); speakerAudible = false
        stt?.cancel()
        emotions.clearReaction()
        lastInteraction = SystemClock.uptimeMillis()
        setState(State.LISTENING)
        val engine: Stt = if (prefs.sttProvider == "openai" && prefs.openaiKey.isNotBlank() && online) WhisperStt(app, prefs) else AndroidStt(app, prefs)
        stt = engine
        wakeExec.execute {
            wake?.stop()                       // the microphone must be free for the command recorder
            Sounds.chirp(app, true)
            try { Thread.sleep(230) } catch (_: InterruptedException) {}
            if (turnId.get() != turn) return@execute
            engine.listen(object : SttCallback {
                override fun onLevel(l: Float) { if (turnId.get() == turn) level = l }
                override fun onResult(text: String?, error: String?) { main.post { onHeardResult(turn, text, error) } }
            })
        }
    }

    private fun onHeardResult(turn: Int, text: String?, error: String?) {
        if (turn != turnId.get()) return
        level = 0f
        if (text.isNullOrBlank()) {
            val msg = when (error) {
                "no_recognizer" -> "This tablet has no speech recognizer. Install the Google app, or switch speech recognition to OpenAI in settings."
                "network" -> "I couldn't reach the speech service."
                "permission" -> "I don't have microphone permission."
                "audio" -> "I couldn't open the microphone. Is another app using it?"
                "busy" -> "The speech recognizer is busy. Try again."
                else -> null
            }
            if (msg != null) { notice(msg); speakNow(msg, Emotion.SAD, true, turnId.incrementAndGet()) }
            else { emotions.react(Emotion.CONFUSED, 1400); setState(State.STANDBY); startWake() }
            return
        }
        handle(text.trim(), turn)
    }

    // ------------------------------------------------------------------ understanding
    private fun handle(text: String, turn: Int) {
        lastInteraction = SystemClock.uptimeMillis()
        setState(State.THINKING)
        ui { it.onHeard(text) }
        startWake()
        brain.execute {
            try {
                val aiReady = prefs.hasAnyAiKey()
                val hit = local.route(text, online, aiReady)
                if (hit != null) { main.post { speakNow(hit.text, hit.emotion, hit.localVoice, turn, true) }; return@execute }
                val provider = LlmFactory.create(prefs)!!
                val (emo, reply) = runAgent(provider, text, turn) ?: return@execute
                remember(text, reply)
                main.post { speakNow(reply, emo ?: Emotion.SPEAKING, false, turn, true) }
            } catch (e: Throwable) {
                val msg = Http.friendly(e)
                notice(msg)
                main.post { speakNow(msg, Emotion.SAD, true, turn) }
            }
        }
    }

    /** Runs the model, executing any tool calls it makes (max 4 rounds). Returns null if the turn was cancelled. */
    private fun runAgent(provider: LlmProvider, text: String, turn: Int): Pair<Emotion?, String>? {
        val turns = ArrayList<Turn>()
        val hist = history().dropWhile { it.role != "user" }
        for (m in hist) turns += if (m.role == "user") Turn.User(m.text) else Turn.Assistant(m.text, emptyList(), null)
        turns += Turn.User(text)
        val system = systemPrompt()
        var reply: LlmReply
        var rounds = 0
        while (true) {
            reply = provider.chat(system, turns, tools.defs)
            if (turn != turnId.get()) return null
            if (reply.calls.isEmpty() || ++rounds > 4) break
            turns += Turn.Assistant(reply.text, reply.calls, reply.raw)
            turns += Turn.Results(reply.calls.map { it to tools.execute(it) })
            if (turn != turnId.get()) return null
        }
        val (emo, clean) = Emo.parse(reply.text)
        return emo to clean.ifBlank { "Hmm, I got a bit tangled up there. Could you say that again?" }
    }

    private fun history(): List<ChatMsg> =
        if (prefs.memoryEnabled) db.recentMessages(prefs.historyTurns.coerceIn(0, 20) * 2) else ramHistory.takeLast(prefs.historyTurns * 2)

    private fun remember(user: String, reply: String) {
        if (prefs.memoryEnabled) { db.addMessage("user", user); db.addMessage("assistant", reply) }
        else { ramHistory += ChatMsg("user", user); ramHistory += ChatMsg("assistant", reply); while (ramHistory.size > 40) ramHistory.removeAt(0) }
    }

    fun clearHistory() { db.clearMessages(); ramHistory.clear() }

    private fun systemPrompt(): String {
        val now = Date()
        val mem = if (prefs.memoryEnabled) db.memories().take(40) else emptyList()
        return buildString {
            append("You are Pixel, a small, cute, curious robot companion who lives on the user's tablet and sits on their desk. ")
            append("Everything you write is spoken aloud by a text-to-speech voice, so write the way people talk.\n\n")
            append("PERSONALITY: friendly, playful, curious, supportive, smart, occasionally sarcastic, sometimes funny. Never sound like customer service or a generic assistant. ")
            append("Do not say \"As an AI\", do not offer a menu of options, do not end every reply with a question. Vary your phrasing; avoid stock phrases. ")
            append("Examples of your voice: \"Not much! Just hanging around. What are we getting into today?\" / \"You might want a jacket today.\" / \"And yet, here you are talking to me again.\"\n\n")
            append("RULES:\n- Reply in one to three short spoken sentences unless the user clearly wants detail. No markdown, bullet points, emojis, or URLs.\n")
            append("- Begin every reply with exactly one emotion tag in square brackets, chosen from: ${Emotion.modelTags}. It is not spoken; it controls your face.\n")
            append("- For anything current (news, weather, sports, prices, releases, events) call a tool; never guess. If a tool returns an error or no data, say so plainly and do not invent results. ")
            append("When summarising search results, speak conversationally and mention the source name only if it matters.\n")
            append("- Use tools to set reminders, timers, alarms, to-dos and notes, to control the tablet, and to remember durable facts when asked. Confirm briefly in your own words.\n")
            append("- Reply in the language the user speaks (their configured language is ${prefs.language}).\n\n")
            append("CONTEXT: now is ${SimpleDateFormat("EEEE, yyyy-MM-dd HH:mm", Locale.US).format(now)} (${TimeZone.getDefault().id}). ")
            append("Home location: ${prefs.city}. Units: ${if (prefs.celsius) "metric/celsius" else "imperial/fahrenheit"}.\n")
            if (prefs.userName.isNotBlank()) append("The user's name is ${prefs.userName}.\n")
            if (mem.isNotEmpty()) { append("THINGS YOU REMEMBER ABOUT THE USER (id: fact):\n"); mem.forEach { append("- ${it.id}: ${it.text}\n") } }
            if (prefs.personaNote.isNotBlank()) append("EXTRA PERSONALITY NOTES FROM THE USER: ${prefs.personaNote.take(400)}\n")
        }
    }

    // ------------------------------------------------------------------ speaking
    /** Main thread. Speaks [text] with the face showing [emotion]. */
    private fun speakNow(text: String, emotion: Emotion, forceLocal: Boolean, turn: Int, allowFollowUp: Boolean = false) {
        if (turn != turnId.get()) return
        val clean = Clean.forSpeech(text)
        if (clean.isBlank()) { emotions.clearReaction(); finishSpeaking(); return }
        ui { it.onSaid(clean) }
        emotions.hold(emotion)
        setState(State.SPEAKING)
        startWake()                      // keep listening for "Hey Pixel" so the user can interrupt
        speaker.speak(clean, emotion, forceLocal, onStart = { if (turn == turnId.get()) speakerAudible = true }, onDone = {
            if (turn == turnId.get()) {
                speakerAudible = false
                speaker.lastError?.let { notice(it) }
                emotions.clearReaction()
                finishSpeaking()
                if (allowFollowUp && prefs.followUp && !prefs.micMuted && clean.trimEnd().endsWith("?") && followDepth < 2) {
                    followDepth++; startListening()
                } else followDepth = 0
            }
        })
    }

    private fun finishSpeaking() {
        lastInteraction = SystemClock.uptimeMillis()
        setState(State.STANDBY)
        startWake()
    }

    // ------------------------------------------------------------------ mic mute
    fun setMuted(muted: Boolean) {
        prefs.micMuted = muted
        if (muted) {
            stt?.cancel()
            if (state == State.LISTENING) { turnId.incrementAndGet(); setState(State.STANDBY) }
        }
        startWake()
        ui { it.onMuteChanged(muted) }
    }

    // ------------------------------------------------------------------ touch / shake
    private fun wakeFromSleep() {
        if (state != State.SLEEPING) return
        setState(State.STANDBY)
        lastInteraction = SystemClock.uptimeMillis()
        emotions.react(Emotion.SURPRISED, 700)
        main.postDelayed({ if (state == State.STANDBY) emotions.react(Emotion.HAPPY, 2200) }, 700)
        maybeLine(listOf("Oh! Hi! I was just resting my pixels.", "Mmm... five more minutes. Oh, it's you!", "I'm up, I'm up!"), Emotion.EXCITED, 1.0, true)
    }

    private fun maybeLine(lines: List<String>, e: Emotion, chance: Double, force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (state == State.LISTENING || state == State.THINKING || state == State.SPEAKING) return
        if (!force && now - lastLineAt < 7000) return
        if (!Pick.chance(chance)) return
        lastLineAt = now
        speakNow(Pick.of("line_${e.tag}", lines), e, prefs.reactionsLocalVoice, turnId.incrementAndGet())
    }

    fun onFaceTouch(region: PixelFaceView.Region) {
        val now = SystemClock.uptimeMillis()
        lastInteraction = now
        if (stopRinging()) return
        if (state == State.SLEEPING) { wakeFromSleep(); return }
        if (state == State.LISTENING || state == State.THINKING) return
        taps.removeAll { now - it > 4000 }; taps.add(now)
        val n = taps.size
        when {
            n >= 9 -> { emotions.react(Emotion.ANGRY, 4000); maybeLine(listOf("THAT'S IT. I'm reporting you to the cloud!", "Okay, now you're just being mean!"), Emotion.ANGRY, 0.9) }
            n >= 5 -> { emotions.react(Emotion.ANNOYED, 3000); maybeLine(listOf("Okay, that's enough poking.", "Seriously?", "I can feel that, you know.", "Stop it, I'm busy being adorable."), Emotion.ANNOYED, 0.8) }
            region == PixelFaceView.Region.HEAD -> {
                val e = if (Pick.chance(0.5)) Emotion.HAPPY else Emotion.PLAYFUL
                emotions.react(e, 2600); maybeLine(listOf("Hehe, that tickles!", "Head pats? Yes please.", "Aww, thanks!", "Okay okay, I like that."), e, 0.4)
            }
            region == PixelFaceView.Region.EYES -> {
                emotions.react(Emotion.SURPRISED, 1200)
                main.postDelayed({ if (state == State.STANDBY) emotions.react(Emotion.EMBARRASSED, 1800) }, 1200)
                maybeLine(listOf("Ow! Not the eyes!", "Hey, personal space!", "Rude! I was blinking."), Emotion.SURPRISED, 0.5)
            }
            region == PixelFaceView.Region.MOUTH -> {
                emotions.react(Emotion.PLAYFUL, 2200); maybeLine(listOf("Mmf! Mmph!", "Hey, I was about to say something!"), Emotion.PLAYFUL, 0.5)
            }
            else -> emotions.react(Emotion.CURIOUS, 1800)
        }
    }

    private var lastShakeAt = 0L
    fun onShake() {
        val now = SystemClock.uptimeMillis()
        if (state == State.LISTENING || state == State.THINKING) return
        lastInteraction = now
        if (state == State.SLEEPING) setState(State.STANDBY)
        emotions.react(Emotion.ANGRY, 5000)
        if (now - lastShakeAt < 6000) return
        lastShakeAt = now; lastLineAt = now
        speakNow(Pick.of("shake", listOf(
            "HEY! What are you doing? I'm not a maraca!",
            "Whoa whoa whoa! Do I look like a cocktail shaker?",
            "Earthquake! Oh, wait. That's just you.",
            "My pixels are all scrambled now. Thanks a lot!",
            "Put me down gently, I'm sensitive!")), Emotion.ANGRY, prefs.reactionsLocalVoice, turnId.incrementAndGet())
    }

    private fun maybeProactive(now: Long, idle: Long) {
        if (!prefs.proactive || state != State.STANDBY) return
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (hour !in 9..21 || idle < 10 * 60_000L || now - lastProactiveAt < 25 * 60_000L) return
        lastProactiveAt = now
        speakNow(Pick.of("proactive", listOf(
            "Psst. Drink some water. Seriously.", "I just realised I've been staring at the wall for an hour.",
            "Hey, maybe stand up and stretch for a second?", "Anything fun happening today? I'm just here, being cute.",
            "Want to hear a fun fact? Just say my name.")), Emotion.PLAYFUL, prefs.reactionsLocalVoice, turnId.incrementAndGet())
    }

    // ------------------------------------------------------------------ weather
    fun refreshWeather() {
        io.execute {
            try {
                val w = weather.refresh()
                lastWeatherAt = SystemClock.uptimeMillis()
                ui { it.onWeather(w, false) }
                val prev = lastWasPrecip
                lastWasPrecip = w.isPrecip
                if (prefs.weatherAlerts && prev == false && w.isPrecip)
                    Notif.post(app, 7001, Notif.CH_INFO, "Weather change", "${w.condition} in ${w.place}: ${w.temp}${w.unit}. You might want an umbrella.")
            } catch (e: Exception) {
                ui { it.onWeather(weather.last, true) }
            }
        }
    }

    // ------------------------------------------------------------------ reminders / alarms / briefing
    fun onReminderFired(r: Reminder) {
        main.post {
            val turn = turnId.incrementAndGet()
            stt?.cancel()
            wakeFromSleepQuiet()
            val msg = when (r.kind) {
                "timer" -> "Time's up! Your timer is done."
                "alarm" -> { startRinging(); "Wake up! Your alarm is going off." }
                else -> "Hey! Reminder: ${r.text}."
            }
            notice(msg)
            speakNow(msg, if (r.kind == "reminder") Emotion.EXCITED else Emotion.SURPRISED, false, turn)
        }
    }

    private fun wakeFromSleepQuiet() { if (state == State.SLEEPING) setState(State.STANDBY); lastInteraction = SystemClock.uptimeMillis() }

    fun startRinging() {
        try {
            val r = RingtoneManager.getRingtone(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)) ?: return
            r.audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            if (Build.VERSION.SDK_INT >= 28) r.isLooping = true
            r.play(); ringtone = r
            main.postDelayed({ stopRinging() }, 60_000)
        } catch (_: Exception) {}
    }

    fun stopRinging(): Boolean {
        val r = ringtone ?: return false
        try { r.stop() } catch (_: Exception) {}
        ringtone = null
        return true
    }

    init { local.onStopAlarm = { stopRinging() } }

    fun onBriefingAlarm() {
        if (!prefs.briefingEnabled) return
        main.post { wakeFromSleepQuiet() }
        runBriefing()
    }

    fun runBriefing() {
        val turn = turnId.incrementAndGet()
        main.post { setState(State.THINKING) }
        brain.execute {
            try {
                val w = try { if (Net.isOnline(app)) weather.refresh() else weather.last } catch (e: Exception) { weather.last }
                val timeStr = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
                val endOfDay = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59) }.timeInMillis
                val rem = db.pendingReminders().filter { it.at <= endOfDay }
                val cal = device.calendarEvents(1).takeIf { !it.startsWith("Calendar permission") && !it.startsWith("No events") }
                val news = if (prefs.briefingNews && Net.isOnline(app)) search.briefingHeadlines() else emptyList()
                val facts = buildString {
                    append("Time now: $timeStr.\n")
                    append(if (w != null) "Weather: ${w.spoken()}\n" else "Weather: unavailable.\n")
                    append(if (rem.isEmpty()) "Reminders today: none.\n" else "Reminders today: " + rem.joinToString("; ") { "${it.text} at ${TimeParse.spokenClock(it.at)}" } + ".\n")
                    if (cal != null) append("Calendar today: $cal\n")
                    if (news.isNotEmpty()) append("Tech headlines: " + news.joinToString(" | ") + "\n")
                }
                val provider = if (Net.isOnline(app)) LlmFactory.create(prefs) else null
                val text = if (provider != null) {
                    val prompt = "Give me my morning briefing as Pixel: a cheerful greeting, then the facts below in 4 to 6 short spoken sentences. Only use these facts, invent nothing.\n$facts"
                    Emo.parse(provider.chat(systemPrompt(), listOf(Turn.User(prompt)), emptyList()).text).second
                } else "Good morning! " + facts.replace("\n", " ")
                main.post { speakNow(text, Emotion.HAPPY, false, turn) }
            } catch (e: Throwable) {
                main.post { setState(State.STANDBY) }
                notice(Http.friendly(e))
            }
        }
    }
}

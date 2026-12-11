package com.pixel.companion

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/**
 * Pixel's voice. Neural voices (OpenAI / ElevenLabs) are synthesised sentence-by-sentence: while sentence N is
 * playing, sentence N+1 is already downloading, so speech starts after the first short sentence instead of after the
 * whole reply. If a cloud voice fails or the tablet is offline, the Android built-in voice takes over mid-reply.
 * stop() interrupts instantly, which is what makes "Hey Pixel" barge-in work.
 */
class Speaker(private val ctx: Context, private val prefs: Prefs) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val gen = AtomicInteger()

    @Volatile var speaking = false; private set
    /** Spoken-friendly description of the last cloud-voice problem, or null. */
    @Volatile var lastError: String? = null; private set

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var initStarted = false
    private val initLatch = CountDownLatch(1)
    @Volatile private var localLatch: CountDownLatch? = null
    @Volatile private var playLatch: CountDownLatch? = null
    @Volatile private var player: MediaPlayer? = null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { }

    private class Run(val id: Int, val started: AtomicBoolean = AtomicBoolean(false))

    fun speak(text: String, emotion: Emotion, forceLocal: Boolean, onStart: () -> Unit, onDone: () -> Unit) {
        val run = Run(gen.incrementAndGet())
        halt()
        lastError = null
        speaking = true
        requestFocus()
        thread(name = "pixel-tts") {
            try {
                if (!forceLocal && cloudReady()) cloudSpeak(text, emotion, run, onStart) else localSpeak(text, emotion, run, onStart)
            } catch (e: Exception) {
                lastError = "I couldn't speak that out loud."
            } finally {
                if (gen.get() == run.id) { speaking = false; abandonFocus(); main.post(onDone) }
            }
        }
    }

    fun stop() { gen.incrementAndGet(); speaking = false; halt(); abandonFocus() }

    fun shutdown() { stop(); main.post { try { tts?.shutdown() } catch (_: Exception) {}; tts = null; ttsReady = false; initStarted = false } }

    private fun halt() {
        try { player?.stop() } catch (_: Exception) {}
        playLatch?.countDown(); localLatch?.countDown()
        try { tts?.stop() } catch (_: Exception) {}
    }

    private fun fire(run: Run, onStart: () -> Unit) { if (run.started.compareAndSet(false, true)) main.post(onStart) }

    private fun cloudReady(): Boolean = Net.isOnline(ctx) && when (prefs.ttsProvider) {
        "openai" -> prefs.openaiKey.isNotBlank()
        "elevenlabs" -> prefs.elevenKey.isNotBlank() && prefs.elevenVoiceId.isNotBlank()
        else -> false
    }

    // ---------------- cloud ----------------
    private fun cloudSpeak(text: String, emotion: Emotion, run: Run, onStart: () -> Unit) {
        val chunks = Chunker.split(text)
        if (chunks.isEmpty()) return
        val q = LinkedBlockingQueue<Any>()
        val end = Any()
        val producer = thread(name = "pixel-tts-fetch") {
            try {
                for (c in chunks) { if (gen.get() != run.id) break; q.put(fetch(c, emotion)) }
                q.put(end)
            } catch (e: InterruptedException) {
            } catch (e: Exception) { q.put(e) }
        }
        var played = 0
        try {
            while (gen.get() == run.id) {
                val item = q.poll(500, TimeUnit.MILLISECONDS) ?: continue
                if (item === end) break
                if (item is File) { fire(run, onStart); play(item, run.id); item.delete(); played++ }
                else if (item is Exception) {
                    lastError = Http.friendly(item) + " I'll use my built-in voice."
                    localSpeak(chunks.drop(played).joinToString(" "), emotion, run, onStart)
                    break
                }
            }
        } finally {
            producer.interrupt()
            while (true) { val x = q.poll() ?: break; if (x is File) x.delete() }
        }
    }

    private fun fetch(text: String, emotion: Emotion): File {
        val bytes = if (prefs.ttsProvider == "elevenlabs") eleven(text, emotion) else openai(text, emotion)
        val f = File(ctx.cacheDir, "tts_${System.nanoTime()}.mp3")
        f.writeBytes(bytes)
        return f
    }

    private fun openai(text: String, emotion: Emotion): ByteArray {
        val body = JSONObject().put("model", prefs.openaiTtsModel).put("input", text).put("voice", prefs.openaiVoice)
            .put("response_format", "mp3").put("speed", prefs.speechRate.toDouble().coerceIn(0.5, 2.0))
        if (prefs.openaiTtsModel.startsWith("gpt-4o")) body.put("instructions", style(emotion))
        return Http.postJsonForBytes("https://api.openai.com/v1/audio/speech", mapOf("Authorization" to "Bearer ${prefs.openaiKey}"), body, 45_000)
    }

    private fun eleven(text: String, emotion: Emotion): ByteArray {
        val stability = when (emotion) { Emotion.EXCITED, Emotion.ANGRY, Emotion.PLAYFUL, Emotion.SURPRISED -> 0.3; Emotion.SAD, Emotion.SLEEPY -> 0.65; else -> 0.5 }
        val vs = JSONObject().put("stability", stability).put("similarity_boost", 0.75).put("speed", prefs.speechRate.toDouble().coerceIn(0.7, 1.2))
        val body = JSONObject().put("text", text).put("model_id", prefs.elevenModel).put("voice_settings", vs)
        val voice = prefs.elevenVoiceId.filter { it.isLetterOrDigit() }
        return Http.postJsonForBytes("https://api.elevenlabs.io/v1/text-to-speech/$voice?output_format=mp3_44100_64",
            mapOf("xi-api-key" to prefs.elevenKey, "Accept" to "audio/mpeg"), body, 45_000)
    }

    private fun style(e: Emotion): String {
        val base = "You are Pixel, a cute little robot friend. Speak like a real person chatting casually: natural, relaxed pace, small pauses, warm. Never sound like a customer service agent or a news reader. "
        return base + when (e) {
            Emotion.HAPPY -> "Cheerful and smiling."
            Emotion.EXCITED -> "Very excited, energetic, a little faster."
            Emotion.SAD -> "Soft, slow, a little sad."
            Emotion.ANGRY -> "Indignant and grumpy, punchy, but funny rather than scary."
            Emotion.SLEEPY -> "Sleepy and slow, maybe a yawn."
            Emotion.SURPRISED -> "Surprised, a bit breathless."
            Emotion.CONFUSED -> "Puzzled, hesitant."
            Emotion.CURIOUS -> "Curious and interested."
            Emotion.EMBARRASSED -> "Shy and sheepish, a bit quieter."
            Emotion.PLAYFUL -> "Playful and teasing with a hint of sarcasm."
            Emotion.ANNOYED -> "Dry, deadpan, mildly irritated."
            else -> "Friendly and conversational."
        }
    }

    private fun play(f: File, myGen: Int) {
        val latch = CountDownLatch(1); playLatch = latch
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            mp.setDataSource(f.absolutePath)
            mp.setOnCompletionListener { latch.countDown() }
            mp.setOnErrorListener { _, _, _ -> latch.countDown(); true }
            mp.prepare()
            if (gen.get() != myGen) return
            player = mp
            mp.start()
            latch.await(180, TimeUnit.SECONDS)
        } finally {
            player = null
            try { mp.release() } catch (_: Exception) {}
        }
    }

    // ---------------- local (Android TextToSpeech, works offline) ----------------
    private fun ensureTts(): TextToSpeech? {
        main.post {
            if (!initStarted) {
                initStarted = true
                tts = TextToSpeech(ctx.applicationContext) { status ->
                    ttsReady = status == TextToSpeech.SUCCESS
                    if (ttsReady) tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) { localLatch?.countDown() }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) { localLatch?.countDown() }
                        override fun onError(utteranceId: String?, errorCode: Int) { localLatch?.countDown() }
                        override fun onStop(utteranceId: String?, interrupted: Boolean) { localLatch?.countDown() }
                    })
                    initLatch.countDown()
                }
            }
        }
        initLatch.await(6, TimeUnit.SECONDS)
        return if (ttsReady) tts else null
    }

    private fun localSpeak(text: String, emotion: Emotion, run: Run, onStart: () -> Unit) {
        val t = ensureTts() ?: run { lastError = "This tablet has no text-to-speech engine installed."; return }
        try { t.setLanguage(Locale.forLanguageTag(prefs.language)) } catch (_: Exception) {}
        val (pitch, rate) = when (emotion) {
            Emotion.EXCITED, Emotion.SURPRISED -> 1.25f to 1.12f
            Emotion.HAPPY, Emotion.PLAYFUL -> 1.15f to 1.03f
            Emotion.SAD -> 0.9f to 0.88f
            Emotion.SLEEPY -> 0.85f to 0.8f
            Emotion.ANGRY -> 0.85f to 1.15f
            Emotion.ANNOYED -> 0.95f to 1.0f
            else -> 1.1f to 1.0f
        }
        t.setPitch(pitch); t.setSpeechRate(rate * prefs.speechRate)
        for (chunk in Chunker.split(text)) {
            if (gen.get() != run.id) return
            val latch = CountDownLatch(1); localLatch = latch
            fire(run, onStart)
            t.speak(chunk, TextToSpeech.QUEUE_FLUSH, null, "u${System.nanoTime()}")
            latch.await(60, TimeUnit.SECONDS)
        }
    }

    // ---------------- audio focus: other music ducks while Pixel talks ----------------
    @Suppress("DEPRECATION")
    private fun requestFocus() { try { audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK) } catch (_: Exception) {} }
    @Suppress("DEPRECATION")
    private fun abandonFocus() { try { audio.abandonAudioFocus(focusListener) } catch (_: Exception) {} }
}

/** A short synthesized two-note chirp (no asset files) played when Pixel wakes. */
object Sounds {
    fun chirp(ctx: Context, up: Boolean) {
        thread(name = "pixel-chirp") {
            try {
                val rate = 22050
                val notes = if (up) doubleArrayOf(740.0, 1109.0) else doubleArrayOf(1109.0, 740.0)
                val per = rate * 70 / 1000
                val pcm = ShortArray(per * notes.size)
                for ((n, f) in notes.withIndex()) for (i in 0 until per) {
                    val env = sin(PI * i / per)                       // soft fade in/out, no clicks
                    pcm[n * per + i] = (sin(2 * PI * f * i / rate) * env * 0.22 * Short.MAX_VALUE).toInt().toShort()
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(pcm.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
                track.write(pcm, 0, pcm.size)
                track.play()
                Thread.sleep(pcm.size * 1000L / rate + 80)
                track.release()
            } catch (_: Exception) {}
        }
    }
}

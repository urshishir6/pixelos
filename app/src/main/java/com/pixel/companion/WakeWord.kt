package com.pixel.companion

import ai.picovoice.porcupine.Porcupine
import ai.picovoice.porcupine.PorcupineManager
import ai.picovoice.porcupine.PorcupineManagerCallback
import android.content.Context
import java.io.File

/**
 * On-device wake-word detection using Picovoice Porcupine. All audio is processed locally and
 * discarded: nothing is recorded or uploaded while waiting for "Hey Pixel".
 *
 * Why Porcupine: it runs on old ARM devices with tiny CPU use, ships a ready Android library, and lets you
 * train a custom "Hey Pixel" keyword. openWakeWord has no maintained Android runtime, and a hand-trained
 * TFLite model would be far less reliable. Porcupine requires a (free, personal-use) AccessKey from
 * console.picovoice.ai and checks it online once at start-up.
 *
 * All methods are synchronized and are called from one single-threaded executor in [PixelCore].
 */
class WakeWord(private val ctx: Context, private val prefs: Prefs, private val onWake: () -> Unit) {
    private var mgr: PorcupineManager? = null
    private var builtWith = ""
    @Volatile var running = false; private set
    @Volatile var error: String? = null; private set

    private fun signature() = "${prefs.picovoiceKey.hashCode()}|${prefs.wakeKeywordPath}|${prefs.wakeBuiltin}|${prefs.wakeSensitivity}"

    @Synchronized fun start(): Boolean {
        if (running) return true
        error = null
        if (prefs.picovoiceKey.isBlank()) { error = "Add a Picovoice AccessKey in settings for hands-free \"Hey Pixel\"."; return false }
        return try {
            val sig = signature()
            if (mgr == null || sig != builtWith) { release(); mgr = build(); builtWith = sig }
            mgr!!.start()
            running = true
            true
        } catch (e: Exception) {
            error = "Wake word failed: ${e.message ?: e.javaClass.simpleName}"
            release()
            false
        }
    }

    private fun build(): PorcupineManager {
        val b = PorcupineManager.Builder()
        b.setAccessKey(prefs.picovoiceKey)
        val path = prefs.wakeKeywordPath
        if (path.isNotBlank() && File(path).exists()) b.setKeywordPath(path)
        else b.setKeyword(Porcupine.BuiltInKeyword.valueOf(prefs.wakeBuiltin))
        b.setSensitivity(prefs.wakeSensitivity)
        return b.build(ctx, PorcupineManagerCallback { _ -> onWake() })
    }

    @Synchronized fun stop() {
        if (!running) return
        try { mgr?.stop() } catch (_: Exception) {}
        running = false
    }

    @Synchronized fun release() {
        stop()
        try { mgr?.delete() } catch (_: Exception) {}
        mgr = null
    }
}

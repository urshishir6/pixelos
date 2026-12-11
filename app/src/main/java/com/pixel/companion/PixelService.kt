package com.pixel.companion

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Foreground service. Android only lets an app use the microphone while the screen is off or another app
 * is in front if it runs a visible foreground service of type "microphone". That is the only reason this
 * exists: it keeps the process (and the wake word) alive, and the permanent notification is Android's
 * required, honest indicator that Pixel is listening for its wake word.
 *
 * Limits worth knowing: on Android 14+ this service can only be started while Pixel is on screen (so open the
 * app once after each reboot), and aggressive OEM battery savers may still kill it unless Pixel is exempted
 * from battery optimisation (Settings > Permissions).
 */
class PixelService : Service() {
    private lateinit var core: PixelCore
    private var wl: PowerManager.WakeLock? = null
    private val listener = object : PixelCore.UiListener {
        override fun onMuteChanged(muted: Boolean) { refresh() }
        override fun onWakeStatus(active: Boolean, detail: String) { refresh() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        core = (application as PixelApp).core
        Notif.ensureChannels(this)
        try {
            val n = build()
            if (Build.VERSION.SDK_INT >= 30 && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                startForeground(Notif.ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(Notif.ID_SERVICE, n)
        } catch (e: Exception) {
            // Android refused (no mic permission yet, or started from the background). Run without the service.
            stopSelf(); return
        }
        core.listeners.add(listener)
        core.start()
        if (core.prefs.keepCpuAwake) {
            wl = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pixel:wake").apply { setReferenceCounted(false); acquire() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_MUTE -> core.setMuted(!core.prefs.micMuted)
            ACTION_QUIT -> { core.stop(); stopSelf() }
        }
        return START_STICKY
    }

    private fun build(): Notification {
        val muted = core.prefs.micMuted
        val text = when {
            muted -> "Microphone muted"
            core.wakeActive -> "Listening for \u201CHey Pixel\u201D (audio stays on this tablet)"
            else -> core.wakeDetail.ifBlank { "Ready. Tap the mic to talk." }
        }
        fun action(a: String, title: String, code: Int) = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_lock_silent_mode), title,
            PendingIntent.getService(this, code, Intent(this, PixelService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)).build()
        return Notif.builder(this, Notif.CH_SERVICE).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Pixel").setContentText(text).setOngoing(true).setContentIntent(Notif.openAppIntent(this))
            .addAction(action(ACTION_TOGGLE_MUTE, if (muted) "Unmute mic" else "Mute mic", 1))
            .addAction(action(ACTION_QUIT, "Quit", 2)).build()
    }

    private fun refresh() {
        try { (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).notify(Notif.ID_SERVICE, build()) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        core.listeners.remove(listener)
        core.stopWake()
        try { wl?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    companion object {
        const val ACTION_TOGGLE_MUTE = "com.pixel.companion.MUTE"
        const val ACTION_QUIT = "com.pixel.companion.QUIT"
    }
}

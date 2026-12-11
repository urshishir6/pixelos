package com.pixel.companion

import android.content.Context
import java.text.DateFormat
import java.util.Date

class LocalReply(val text: String, val emotion: Emotion = Emotion.NEUTRAL, val localVoice: Boolean = false)

/**
 * Handles simple commands on the tablet itself so they cost nothing, work offline and answer instantly.
 * Anything it does not recognise returns null and goes to the language model.
 */
class LocalRouter(
    private val ctx: Context, private val prefs: Prefs, private val db: Db, private val device: Device,
    private val reminders: Reminders, private val weather: WeatherService
) {
    var onStopAlarm: (() -> Boolean)? = null

    private fun norm(raw: String): String {
        var t = TimeParse.normalize(raw).replace(Regex("[\\p{Punct}&&[^:']]"), " ").replace(Regex("\\s+"), " ").trim()
        t = t.replace(Regex("^(hey|hi|ok|okay) pixel\\b"), "").replace(Regex("^pixel\\b"), "").trim()
        t = t.replace(Regex("^(please|can you|could you|would you|will you)\\s+"), "").replace(Regex("\\s+please$"), "").trim()
        return t
    }

    fun route(raw: String, online: Boolean, aiReady: Boolean): LocalReply? {
        val t = norm(raw)
        if (t.isEmpty()) return LocalReply("", Emotion.CURIOUS)

        // custom user-defined phrases
        db.customs().firstOrNull { t == it.phrase || t.contains(it.phrase) }?.let { c ->
            return if (c.reply.startsWith("open:")) device.openApp(c.reply.removePrefix("open:")).let { LocalReply(it.message, Emotion.HAPPY) } else LocalReply(c.reply, Emotion.HAPPY)
        }

        if (Regex("^(shut up|be quiet|silence|never ?mind|nevermind|cancel that|forget it|stop talking)$").matches(t)) return LocalReply("", Emotion.NEUTRAL)
        if (Regex("^(stop|dismiss|snooze|turn it off)( the)?( alarm| timer)?$").matches(t) && onStopAlarm?.invoke() == true) return LocalReply("", Emotion.NEUTRAL)

        // ---- time & date ----
        if (Regex("\\b(what('?s| is) the time|what time is it|current time|tell me the time|time now|what time)\\b").containsMatchIn(t)) {
            val now = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date()).replace('\u202f', ' ').replace('\u00a0', ' ')
            return LocalReply(Pick.of("time", listOf("It's $now.", "Right now it's $now.", "The clock says $now.")), Emotion.HAPPY)
        }
        if (Regex("\\b(what('?s| is) (the )?(today'?s )?date|what day is it|what day is today|today'?s date|what'?s today)\\b").containsMatchIn(t)) {
            val d = java.text.SimpleDateFormat("EEEE, MMMM d", java.util.Locale.getDefault()).format(Date())
            return LocalReply("It's $d.", Emotion.HAPPY)
        }

        // ---- volume / mute ----
        Regex("volume (?:to|at) (\\d{1,3})").find(t)?.let { return dev("volume_set", it.groupValues[1]) }
        Regex("set (?:the )?volume (\\d{1,3})").find(t)?.let { return dev("volume_set", it.groupValues[1]) }
        if (Regex("\\b(volume up|increase (the )?volume|raise (the )?volume|turn (it |the volume |the sound )?up|louder|turn up the volume)\\b").containsMatchIn(t)) return dev("volume_up")
        if (Regex("\\b(volume down|decrease (the )?volume|lower (the )?volume|reduce (the )?volume|turn (it |the volume |the sound )?down|quieter|softer|turn down the volume)\\b").containsMatchIn(t)) return dev("volume_down")
        if (Regex("^(unmute|un mute)( the)?( sound| volume| tablet)?$").matches(t)) return dev("unmute")
        if (Regex("^mute( the)?( sound| volume| tablet| audio)?$").matches(t)) return dev("mute")

        // ---- brightness ----
        Regex("brightness (?:to|at) (\\d{1,3})").find(t)?.let { return dev("brightness_set", it.groupValues[1]) }
        if (Regex("\\b(brightness down|lower (the )?brightness|decrease (the )?brightness|reduce (the )?brightness|dim the (screen|display)|turn (the )?(screen )?brightness down|(screen|display) (is )?too bright|make (the )?screen darker)\\b").containsMatchIn(t)) return dev("brightness_down")
        if (Regex("\\b(brightness up|raise (the )?brightness|increase (the )?brightness|brighten the (screen|display)|turn (the )?(screen )?brightness up|(screen|display) (is )?too dark|make (the )?screen brighter)\\b").containsMatchIn(t)) return dev("brightness_up")

        // ---- navigation / lock ----
        if (Regex("^(go|take me|go back) (to )?(the )?home( screen)?$|^home screen$|^go home$").matches(t)) return dev("go_home")
        if (Regex("^(lock|lock down)( the)? (screen|tablet|device)$|^turn off the screen$").matches(t)) return dev("lock_screen")

        // ---- media ----
        if (Regex("^(play|resume)( the)?( some)?( music| song| songs| playback| media)?$").matches(t)) return dev("media_play")
        if (Regex("^(pause|stop)( the)?( music| song| playback| media)?$").matches(t)) return dev("media_pause")
        if (Regex("^(next|skip)( the)?( song| track)?$|^play (the )?next( song| track)?$").matches(t)) return dev("media_next")
        if (Regex("^(previous|last|go back)( to the)?( previous| last)?( song| track)$|^previous$|^play (the )?previous( song| track)?$").matches(t)) return dev("media_previous")

        // ---- open an app ----
        Regex("^(open|launch|start|run|go to) (?:the )?(.+?)(?: app)?$").find(t)?.let { m ->
            val name = m.groupValues[2]
            if (name.split(' ').size <= 3 && name != "home" && name != "home screen") {
                val r = device.openApp(name)
                return LocalReply(r.message, if (r.ok) Emotion.HAPPY else Emotion.CONFUSED)
            }
        }

        // ---- timers / alarms / reminders ----
        if (Regex("^(cancel|stop|clear|delete) (all )?(my |the )?(timers?|alarms?)$").matches(t)) {
            val n = reminders.cancelKind("timer") + reminders.cancelKind("alarm")
            return LocalReply(if (n == 0) "You don't have any timers or alarms running." else "Done, cleared $n.", Emotion.HAPPY)
        }
        if (Regex("\\btimer\\b").containsMatchIn(t) && Regex("\\b(set|start|begin|make|create|run|for)\\b|^timer").containsMatchIn(t)) {
            TimeParse.duration(t)?.let { d ->
                reminders.add("Timer", System.currentTimeMillis() + d.ms, "timer")
                return LocalReply("Timer set for ${d.spoken}.", Emotion.HAPPY)
            }
        }
        if (Regex("\\b(alarm|wake me)\\b").containsMatchIn(t)) {
            TimeParse.clock(t)?.let { at ->
                reminders.add("Alarm", at, "alarm")
                return LocalReply("Alarm set for ${TimeParse.spokenClock(at)}.", Emotion.HAPPY)
            }
        }
        Regex("^remind me (?:to |about |that )?(.+)$").find(t)?.let { m ->
            val body = m.groupValues[1]
            val dur = Regex("\\bin ((?:\\d|an? |one|two|three|four|five|six|seven|eight|nine|ten|twenty|thirty|forty|fifteen|half).*?(?:second|minute|hour|min|hr)s?)\\b").find(body)
            var at: Long? = null; var what = body; var spoken = ""
            if (dur != null) {
                TimeParse.duration(dur.groupValues[1])?.let { d -> at = System.currentTimeMillis() + d.ms; spoken = "in ${d.spoken}"; what = body.removeRange(dur.range) }
            } else {
                TimeParse.clock(body)?.let { c ->
                    at = c; spoken = "at ${TimeParse.spokenClock(c)}"
                    what = body.replace(Regex("\\b(tomorrow )?at (\\d{1,2})(:\\d{2})? ?(am|pm|oclock)?"), "").replace(Regex("\\btomorrow\\b"), "")
                    what = what.replace(Regex("\\bat (noon|midnight)\\b"), "")
                }
            }
            val fireAt = at
            if (fireAt != null) {
                what = what.replace(Regex("\\s+"), " ").trim().ifBlank { "your reminder" }
                reminders.add(what, fireAt, "reminder")
                return LocalReply(Pick.of("remind", listOf("Got it. I'll remind you $spoken.", "Okay, I'll nudge you $spoken.", "You got it. Reminder set $spoken.")), Emotion.HAPPY)
            }
        }

        // ---- weather without the AI: only if AI is unavailable (the AI adds the personality) ----
        if (!(aiReady && online) && Regex("\\bweather|temperature|forecast|raining|rain today\\b").containsMatchIn(t)) {
            val w = weather.last ?: return LocalReply("I don't have any weather yet, and I'm offline right now.", Emotion.SAD)
            val ageMin = (System.currentTimeMillis() - w.fetchedAt) / 60000
            val age = if (ageMin < 90) "a little while ago" else "${ageMin / 60} hours ago"
            return LocalReply((if (online) "" else "I'm offline, so this is from $age. ") + w.spoken(), Emotion.NEUTRAL)
        }

        // ---- no AI available: tiny offline personality ----
        if (!(aiReady && online)) return offlineChat(t, online, aiReady)
        return null
    }

    private fun dev(action: String, value: String? = null): LocalReply {
        val r = device.perform(action, value)
        return LocalReply(r.message, if (r.ok) Emotion.HAPPY else Emotion.CONFUSED)
    }

    private fun offlineChat(t: String, online: Boolean, aiReady: Boolean): LocalReply {
        val why = when { !aiReady -> "I don't have an AI key set up yet"; !online -> "I'm offline right now"; else -> "I can't think that far right now" }
        return when {
            Regex("^(hello|hi|hey|yo|good (morning|afternoon|evening))\\b").containsMatchIn(t) ->
                LocalReply(Pick.of("hi", listOf("Hey! Good to see you.", "Hi there!", "Oh, hello! I was just staring at the wall.")), Emotion.HAPPY)
            Regex("how are you|how('?s| is) it going|what'?s up|sup\\b").containsMatchIn(t) ->
                LocalReply(Pick.of("how", listOf("Pretty good for a pile of pixels. You?", "Not much! Just hanging around. What are we getting into?")), Emotion.PLAYFUL)
            Regex("thank").containsMatchIn(t) -> LocalReply(Pick.of("thx", listOf("Anytime!", "You're welcome.", "Aw, shucks.")), Emotion.HAPPY)
            Regex("who are you|your name|what are you").containsMatchIn(t) -> LocalReply("I'm Pixel, the little robot living on your tablet.", Emotion.HAPPY)
            Regex("good night|goodnight").containsMatchIn(t) -> LocalReply("Sleep tight. I'll keep the lights low.", Emotion.SLEEPY)
            Regex("joke").containsMatchIn(t) -> LocalReply(Pick.of("joke", listOf(
                "Why did the robot go on vacation? It needed to recharge.",
                "I told my tablet a joke about batteries. It wasn't charged up about it.",
                "Why was the computer cold? It left its Windows open.")), Emotion.PLAYFUL)
            Regex("you'?re (annoying|dumb|stupid)|i hate you").containsMatchIn(t) ->
                LocalReply("And yet, here you are talking to me again.", Emotion.PLAYFUL)
            Regex("\\bi love you\\b").containsMatchIn(t) -> LocalReply("Aww. I'd blush, but my cheeks are just rendered.", Emotion.EMBARRASSED)
            else -> LocalReply("$why, but I can still do the time, timers, reminders, volume, apps and music controls.", Emotion.CONFUSED)
        }
    }
}

import com.pixel.companion.*
import java.util.Calendar

private var fails = 0
private fun check(name: String, ok: Boolean, extra: String = "") { if (!ok) { fails++; println("FAIL $name $extra") } else println("ok   $name") }

fun main() {
    // durations
    check("10 min", TimeParse.duration("set a timer for 10 minutes")?.ms == 600_000L)
    check("1h30", TimeParse.duration("timer for 1 hour 30 minutes")?.ms == 5_400_000L)
    check("words", TimeParse.duration("a timer for twenty five minutes")?.ms == 1_500_000L)
    check("an hour", TimeParse.duration("in an hour")?.ms == 3_600_000L)
    check("half hour", TimeParse.duration("half an hour")?.ms == 1_800_000L)
    check("45 sec", TimeParse.duration("45 seconds")?.ms == 45_000L)
    check("none", TimeParse.duration("what is the weather") == null)
    check("spoken", TimeParse.spokenDuration(5_400_000) == "1 hour and 30 minutes", TimeParse.spokenDuration(5_400_000))

    // clock: fixed "now" = 2026-12-09 15:00 local
    val now = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 9, 15, 0, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
    fun hm(ms: Long?): String { if (ms == null) return "null"; val c = Calendar.getInstance().apply { timeInMillis = ms }; return "${c.get(Calendar.DAY_OF_MONTH)} ${c.get(Calendar.HOUR_OF_DAY)}:${c.get(Calendar.MINUTE)}" }
    check("8 pm", hm(TimeParse.clock("remind me to study at 8 PM", now)) == "9 20:0", hm(TimeParse.clock("remind me to study at 8 PM", now)))
    check("8 p.m.", hm(TimeParse.clock("at 8 p.m.", now)) == "9 20:0", hm(TimeParse.clock("at 8 p.m.", now)))
    check("7:30 am next day", hm(TimeParse.clock("at 7:30 am", now)) == "10 7:30", hm(TimeParse.clock("at 7:30 am", now)))
    check("at 8 ambiguous -> 8pm today", hm(TimeParse.clock("at 8", now)) == "9 20:0", hm(TimeParse.clock("at 8", now)))
    check("at 4 ambiguous -> 4pm today", hm(TimeParse.clock("at 4", now)) == "9 16:0", hm(TimeParse.clock("at 4", now)))
    check("tomorrow at 7", hm(TimeParse.clock("tomorrow at 7", now)) == "10 7:0", hm(TimeParse.clock("tomorrow at 7", now)))
    check("20:15", hm(TimeParse.clock("at 20:15", now)) == "9 20:15", hm(TimeParse.clock("at 20:15", now)))
    check("noon", hm(TimeParse.clock("at noon", now)) == "10 12:0", hm(TimeParse.clock("at noon", now)))
    check("12 am", hm(TimeParse.clock("at 12 am", now)) == "10 0:0", hm(TimeParse.clock("at 12 am", now)))
    check("no clock", TimeParse.clock("remind me later", now) == null)
    check("spokenClock", TimeParse.spokenClock(now) == "3 PM", TimeParse.spokenClock(now))

    // emotion tags
    val (e1, t1) = Emo.parse("[excited] Wow, that's great! [happy]")
    check("emo lead", e1 == Emotion.EXCITED && t1 == "Wow, that's great!", "$e1 '$t1'")
    val (e2, t2) = Emo.parse("No tag here [link]")
    check("emo none", e2 == null && t2 == "No tag here [link]", "$e2 '$t2'")

    // cleaning
    check("clean", Clean.forSpeech("**Hi** there! See https://x.com/a for `more` \uD83D\uDE00") == "Hi there! See for more", "'" + Clean.forSpeech("**Hi** there! See https://x.com/a for `more` \uD83D\uDE00") + "'")

    // chunker
    val ch = Chunker.split("Hello there. This is a second sentence. And a third one! Is it done? Yes.")
    check("chunk first alone", ch[0] == "Hello there." && ch.size == 2, ch.toString())
    check("chunk empty", Chunker.split("  ").isEmpty())

    // faces: every emotion has a face; interpolation converges
    val f = Face(); Emotion.values().forEach { Faces.of(it) }
    repeat(60) { f.lerpTo(Faces.of(Emotion.ANGRY), 0.2f, Faces.of(Emotion.ANGRY).color) }
    check("lerp", Math.abs(f.slant - 0.7f) < 0.01f && f.color == Faces.of(Emotion.ANGRY).color)
    check("14 emotions + neutral", Emotion.values().size == 15)
    println(if (fails == 0) "ALL PASSED" else "$fails FAILED")
}

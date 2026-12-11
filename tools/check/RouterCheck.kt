import com.pixel.companion.*

// Fakes: instances are created with Unsafe (no constructor), so no Android runtime is needed.
class FakeDevice : Device(null as android.content.Context, null as Prefs) {
    var last = ""
    override fun perform(action: String, value: String?): Result { last = "perform:$action:${value ?: ""}"; return Result(true, "ok-$action") }
    override fun openApp(name: String): Result { last = "open:$name"; return Result(true, "Opening $name.") }
}
class FakeReminders : Reminders(null as android.content.Context, null as Db, null as Prefs) {
    var last = ""
    override fun add(text: String, at: Long, kind: String): Long { last = "add:$kind:$text:${(at - System.currentTimeMillis()) / 60000}min"; return 1 }
    override fun cancelKind(kind: String): Int { last = "cancel:$kind"; return 1 }
}
class FakeDb : Db(null as android.content.Context) { override fun customs(): List<CustomCmd> = listOf(CustomCmd(1, "good night", "Sleep tight!")) }

@Suppress("UNCHECKED_CAST")
fun <T> alloc(c: Class<T>): T {
    val f = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe"); f.isAccessible = true
    return (f.get(null) as sun.misc.Unsafe).allocateInstance(c) as T
}

private var fails = 0
fun main() {
    val dev = alloc(FakeDevice::class.java); val rem = alloc(FakeReminders::class.java); val db = alloc(FakeDb::class.java)
    val router = LocalRouter(alloc(android.content.ContextWrapper::class.java), alloc(Prefs::class.java), db, dev, rem, alloc(WeatherService::class.java))

    fun expectDev(phrase: String, want: String) {
        dev.last = ""; val r = router.route(phrase, true, true)
        val ok = r != null && dev.last == want
        if (!ok) { fails++; println("FAIL '$phrase' -> dev='${dev.last}' reply=${r?.text} (wanted $want)") } else println("ok   '$phrase' -> $want")
    }
    fun expectRem(phrase: String, want: String) {
        rem.last = ""; val r = router.route(phrase, true, true)
        val ok = r != null && rem.last == want
        if (!ok) { fails++; println("FAIL '$phrase' -> rem='${rem.last}' reply=${r?.text} (wanted $want)") } else println("ok   '$phrase' -> $want  | \"${r?.text}\"")
    }
    fun expectAi(phrase: String) {
        val r = router.route(phrase, true, true)
        if (r != null) { fails++; println("FAIL '$phrase' should go to AI but got '${r.text}'") } else println("ok   '$phrase' -> AI")
    }
    fun expectText(phrase: String, contains: String, online: Boolean = true, ai: Boolean = true) {
        val r = router.route(phrase, online, ai)
        if (r == null || !r.text.contains(contains, true)) { fails++; println("FAIL '$phrase' -> '${r?.text}' (wanted '$contains')") } else println("ok   '$phrase' -> \"${r.text}\"")
    }

    expectDev("Pixel, increase volume.", "perform:volume_up:")
    expectDev("Hey Pixel, turn the volume down", "perform:volume_down:")
    expectDev("can you turn it up please", "perform:volume_up:")
    expectDev("set volume to 40 percent", "perform:volume_set:40")
    expectDev("Pixel, mute.", "perform:mute:")
    expectDev("unmute", "perform:unmute:")
    expectDev("Pixel, open YouTube.", "open:youtube")
    expectDev("open Chrome", "open:chrome")
    expectDev("launch the spotify app", "open:spotify")
    expectDev("Pixel, go home.", "perform:go_home:")
    expectDev("lock the screen", "perform:lock_screen:")
    expectDev("Pixel, turn the screen brightness down.", "perform:brightness_down:")
    expectDev("brightness to 30", "perform:brightness_set:30")
    expectDev("Pixel, play music.", "perform:media_play:")
    expectDev("pause", "perform:media_pause:")
    expectDev("Pixel, next song.", "perform:media_next:")
    expectDev("Pixel, previous song.", "perform:media_previous:")
    expectDev("skip", "perform:media_next:")

    expectRem("set a timer for 10 minutes", "add:timer:Timer:10min")
    expectRem("Hey Pixel, set a timer for twenty five minutes", "add:timer:Timer:25min")
    expectRem("timer 1 hour 30 minutes", "add:timer:Timer:90min")
    expectRem("remind me to stretch in 15 minutes", "add:reminder:stretch:15min")
    expectRem("cancel the timer", "cancel:alarm")  // last call wins (timer then alarm)

    expectText("what time is it", "M")   // any reply containing the AM/PM time
    expectText("what's the date", "It's")
    expectText("good night", "Sleep tight")           // custom command
    expectText("hello", "", online = false, ai = false)
    expectText("what's the weather", "weather", online = false, ai = false)
    expectText("explain quantum computing", "I can still do", online = false, ai = false)

    // must reach the AI when it is available
    expectAi("what's the weather like today")
    expectAi("what's the latest AI news")
    expectAi("tell me a joke")
    expectAi("how do I reverse a linked list in python")
    expectAi("open source software is great, tell me why")

    // reminder with clock time goes local and says the time
    val r = router.route("remind me to study at 8 PM", true, true)
    val ok = r != null && r.text.contains("8 PM") && rem.last.startsWith("add:reminder:study")
    if (!ok) { fails++; println("FAIL remind clock -> ${r?.text} / ${rem.last}") } else println("ok   'remind me to study at 8 PM' -> \"${r!!.text}\" (${rem.last})")

    println(if (fails == 0) "ROUTER: ALL PASSED" else "ROUTER: $fails FAILED")
}

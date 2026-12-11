package com.pixel.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The tools the model may call. Everything is an explicit, allowlisted function: the model
 * supplies arguments, this code decides what actually happens.
 */
class Tools(
    private val ctx: Context, private val prefs: Prefs, private val db: Db, private val device: Device,
    private val reminders: Reminders, private val weather: WeatherService, private val search: SearchService
) {
    private class P(val name: String, val type: String, val desc: String, val req: Boolean = true, val enum: List<String>? = null)

    private fun def(name: String, desc: String, vararg ps: P): ToolDef {
        val props = JSONObject(); val req = JSONArray()
        for (p in ps) {
            props.put(p.name, JSONObject().put("type", p.type).put("description", p.desc).also { o -> p.enum?.let { e -> o.put("enum", JSONArray(e)) } })
            if (p.req) req.put(p.name)
        }
        return ToolDef(name, desc, JSONObject().put("type", "object").put("properties", props).put("required", req))
    }

    val defs: List<ToolDef> by lazy {
        listOf(
            def("get_weather", "Current weather and 5-day forecast. Omit location for the user's home location.",
                P("location", "string", "City name, optional", req = false)),
            def("web_search", "Search the internet for current information, news, sports, product releases, or facts you are unsure about.",
                P("query", "string", "Search query"),
                P("type", "string", "news for recent events/headlines, web for general facts", req = false, enum = listOf("news", "web"))),
            def("set_reminder", "Schedule a spoken reminder at a specific local date and time.",
                P("text", "string", "What to remind the user about"),
                P("when", "string", "Local date-time in ISO form YYYY-MM-DDTHH:MM (24h). Compute it from the current time given in the system prompt.")),
            def("set_timer", "Start a countdown timer.", P("seconds", "integer", "Duration in seconds"), P("label", "string", "Optional label", req = false)),
            def("set_alarm", "Set a ringing alarm at a local date and time.",
                P("when", "string", "Local date-time YYYY-MM-DDTHH:MM (24h)"), P("label", "string", "Optional label", req = false)),
            def("list_reminders", "List pending reminders, timers and alarms."),
            def("cancel_reminder", "Cancel a pending reminder/timer/alarm by id.", P("id", "integer", "Id from list_reminders")),
            def("add_todo", "Add an item to the to-do list.", P("text", "string", "The task")),
            def("list_todos", "List open to-do items."),
            def("complete_todo", "Mark a to-do item as done.", P("id", "integer", "Id from list_todos")),
            def("add_note", "Save a free-form note.", P("text", "string", "Note text")),
            def("list_notes", "List saved notes."),
            def("remember", "Save a lasting fact or preference about the user. Only when they ask you to remember something or clearly state a durable preference. Never store secrets.",
                P("fact", "string", "A short factual statement")),
            def("forget", "Delete a saved memory by id (ids appear in the memory list in the system prompt).", P("id", "integer", "Memory id")),
            def("device_control", "Control the tablet. Allowed actions: ${device.actions.joinToString()}.",
                P("action", "string", "Action name", enum = device.actions),
                P("value", "string", "Percent for *_set, app name for open_app", req = false)),
            def("get_calendar_events", "Read upcoming calendar events.", P("days_ahead", "integer", "How many days ahead (1-14)", req = false))
        )
    }

    fun execute(call: ToolCall): String = try { run(call.name, call.args) } catch (e: Exception) {
        JSONObject().put("error", Http.friendly(e)).toString()
    }

    private fun ok(vararg kv: Pair<String, Any?>): String = JSONObject().also { o -> kv.forEach { o.put(it.first, it.second) } }.toString()
    private fun err(m: String): String = JSONObject().put("error", m).toString()

    private fun parseIso(s: String?): Long? = try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US).apply { isLenient = false }.parse((s ?: "").trim().take(16))?.time
    } catch (e: Exception) { null }

    private fun run(name: String, a: JSONObject): String = when (name) {
        "get_weather" -> {
            val loc = a.optString("location").trim()
            val w = if (loc.isEmpty() || loc.equals(prefs.city, true)) weather.refresh() else weather.forPlace(loc)
            w.toJson().toString()
        }
        "web_search" -> search.search(a.optString("query"), a.optString("type", "news") == "news")
        "set_reminder" -> schedule(a.optString("text"), parseIso(a.optString("when")), "reminder")
        "set_alarm" -> schedule(a.optString("label").ifBlank { "Alarm" }, parseIso(a.optString("when")), "alarm")
        "set_timer" -> {
            val s = a.optLong("seconds", 0)
            if (s <= 0) err("seconds must be positive") else {
                val at = System.currentTimeMillis() + s * 1000
                val id = reminders.add(a.optString("label").ifBlank { "Timer" }, at, "timer")
                ok("ok" to true, "id" to id, "ends_in" to TimeParse.spokenDuration(s * 1000))
            }
        }
        "list_reminders" -> JSONArray().also { arr -> db.pendingReminders().forEach {
            arr.put(JSONObject().put("id", it.id).put("kind", it.kind).put("text", it.text).put("at", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(it.at)))) } }.toString()
        "cancel_reminder" -> { reminders.cancel(a.optLong("id", -1)); ok("ok" to true) }
        "add_todo" -> ok("ok" to true, "id" to db.addTodo(a.optString("text")))
        "list_todos" -> JSONArray().also { arr -> db.todos().forEach { arr.put(JSONObject().put("id", it.id).put("text", it.text)) } }.toString()
        "complete_todo" -> { db.completeTodo(a.optLong("id", -1)); ok("ok" to true) }
        "add_note" -> ok("ok" to true, "id" to db.addNote(a.optString("text")))
        "list_notes" -> JSONArray().also { arr -> db.notes().take(15).forEach { arr.put(JSONObject().put("id", it.id).put("text", it.text)) } }.toString()
        "remember" -> if (!prefs.memoryEnabled) err("Memory is turned off in settings.") else {
            val f = a.optString("fact").trim()
            if (f.length < 3) err("fact too short") else ok("ok" to true, "id" to db.addMemory(f.take(300)))
        }
        "forget" -> { db.deleteMemory(a.optLong("id", -1)); ok("ok" to true) }
        "device_control" -> device.perform(a.optString("action"), a.optString("value").ifBlank { null }).let { ok("ok" to it.ok, "message" to it.message) }
        "get_calendar_events" -> device.calendarEvents(a.optInt("days_ahead", 2))
        else -> err("Unknown tool $name")
    }

    private fun schedule(text: String, at: Long?, kind: String): String {
        if (text.isBlank()) return err("missing text")
        if (at == null) return err("could not parse the time; use YYYY-MM-DDTHH:MM")
        if (at <= System.currentTimeMillis() + 3000) return err("that time is in the past")
        val id = reminders.add(text.trim(), at, kind)
        return ok("ok" to true, "id" to id, "scheduled_for" to SimpleDateFormat("EEE d MMM HH:mm", Locale.US).format(Date(at)))
    }
}

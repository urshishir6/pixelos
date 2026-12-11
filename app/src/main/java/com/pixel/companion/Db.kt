package com.pixel.companion

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

data class Memory(val id: Long, val text: String, val ts: Long)
data class ChatMsg(val role: String, val text: String)
data class Reminder(val id: Long, val text: String, val at: Long, val kind: String, val done: Boolean)
data class Todo(val id: Long, val text: String, val done: Boolean)
data class Note(val id: Long, val text: String, val ts: Long)
data class CustomCmd(val id: Long, val phrase: String, val reply: String)

/** Plain SQLite (no Room/kapt): smaller, faster to build, and fine for this data volume. */
open class Db(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "pixel.db", null, 1) {
    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE memories(id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT NOT NULL, ts INTEGER)")
        d.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT, role TEXT, text TEXT, ts INTEGER)")
        d.execSQL("CREATE TABLE reminders(id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT, at INTEGER, kind TEXT, done INTEGER DEFAULT 0)")
        d.execSQL("CREATE TABLE notes(id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT, ts INTEGER)")
        d.execSQL("CREATE TABLE todos(id INTEGER PRIMARY KEY AUTOINCREMENT, text TEXT, done INTEGER DEFAULT 0, ts INTEGER)")
        d.execSQL("CREATE TABLE custom(id INTEGER PRIMARY KEY AUTOINCREMENT, phrase TEXT, reply TEXT)")
    }
    override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {}

    // ---- memories ----
    fun addMemory(text: String): Long {
        val t = text.trim(); if (t.isEmpty()) return -1
        readableDatabase.rawQuery("SELECT id FROM memories WHERE lower(text)=lower(?)", arrayOf(t)).use { if (it.moveToFirst()) return it.getLong(0) }
        return writableDatabase.insert("memories", null, ContentValues().apply { put("text", t); put("ts", System.currentTimeMillis()) })
    }
    fun memories(): List<Memory> = readableDatabase.rawQuery("SELECT id,text,ts FROM memories ORDER BY id DESC", null).use { c ->
        val l = ArrayList<Memory>(); while (c.moveToNext()) l += Memory(c.getLong(0), c.getString(1), c.getLong(2)); l }
    fun deleteMemory(id: Long) { writableDatabase.delete("memories", "id=?", arrayOf(id.toString())) }
    fun clearMemories() { writableDatabase.delete("memories", null, null) }

    // ---- conversation history ----
    fun addMessage(role: String, text: String) {
        writableDatabase.insert("messages", null, ContentValues().apply { put("role", role); put("text", text); put("ts", System.currentTimeMillis()) })
        writableDatabase.execSQL("DELETE FROM messages WHERE id NOT IN (SELECT id FROM messages ORDER BY id DESC LIMIT 200)")
    }
    fun recentMessages(n: Int): List<ChatMsg> = readableDatabase.rawQuery(
        "SELECT role,text FROM messages ORDER BY id DESC LIMIT ?", arrayOf(n.toString())).use { c ->
        val l = ArrayList<ChatMsg>(); while (c.moveToNext()) l += ChatMsg(c.getString(0), c.getString(1)); l.reversed() }
    fun clearMessages() { writableDatabase.delete("messages", null, null) }

    // ---- reminders / timers / alarms ----
    fun addReminder(text: String, at: Long, kind: String): Long =
        writableDatabase.insert("reminders", null, ContentValues().apply { put("text", text); put("at", at); put("kind", kind); put("done", 0) })
    fun reminder(id: Long): Reminder? = readableDatabase.rawQuery("SELECT id,text,at,kind,done FROM reminders WHERE id=?", arrayOf(id.toString())).use {
        if (it.moveToFirst()) Reminder(it.getLong(0), it.getString(1), it.getLong(2), it.getString(3), it.getInt(4) == 1) else null }
    fun pendingReminders(): List<Reminder> = readableDatabase.rawQuery(
        "SELECT id,text,at,kind,done FROM reminders WHERE done=0 ORDER BY at", null).use { c ->
        val l = ArrayList<Reminder>(); while (c.moveToNext()) l += Reminder(c.getLong(0), c.getString(1), c.getLong(2), c.getString(3), false); l }
    fun markReminderDone(id: Long) { writableDatabase.execSQL("UPDATE reminders SET done=1 WHERE id=?", arrayOf<Any>(id)) }
    fun deleteReminder(id: Long) { writableDatabase.delete("reminders", "id=?", arrayOf(id.toString())) }

    // ---- notes / todos ----
    fun addNote(text: String): Long = writableDatabase.insert("notes", null, ContentValues().apply { put("text", text.trim()); put("ts", System.currentTimeMillis()) })
    fun notes(): List<Note> = readableDatabase.rawQuery("SELECT id,text,ts FROM notes ORDER BY id DESC", null).use { c ->
        val l = ArrayList<Note>(); while (c.moveToNext()) l += Note(c.getLong(0), c.getString(1), c.getLong(2)); l }
    fun deleteNote(id: Long) { writableDatabase.delete("notes", "id=?", arrayOf(id.toString())) }

    fun addTodo(text: String): Long = writableDatabase.insert("todos", null, ContentValues().apply { put("text", text.trim()); put("done", 0); put("ts", System.currentTimeMillis()) })
    fun todos(includeDone: Boolean = false): List<Todo> = readableDatabase.rawQuery(
        "SELECT id,text,done FROM todos ${if (includeDone) "" else "WHERE done=0"} ORDER BY id", null).use { c ->
        val l = ArrayList<Todo>(); while (c.moveToNext()) l += Todo(c.getLong(0), c.getString(1), c.getInt(2) == 1); l }
    fun completeTodo(id: Long) { writableDatabase.execSQL("UPDATE todos SET done=1 WHERE id=?", arrayOf<Any>(id)) }
    fun deleteTodo(id: Long) { writableDatabase.delete("todos", "id=?", arrayOf(id.toString())) }

    // ---- custom commands ----
    fun addCustom(phrase: String, reply: String): Long = writableDatabase.insert("custom", null, ContentValues().apply { put("phrase", phrase.lowercase().trim()); put("reply", reply.trim()) })
    open fun customs(): List<CustomCmd> = readableDatabase.rawQuery("SELECT id,phrase,reply FROM custom", null).use { c ->
        val l = ArrayList<CustomCmd>(); while (c.moveToNext()) l += CustomCmd(c.getLong(0), c.getString(1), c.getString(2)); l }
    fun deleteCustom(id: Long) { writableDatabase.delete("custom", "id=?", arrayOf(id.toString())) }

    fun wipeAll() {
        for (t in listOf("memories", "messages", "reminders", "notes", "todos", "custom")) writableDatabase.delete(t, null, null)
    }

    /** Everything the user stored, as JSON (API keys are never included). */
    fun exportJson(): String {
        val o = JSONObject()
        o.put("memories", JSONArray().also { a -> memories().forEach { a.put(JSONObject().put("id", it.id).put("text", it.text).put("ts", it.ts)) } })
        o.put("notes", JSONArray().also { a -> notes().forEach { a.put(JSONObject().put("id", it.id).put("text", it.text).put("ts", it.ts)) } })
        o.put("todos", JSONArray().also { a -> todos(true).forEach { a.put(JSONObject().put("id", it.id).put("text", it.text).put("done", it.done)) } })
        o.put("reminders", JSONArray().also { a -> pendingReminders().forEach { a.put(JSONObject().put("id", it.id).put("text", it.text).put("at", it.at).put("kind", it.kind)) } })
        o.put("custom_commands", JSONArray().also { a -> customs().forEach { a.put(JSONObject().put("phrase", it.phrase).put("reply", it.reply)) } })
        return o.toString(2)
    }
}

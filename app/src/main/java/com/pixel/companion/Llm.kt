package com.pixel.companion

import org.json.JSONArray
import org.json.JSONObject

data class ToolDef(val name: String, val description: String, val params: JSONObject)
data class ToolCall(val id: String, val name: String, val args: JSONObject)

/** Provider-neutral conversation turns. Each provider converts these to its own wire format. */
sealed class Turn {
    data class User(val text: String) : Turn()
    data class Assistant(val text: String, val calls: List<ToolCall>, val raw: JSONObject?) : Turn()
    data class Results(val items: List<Pair<ToolCall, String>>) : Turn()
}

data class LlmReply(val text: String, val calls: List<ToolCall>, val raw: JSONObject?)

interface LlmProvider {
    val name: String
    fun chat(system: String, turns: List<Turn>, tools: List<ToolDef>): LlmReply
}

private fun args(s: String?): JSONObject = try { JSONObject(if (s.isNullOrBlank()) "{}" else s) } catch (e: Exception) { JSONObject() }

private fun arrOf(items: List<JSONObject>): JSONArray { val a = JSONArray(); items.forEach { a.put(it) }; return a }

class OpenAiProvider(private val key: String, private val model: String) : LlmProvider {
    override val name = "OpenAI"

    override fun chat(system: String, turns: List<Turn>, tools: List<ToolDef>): LlmReply {
        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        for (t in turns) when (t) {
            is Turn.User -> msgs.put(JSONObject().put("role", "user").put("content", t.text))
            is Turn.Assistant -> msgs.put(t.raw ?: JSONObject().put("role", "assistant").put("content", t.text))
            is Turn.Results -> for ((c, r) in t.items) msgs.put(JSONObject().put("role", "tool").put("tool_call_id", c.id).put("content", r))
        }
        val body = JSONObject().put("model", model).put("messages", msgs).put("max_completion_tokens", 700)
        if (tools.isNotEmpty()) body.put("tools", arrOf(tools.map {
            JSONObject().put("type", "function").put("function", JSONObject().put("name", it.name).put("description", it.description).put("parameters", it.params))
        }))
        val resp = Http.postJson("https://api.openai.com/v1/chat/completions", mapOf("Authorization" to "Bearer $key"), body)
        val msg = resp.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val text = if (msg.isNull("content")) "" else msg.optString("content", "")
        val tc = msg.optJSONArray("tool_calls")
        val calls = ArrayList<ToolCall>()
        if (tc != null) for (i in 0 until tc.length()) {
            val o = tc.getJSONObject(i); val f = o.getJSONObject("function")
            calls += ToolCall(o.optString("id", "call_$i"), f.getString("name"), args(f.optString("arguments", "{}")))
        }
        val raw = JSONObject().put("role", "assistant").put("content", if (text.isEmpty()) JSONObject.NULL else text)
        if (tc != null) raw.put("tool_calls", tc)
        return LlmReply(text, calls, raw)
    }
}

class AnthropicProvider(private val key: String, private val model: String) : LlmProvider {
    override val name = "Claude"

    override fun chat(system: String, turns: List<Turn>, tools: List<ToolDef>): LlmReply {
        val msgs = JSONArray()
        for (t in turns) when (t) {
            is Turn.User -> msgs.put(JSONObject().put("role", "user").put("content", t.text))
            is Turn.Assistant -> msgs.put(JSONObject().put("role", "assistant")
                .put("content", t.raw?.optJSONArray("content") ?: JSONArray().put(JSONObject().put("type", "text").put("text", t.text.ifEmpty { "..." }))))
            is Turn.Results -> msgs.put(JSONObject().put("role", "user").put("content", arrOf(t.items.map { (c, r) ->
                JSONObject().put("type", "tool_result").put("tool_use_id", c.id).put("content", r) })))
        }
        val body = JSONObject().put("model", model).put("max_tokens", 700).put("system", system).put("messages", msgs)
        if (tools.isNotEmpty()) body.put("tools", arrOf(tools.map {
            JSONObject().put("name", it.name).put("description", it.description).put("input_schema", it.params) }))
        val resp = Http.postJson("https://api.anthropic.com/v1/messages",
            mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01"), body)
        val content = resp.getJSONArray("content")
        val sb = StringBuilder(); val calls = ArrayList<ToolCall>()
        for (i in 0 until content.length()) {
            val b = content.getJSONObject(i)
            when (b.optString("type")) {
                "text" -> sb.append(b.optString("text"))
                "tool_use" -> calls += ToolCall(b.getString("id"), b.getString("name"), b.optJSONObject("input") ?: JSONObject())
            }
        }
        return LlmReply(sb.toString(), calls, JSONObject().put("content", content))
    }
}

class GeminiProvider(private val key: String, private val model: String) : LlmProvider {
    override val name = "Gemini"

    override fun chat(system: String, turns: List<Turn>, tools: List<ToolDef>): LlmReply {
        val contents = JSONArray()
        for (t in turns) when (t) {
            is Turn.User -> contents.put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", t.text))))
            // Gemini returns opaque "thought signatures" inside function-call parts; sending the original content back untouched is required.
            is Turn.Assistant -> contents.put(t.raw ?: JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", t.text))))
            is Turn.Results -> contents.put(JSONObject().put("role", "user").put("parts", arrOf(t.items.map { (c, r) ->
                JSONObject().put("functionResponse", JSONObject().put("name", c.name).put("response", JSONObject().put("result", r))) })))
        }
        val body = JSONObject().put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents).put("generationConfig", JSONObject().put("maxOutputTokens", 1500))
        if (tools.isNotEmpty()) body.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", arrOf(tools.map {
            JSONObject().put("name", it.name).put("description", it.description).put("parameters", it.params) }))))
        val resp = Http.postJson("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent",
            mapOf("x-goog-api-key" to key), body)
        val cand = resp.optJSONArray("candidates")?.optJSONObject(0)
            ?: throw java.io.IOException("Gemini returned no answer (it may have been blocked).")
        val content = cand.optJSONObject("content") ?: JSONObject().put("role", "model").put("parts", JSONArray())
        if (!content.has("role")) content.put("role", "model")
        val parts = content.optJSONArray("parts") ?: JSONArray()
        val sb = StringBuilder(); val calls = ArrayList<ToolCall>()
        for (i in 0 until parts.length()) {
            val p = parts.getJSONObject(i)
            if (p.has("text") && !p.optBoolean("thought", false)) sb.append(p.optString("text"))
            p.optJSONObject("functionCall")?.let { calls += ToolCall("call_$i", it.getString("name"), it.optJSONObject("args") ?: JSONObject()) }
        }
        return LlmReply(sb.toString(), calls, content)
    }
}

object LlmFactory {
    /** Returns null when the active provider has no API key. */
    fun create(p: Prefs): LlmProvider? {
        val key = p.activeKey(); if (key.isBlank()) return null
        val model = p.activeModel().ifBlank { "" }
        return when (p.aiProvider) {
            "anthropic" -> AnthropicProvider(key, model.ifBlank { "claude-haiku-5-5" })
            "gemini" -> GeminiProvider(key, model.ifBlank { "gemini-2.5-flash" })
            else -> OpenAiProvider(key, model.ifBlank { "gpt-4o-mini" })
        }
    }
}

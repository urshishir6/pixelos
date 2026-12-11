package com.pixel.companion

import android.util.Xml
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/**
 * Internet access for Pixel. Three back ends:
 *  - news_rss (default, free, no key): Google News RSS. Headlines only; cannot do general web search.
 *  - tavily: web + news search with a summary answer (needs a Tavily API key).
 *  - brave:  web + news search (needs a Brave Search API key).
 * Output is compact text meant to be fed to the language model, which summarises it conversationally.
 */
class SearchService(private val prefs: Prefs) {

    fun search(query: String, news: Boolean): String {
        val q = query.trim()
        if (q.isEmpty()) return "Empty query."
        return when (prefs.searchProvider) {
            "tavily" -> if (prefs.tavilyKey.isNotBlank()) tavily(q, news) else rssWithNote(q, "Tavily key missing")
            "brave" -> if (prefs.braveKey.isNotBlank()) brave(q, news) else rssWithNote(q, "Brave key missing")
            else -> rssWithNote(q, null)
        }
    }

    private fun rssWithNote(q: String, reason: String?): String {
        val items = googleNews(q)
        val note = "NOTE: no web-search API key is configured${if (reason != null) " ($reason)" else ""}, so these are news headlines only, " +
            "not full web results. Tell the user if the headlines don't answer the question."
        if (items.isEmpty()) return "No results found for \"$q\". $note"
        return "Source: Google News headlines.\n$note\n" + items.mapIndexed { i, it -> "${i + 1}. $it" }.joinToString("\n")
    }

    private fun googleNews(q: String): List<String> {
        val lang = prefs.language.substringBefore('-')
        val region = prefs.language.substringAfter('-', "US").uppercase()
        fun url(query: String) = "https://news.google.com/rss/search?q=${Http.enc(query)}&hl=$lang-$region&gl=$region&ceid=$region:$lang"
        var items = parseRss(Http.getText(url("$q when:3d")))
        if (items.size < 2) items = parseRss(Http.getText(url(q)))
        return items.take(6)
    }

    private fun parseRss(xml: String): List<String> {
        val out = ArrayList<String>()
        val p = Xml.newPullParser()
        p.setInput(StringReader(xml))
        var inItem = false; var title = ""; var date = ""; var source = ""
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "item" -> { inItem = true; title = ""; date = ""; source = "" }
                    "title" -> if (inItem) title = p.nextText().trim()
                    "pubDate" -> if (inItem) date = p.nextText().trim()
                    "source" -> if (inItem) source = p.nextText().trim()
                }
                XmlPullParser.END_TAG -> if (p.name == "item") {
                    inItem = false
                    if (title.isNotEmpty()) out += title + (if (date.isNotEmpty()) " (${date.substringBefore(" +").substringBefore(" GMT")})" else "")
                }
            }
            ev = p.next()
        }
        return out
    }

    private fun tavily(q: String, news: Boolean): String {
        val body = JSONObject().put("query", q).put("max_results", 5).put("include_answer", true)
            .put("topic", if (news) "news" else "general").put("search_depth", "basic")
        val j = Http.postJson("https://api.tavily.com/search", mapOf("Authorization" to "Bearer ${prefs.tavilyKey}"), body, 40_000)
        val sb = StringBuilder("Source: Tavily web search.\n")
        j.optString("answer").takeIf { it.isNotBlank() && it != "null" }?.let { sb.append("Summary: ").append(it.take(600)).append('\n') }
        val r = j.optJSONArray("results")
        if (r != null) for (i in 0 until r.length()) {
            val o = r.getJSONObject(i)
            sb.append("${i + 1}. ${o.optString("title")} — ${o.optString("content").take(300)} (${o.optString("url").substringAfter("//").substringBefore('/')})\n")
        }
        return sb.toString().trim()
    }

    private fun brave(q: String, news: Boolean): String {
        val ep = if (news) "news" else "web"
        val j = Http.getJson("https://api.search.brave.com/res/v1/$ep/search?q=${Http.enc(q)}&count=5",
            mapOf("X-Subscription-Token" to prefs.braveKey, "Accept" to "application/json"), 25_000)
        val arr = if (news) j.optJSONArray("results") else j.optJSONObject("web")?.optJSONArray("results")
        val sb = StringBuilder("Source: Brave Search.\n")
        if (arr != null) for (i in 0 until minOf(5, arr.length())) {
            val o = arr.getJSONObject(i)
            sb.append("${i + 1}. ${o.optString("title")} — ${o.optString("description").replace(Regex("<[^>]+>"), "").take(300)}\n")
        }
        return sb.toString().trim()
    }

    /** Headlines for the daily briefing; never throws. */
    fun briefingHeadlines(): List<String> = try {
        (googleNews("artificial intelligence").take(2) + googleNews("technology").take(2)).map { it.substringBefore(" (") }
    } catch (e: Exception) { emptyList() }
}

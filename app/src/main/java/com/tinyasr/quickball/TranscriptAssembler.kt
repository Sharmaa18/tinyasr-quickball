package com.tinyasr.quickball

import org.json.JSONArray
import org.json.JSONObject

/**
 * Assembles tinyasr session JSON event arrays into clean display/insert text.
 *
 * Events from tinyasr_session_push / tinyasr_session_finish:
 * - {"type":"commit",  "words":[{"text":"Hello,","start":0.5,"end":0.9}, ...]}
 * - {"type":"replace", "words":[...]}   (emitted on finish when tinypar is enabled)
 * - {"type":"partial", "open":[...], "tail":[...]}
 * - {"type":"eou",     "at":3.1, "p":0.93}
 *
 * Words are separated by a space unless the word object has `"join": true`.
 */
class TranscriptAssembler {

    data class Token(val text: String, val join: Boolean)

    private val committed = mutableListOf<Token>()
    private var partial: List<Token> = emptyList()

    fun reset() {
        committed.clear()
        partial = emptyList()
    }

    fun applyEventsJson(json: String?): String {
        if (json.isNullOrBlank() || json == "[]") {
            return buildDisplayText()
        }
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return buildDisplayText()
        for (i in 0 until array.length()) {
            val event = array.optJSONObject(i) ?: continue
            when (event.optString("type")) {
                "commit" -> {
                    val words = parseWords(event.optJSONArray("words"))
                    committed.addAll(words)
                    partial = emptyList()
                }
                "replace" -> {
                    val words = parseWords(event.optJSONArray("words"))
                    committed.clear()
                    committed.addAll(words)
                    partial = emptyList()
                }
                "partial" -> {
                    val open = parseWords(event.optJSONArray("open"))
                    val tail = parseWords(event.optJSONArray("tail"))
                    partial = open + tail
                }
                "eou" -> {
                    // End-of-turn signal; punctuation is already included in words.
                }
            }
        }
        return buildDisplayText()
    }

    fun buildDisplayText(): String {
        if (committed.isEmpty() && partial.isEmpty()) return ""
        return renderTokens(committed + partial).trim()
    }

    fun buildFinalText(): String {
        val tokens = if (committed.isNotEmpty()) committed else partial
        return renderTokens(tokens).trim()
    }

    private fun parseWords(arr: JSONArray?): List<Token> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<Token>(arr.length())
        for (i in 0 until arr.length()) {
            val obj: JSONObject = arr.optJSONObject(i) ?: continue
            val text = obj.optString("text", "")
            if (text.isEmpty()) continue
            val join = obj.optBoolean("join", false)
            out.add(Token(text, join))
        }
        return out
    }

    private fun renderTokens(tokens: List<Token>): String {
        val sb = StringBuilder()
        for (token in tokens) {
            val t = token.text
            if (t.isEmpty()) continue
            if (sb.isNotEmpty() && !token.join) {
                val last = sb[sb.length - 1]
                val first = t[0]
                if (last != ' ' && last != '\n' && first != '\n') {
                    sb.append(' ')
                }
            }
            sb.append(t)
        }
        return sb.toString()
    }
}

package com.pickup.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class Decision(val action: String, val message: String?, val minutes: Int?)

/** Asks Claude to understand what you said and to word the text message nicely. Returns null on any failure. */
object Ai {
    private val ACTIONS = setOf("ANSWER", "DECLINE", "LATER", "MEETING", "DRIVING", "ASK", "CUSTOM", "UNCLEAR")

    fun interpret(key: String, who: String, me: String, heard: String): Decision? {
        val prompt = """You are the brain of a voice call assistant on the user's phone.
The phone asked the user out loud: "$who is calling. Should I answer?"
The user replied (speech-to-text, may contain errors; alternative transcriptions are separated by " / "): "$heard"
The user's name is "$me".
Reply with ONLY a JSON object, no other text:
{"action":"ANSWER|DECLINE|LATER|MEETING|DRIVING|ASK|CUSTOM|UNCLEAR","message":"...","minutes":0}
- ANSWER: user wants to take the call.
- DECLINE: reject silently, no text.
- LATER, MEETING, DRIVING, ASK, CUSTOM: reject the call and text the caller. Put the text in "message": first person as the user, warm, natural, under 160 characters, same language the user spoke, no emojis unless the user used them.
- LATER: user will call back. If they say when (e.g. in 30 minutes, in 2 hours), set "minutes" to that many minutes and mention it in the message; otherwise minutes is 0.
- MEETING and DRIVING: write a fitting message.
- ASK: user wants to know who this is or what the call is about; the message politely asks the caller that.
- CUSTOM: follow exactly what the user wants to tell the caller.
- UNCLEAR: you cannot tell what the user wants."""
        val body = JSONObject().put("model", "claude-haiku-5-5").put("max_tokens", 250)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
        val con = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        con.requestMethod = "POST"; con.connectTimeout = 6000; con.readTimeout = 9000; con.doOutput = true
        con.setRequestProperty("x-api-key", key)
        con.setRequestProperty("anthropic-version", "2023-06-01")
        con.setRequestProperty("content-type", "application/json")
        con.outputStream.use { it.write(body.toString().toByteArray()) }
        if (con.responseCode != 200) return null
        val txt = JSONObject(con.inputStream.bufferedReader().readText())
            .getJSONArray("content").getJSONObject(0).getString("text")
        val j = JSONObject(txt.substring(txt.indexOf('{'), txt.lastIndexOf('}') + 1))
        val a = j.optString("action", "UNCLEAR").uppercase()
        if (a !in ACTIONS) return null
        val mins = j.optInt("minutes", 0).let { if (it > 0) it.coerceAtMost(1440) else null }
        return Decision(a, j.optString("message", "").ifBlank { null }, mins)
    }
}

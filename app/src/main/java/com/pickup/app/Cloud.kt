package com.pickup.app

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Optional natural cloud voices. Returns an audio file, or null on any failure (caller falls back to the built-in voice). */
object Cloud {
    private fun open(url: String): HttpURLConnection {
        val con = URL(url).openConnection() as HttpURLConnection
        con.requestMethod = "POST"; con.connectTimeout = 5000; con.readTimeout = 8000; con.doOutput = true
        con.setRequestProperty("content-type", "application/json")
        return con
    }

    private fun save(c: Context, bytes: ByteArray, ext: String): File {
        val f = File.createTempFile("pickup_tts", ".$ext", c.cacheDir)
        f.writeBytes(bytes)
        return f
    }

    fun fetch(c: Context, provider: String, text: String, lang: String): File? {
        val sp = Store.sp(c)
        if (provider == "sarvam") {
            val key = (sp.getString("sarvam_key", "") ?: "").trim()
            if (key.isEmpty()) return null
            val code = if (lang in setOf("hi-IN", "te-IN", "kn-IN", "ta-IN")) lang else "en-IN"
            val speaker = (sp.getString("sarvam_speaker", "") ?: "").trim().ifEmpty { "shubh" }
            val body = JSONObject().put("text", text).put("language_code", code).put("model", "bulbul:v3")
                .put("speaker", speaker).put("output_audio_codec", "mp3").put("speech_sample_rate", 24000)
            val con = open("https://api.sarvam.ai/text-to-speech")
            con.setRequestProperty("api-subscription-key", key)
            con.outputStream.use { it.write(body.toString().toByteArray()) }
            if (con.responseCode != 200) return null
            val j = JSONObject(con.inputStream.bufferedReader().readText())
            return save(c, Base64.decode(j.getJSONArray("audios").getString(0), Base64.DEFAULT), "mp3")
        }
        if (provider == "eleven") {
            val key = (sp.getString("eleven_key", "") ?: "").trim()
            if (key.isEmpty()) return null
            val voice = (sp.getString("eleven_voice", "") ?: "").trim().ifEmpty { "21m00Tcm4TlvDq8ikWAM" }
            val body = JSONObject().put("text", text).put("model_id", "eleven_multilingual_v2")
            val con = open("https://api.elevenlabs.io/v1/text-to-speech/$voice?output_format=mp3_44100_128")
            con.setRequestProperty("xi-api-key", key)
            con.outputStream.use { it.write(body.toString().toByteArray()) }
            if (con.responseCode != 200) return null
            return save(c, con.inputStream.readBytes(), "mp3")
        }
        return null
    }
}

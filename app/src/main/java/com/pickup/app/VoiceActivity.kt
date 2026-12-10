package com.pickup.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

data class Cmd(val kind: String, val minutes: Int)

/** Understands "I'm going for a bath, handle calls for half an hour" / "I'm back" without needing the internet or an API key. */
object VoiceCmd {
    private val words = listOf("fifty five" to "55", "forty five" to "45", "forty-five" to "45", "thirty five" to "35", "twenty five" to "25",
        "sixty" to "60", "fifty" to "50", "forty" to "40", "thirty" to "30", "twenty" to "20", "fifteen" to "15", "ten" to "10",
        "five" to "5", "two" to "2", "three" to "3", "four" to "4")
    private val off = Regex("\\b(i'm back|i am back|stop|cancel|turn off|switch off|back to normal|i'm free|i am free)\\b|वापस आ|बंद|रुको")
    private val busy = Regex("bath|shower|handle|busy|sleep|nap|meeting|driving|disturb|calls?\\b|नहा|स्नान|कॉल|స్నాన|ಸ್ನಾನ|குளி")

    fun parse(list: List<String>): Cmd {
        var offSeen = false; var busySeen = false
        for (raw in list) {
            var t = raw.lowercase()
            for ((w, d) in words) t = t.replace(Regex("\\b$w\\b"), d)
            if (Regex("hour and a half|and a half hour|1\\.5 hour").containsMatchIn(t)) return Cmd("BUSY", 90)
            val m = Actions.parseMinutes(t)
            if (m != null) return Cmd("BUSY", m)
            if (off.containsMatchIn(t)) offSeen = true
            if (busy.containsMatchIn(t)) busySeen = true
        }
        return when { offSeen -> Cmd("OFF", 0); busySeen -> Cmd("BUSY", 30); else -> Cmd("NONE", 0) }
    }
}

/** Opened by the widget's mic button: listens once, applies the command, says what it did, closes. */
class VoiceActivity : Activity() {
    private var sr: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var eff = ""
    private var pending: (() -> String)? = null
    private var tries = 0
    private var closed = false
    private val h = Handler(Looper.getMainLooper())
    private lateinit var label: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        eff = Store.sp(this).getString("lang", "") ?: ""
        val root = FrameLayout(this).apply { setOnClickListener { close() } }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(24), dp(28), dp(24)); minimumWidth = dp(240)
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(24).toFloat() }
            elevation = dp(8).toFloat(); isClickable = true
        }
        card.addView(TextView(this).apply { text = "\uD83C\uDFA4"; textSize = 40f; gravity = Gravity.CENTER })
        label = TextView(this).apply {
            text = "Starting..."; textSize = 16f; setTextColor(Color.parseColor("#1C2B2A")); gravity = Gravity.CENTER; setPadding(0, dp(8), 0, 0)
        }
        card.addView(label)
        root.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        setContentView(root)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 11)
        else begin()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) begin()
        else {
            Toast.makeText(this, "Microphone permission is needed", Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java)); close()
        }
    }

    private fun begin() {
        tts = TextToSpeech(this) { s ->
            if (s == TextToSpeech.SUCCESS && !closed) {
                configureTts(); ttsReady = true
                pending?.let { pending = null; h.removeCallbacksAndMessages(null); say(it()) }
            }
        }
        h.postDelayed({ listen() }, 250)
        h.postDelayed({ if (!closed) { label.text = "I didn't hear anything"; h.postDelayed({ close() }, 1500) } }, 60_000)
    }

    private fun configureTts() {
        val t = tts ?: return
        val sp = Store.sp(this)
        val lang = sp.getString("lang", "") ?: ""
        eff = lang
        if (lang.isNotEmpty()) {
            val r = t.setLanguage(Locale.forLanguageTag(lang))
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) { t.setLanguage(Locale.US); eff = "" }
        }
        val want = if (lang.isEmpty()) Locale.getDefault().language else Locale.forLanguageTag(lang).language
        val vn = sp.getString("voice", "") ?: ""
        if (vn.isNotEmpty()) {
            val v = try { t.voices?.firstOrNull { it.name == vn && it.locale.language == want } } catch (e: Exception) { null }
            if (v != null) t.voice = v
        }
        t.setSpeechRate(sp.getInt("rate", 100) / 100f)
        t.setPitch(sp.getInt("pitch", 100) / 100f)
    }

    private fun listen() {
        if (closed) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { reply { "Voice listening is not available on this phone." }; return }
        label.text = "Listening...\nTry: \"I'm going for a bath, handle calls for half an hour\""
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            h.postDelayed({ try { tg.release() } catch (e: Exception) { } }, 400)
        } catch (e: Exception) { }
        h.postDelayed({ startRecognizer() }, 450)
    }

    private fun startRecognizer() {
        if (closed) return
        try { sr?.destroy() } catch (e: Exception) { }
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        sr = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(res: Bundle?) {
                val list = res?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.filter { it.isNotBlank() } ?: emptyList()
                if (list.isEmpty()) miss() else handle(list)
            }
            override fun onError(e: Int) {
                if (closed) return
                if (e == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) { label.text = "Microphone permission is needed"; h.postDelayed({ close() }, 2000) } else miss(e)
            }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        val lang = Store.sp(this).getString("lang", "") ?: ""
        val ri = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offline || Net.offline(this))
  .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        if (useLang && lang.isNotEmpty()) {
            ri.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            if (!lang.startsWith("en")) ri.putExtra("android.speech.extra.ADDITIONAL_LANGUAGES", arrayOf("en-IN"))
        }
        try { r.startListening(ri) } catch (e: Exception) { miss() }
    }

    private var offline = false
    private var netFail = 0
    private var useLang = true

    private fun giveUp() { reply { Strings.voiceMiss(eff) } }

    private fun miss(code: Int = 7) {
        if (closed) return
        when (code) {
            // 12 / 13: no offline language pack. Switch to the online recognizer, then drop the language, before giving up.
            12, 13 -> {
                if (offline) offline = false else if (useLang) useLang = false else { giveUp(); return }
                label.text = "Switching voice recognizer..."; h.postDelayed({ startRecognizer() }, 300); return
            }
            // network / server trouble: alternate between the online and the offline recognizer
            1, 2, 4, 10, 11 -> if (netFail++ < 4) {
                offline = !offline
                label.text = "Connection hiccup, retrying..."; h.postDelayed({ startRecognizer() }, 500L * netFail); return
            }
        }
        if (tries++ < 4) { label.text = "Didn't catch that. Try again..."; h.postDelayed({ listen() }, 500) }
        else giveUp()
    }

    private fun handle(list: List<String>) {
        h.removeCallbacksAndMessages(null)
        val cmd = VoiceCmd.parse(list)
        Store.log(this, "Voice command: ${list.first()}")
        when (cmd.kind) {
            "BUSY" -> { Store.startBusy(this, cmd.minutes); PickupWidget.refresh(this); reply { Strings.busyOn(eff, cmd.minutes) } }
            "OFF" -> { Store.stopBusy(this); PickupWidget.refresh(this); reply { Strings.busyOff(eff) } }
            else -> miss()
        }
    }

    private fun reply(f: () -> String) {
        h.removeCallbacksAndMessages(null)
        label.text = f()
        if (ttsReady) say(f()) else { pending = f; h.postDelayed({ close() }, 3500) }
    }

    private fun say(text: String) {
        label.text = text
        val t = tts
        if (t == null || closed) return
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(u: String?) {}
            override fun onError(u: String?) { h.post { close() } }
            override fun onDone(u: String?) { h.post { close() } }
        })
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "v")
        h.postDelayed({ close() }, 8000)
    }

    private fun close() {
        if (closed) return
        closed = true
        h.removeCallbacksAndMessages(null)
        try { sr?.destroy() } catch (e: Exception) { }
        try { tts?.stop(); tts?.shutdown() } catch (e: Exception) { }
        finish()
    }

    override fun onDestroy() {
        closed = true
        h.removeCallbacksAndMessages(null)
        try { sr?.destroy() } catch (e: Exception) { }
        try { tts?.shutdown() } catch (e: Exception) { }
        super.onDestroy()
    }
}

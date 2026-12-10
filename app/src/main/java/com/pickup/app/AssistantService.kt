package com.pickup.app

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.*
import android.speech.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.app.NotificationManager
import android.media.ToneGenerator
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.Locale

/** Speaks "Dad is calling. Should I answer?", listens to your voice, then acts. No touching the phone. */
class AssistantService : Service(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null
    private var sr: SpeechRecognizer? = null
    private var mp: MediaPlayer? = null
    private val h = Handler(Looper.getMainLooper())
    private var number = ""; private var who = ""; private var tries = 0; private var finished = false
    private var known = true
    private var quiet = 0; private var useLang = true; private var sawRinging = false
    private var netFail = 0; private var offline = false
    private var startAt = 0L; private var tcb: Any? = null
    private val yesRun = Runnable { finish("ANSWER", null, null) }
    private var vip = false; private var test = false; private var preview = false
    private var eff = ""; private var destroyed = false

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        test = i?.getBooleanExtra("test", false) ?: false
        preview = i?.getBooleanExtra("preview", false) ?: false
        val demo = test || preview
        number = i?.getStringExtra("number") ?: ""
        who = if (preview) "Dad" else if (test) "Test caller" else Notifier.name(this, number)
        known = demo || Notifier.lookup(this, number) != null
        vip = !demo && Store.isVip(this, number)
        Notifier.channel(this)
        val n = NotificationCompat.Builder(this, Notifier.CH).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Pickup is listening").build()
        Overlay.show(this)   // invisible 1-pixel window: lets Android start the microphone service while a call is ringing
        goForeground(n, 0)
        startAt = android.os.SystemClock.elapsedRealtime()
        if (!demo) watchCall()
        tts = TextToSpeech(this, this)
        h.postDelayed({ stopSelf() }, 60_000)
        return START_NOT_STICKY
    }

    private var fgOk = false

    /** Starts the microphone foreground service. Android may refuse for a moment until the overlay window is up, so it retries a few times. */
    private fun goForeground(n: android.app.Notification, tryNo: Int) {
        if (destroyed || fgOk) return
        val demo = test || preview
        try {
            startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            fgOk = true
            if (!demo) Store.sp(this).edit().putString("voice_last", "ok").apply()
        } catch (e: Exception) {
            if (tryNo < 4) { h.postDelayed({ goForeground(n, tryNo + 1) }, 300L * (tryNo + 1)); return }
            if (!demo) Store.sp(this).edit().putString("voice_last", "foreground refused (${e.javaClass.simpleName}), announcing anyway").apply()
            Store.log(this, "Foreground mode refused (${e.javaClass.simpleName}); announcing anyway. Check Setup step 4 (display over other apps)")
        }
    }

    override fun onInit(status: Int) {
        val sp = Store.sp(this)
        tts?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        val lang = sp.getString("lang", "") ?: ""
        eff = lang
        if (lang.isNotEmpty()) {
            val r = tts?.setLanguage(Locale.forLanguageTag(lang))
            val missing = r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED
            if (missing) { tts?.setLanguage(Locale.US); eff = "" }
        }
        val want = if (lang.isEmpty()) Locale.getDefault().language else Locale.forLanguageTag(lang).language
        val vn = sp.getString("voice", "") ?: ""
        if (vn.isNotEmpty()) {
            val v = try { tts?.voices?.firstOrNull { it.name == vn && it.locale.language == want } } catch (e: Exception) { null }
            if (v != null) tts?.voice = v
        }
        tts?.setSpeechRate(sp.getInt("rate", 100) / 100f)
        tts?.setPitch(sp.getInt("pitch", 100) / 100f)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(u: String?) {}
            override fun onError(u: String?) { h.post { done(u) } }
            override fun onDone(u: String?) { h.post { done(u) } }
        })
        ask()
    }

    /** Language the spoken text is written in. */
    private fun sl(): String {
        val sp = Store.sp(this)
        return if ((sp.getString("tts_provider", "builtin") ?: "builtin") == "builtin") eff else (sp.getString("lang", "") ?: "")
    }

    /** What the voice says for the caller: the contact name, or "Unknown number" (never reads out digits). */
    private fun spoken() = if (known) who else Strings.unknown(sl())

    private fun done(id: String?) {
        if (destroyed) return
        if (id == "q") { if (preview) stopSelf() else listen() } else if (id == "ack") stopSelf()
    }

    /** Cloud voice if selected (falls back to the built-in voice on any problem), else the built-in voice. */
    private fun say(t: String, id: String) {
        val sp = Store.sp(this)
        val provider = sp.getString("tts_provider", "builtin") ?: "builtin"
        if (provider == "builtin" || Net.offline(this)) { speakTts(t, id); return }
        val lang = sp.getString("lang", "") ?: ""
        Thread {
            val f = try { Cloud.fetch(this, provider, t, lang) } catch (e: Exception) { null }
            h.post {
                if (destroyed) { f?.delete(); return@post }
                if (f == null) speakTts(t, id) else play(f, t, id)
            }
        }.start()
    }

    private fun play(f: File, text: String, id: String) {
        try {
            mp?.release()
            val m = MediaPlayer()
            mp = m
            m.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            m.setDataSource(f.absolutePath)
            m.setOnCompletionListener { f.delete(); done(id) }
            m.setOnErrorListener { _, _, _ -> f.delete(); speakTts(text, id); true }
            m.setOnPreparedListener { it.start() }
            m.prepareAsync()
        } catch (e: Exception) { f.delete(); speakTts(text, id) }
    }

    /** Built-in voice, with real pauses between sentences and clauses so it doesn't read as one straight sentence. */
    private fun speakTts(text: String, id: String) {
        val t = tts ?: return
        val base = 100 + Store.sp(this).getInt("pause", 50) * 8
        val parts = text.split(Regex("(?<=[.!?।,;:])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) { done(id); return }
        parts.forEachIndexed { i, p ->
            val last = i == parts.lastIndex
            t.speak(p, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, if (last) id else "p$i")
            if (!last) {
                val strong = p.last() in ".!?।"
                t.playSilentUtterance(if (strong) base.toLong() else (base / 2).toLong(), TextToSpeech.QUEUE_ADD, "s$i")
            }
        }
    }

    private fun ask() { quiet = 0; say(if (tries == 0) Strings.prompt(sl(), vip, spoken()) else Strings.retry(sl()), "q") }

    private fun listen() {
        if (finished || destroyed) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Store.log(this, "No speech recognition service on this phone")
            finished = true; say("Voice listening is not available. Please use the notification buttons.", "ack"); return
        }
        // short beep = "I am listening now"
        try {
            val tg = ToneGenerator(android.media.AudioManager.STREAM_RING, 70)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            h.postDelayed({ try { tg.release() } catch (e: Exception) { } }, 400)
        } catch (e: Exception) { }
        h.postDelayed({ startRecognizer() }, 700)
    }

    private fun startRecognizer() {
        if (finished || destroyed) return
        try { sr?.destroy() } catch (e: Exception) { }
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        sr = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(res: Bundle?) {
                val list = res?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.filter { it.isNotBlank() } ?: emptyList()
                if (list.isEmpty()) onListenError(SpeechRecognizer.ERROR_NO_MATCH) else handle(list)
            }
            override fun onError(e: Int) { onListenError(e) }
            override fun onPartialResults(p: Bundle?) {
                val t = p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                h.removeCallbacks(yesRun)
                if (quickYes(t)) h.postDelayed(yesRun, 900)
            }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        val lang = Store.sp(this).getString("lang", "") ?: ""
        val ri = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offline || Net.offline(this))
            .putStringArrayListExtra("android.speech.extra.BIASING_STRINGS",
                arrayListOf("yes", "yeah", "no", "answer", "pick up", "pick it up", "later", "call later", "meeting", "driving", "decline", "reject", "who is it", "who is this"))
        if (useLang && lang.isNotEmpty()) {
            ri.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            if (!lang.startsWith("en")) ri.putExtra("android.speech.extra.ADDITIONAL_LANGUAGES", arrayOf("en-IN"))
        }
        try { r.startListening(ri) } catch (e: Exception) { onListenError(SpeechRecognizer.ERROR_CLIENT) }
    }

    /** "yes" / "answer" heard early: act after a short pause unless the person keeps talking (e.g. "yes, but tell him...") */
    private fun quickYes(raw: String): Boolean {
        val t = raw.lowercase()
        if (Regex("\\b(no|not|don't|dont|later|meeting|driving|wait|tell|who|ask|decline|reject|ignore|cut|but)\\b").containsMatchIn(t)) return false
        return Regex("\\b(yes|yeah|yep|yup|answer|accept|pick up|pickup)\\b").containsMatchIn(t)
    }

    private fun errName(e: Int) = when (e) {
        1 -> "network timeout"; 2 -> "network"; 3 -> "audio"; 4 -> "server"; 5 -> "client"; 6 -> "no speech heard"
        7 -> "no match"; 8 -> "recognizer busy"; 9 -> "no microphone permission"; 10 -> "too many requests"
        11 -> "server disconnected"; 12 -> "language not supported"; 13 -> "language unavailable"; else -> "unknown"
    }

    /** Quiet retries first (no repeated speech), the full question again only if that keeps failing. */
    private fun onListenError(e: Int) {
        if (finished || destroyed) return
        if (e != 6 && e != 7) Store.log(this, "Listening error $e (${errName(e)})")   // 6 and 7 just mean nothing clear was heard
        if (test) { finished = true; say("Voice listening failed, error code $e.", "ack"); return }
        when (e) {
            9 -> { finished = true; say("I cannot use the microphone right now. Please use the notification buttons.", "ack") }
            12, 13 -> { if (offline) { offline = false; h.postDelayed({ startRecognizer() }, 300) } else if (useLang) { useLang = false; h.postDelayed({ startRecognizer() }, 300) } else retry() }   // missing offline language pack: use the online recognizer
            // server / network trouble (11 = server disconnected): switch to the offline recognizer and retry quietly
            1, 2, 4, 10, 11 -> {
                if (netFail++ < 2) offline = !offline   // try the other recognizer (online/offline) before giving up
                if (netFail <= 4) h.postDelayed({ startRecognizer() }, 500L * netFail) else retry()
            }
            // 7 = heard something but no match, 6 = heard nothing, 8 = busy: retry quietly without repeating the question
            7, 6 -> if (quiet++ < 3) h.postDelayed({ startRecognizer() }, 300) else retry()
            8 -> if (quiet++ < 3) h.postDelayed({ startRecognizer() }, 800) else retry()
            else -> if (quiet++ < 2) h.postDelayed({ startRecognizer() }, 350) else retry()
        }
    }

    private fun retry() { if (finished) return; if (tries++ < 2) ask() else { finished = true; say("I could not hear you. Please use the notification buttons.", "ack") } }

    /** With an API key, Claude understands any phrasing and writes the SMS. Without it (or offline), simple keywords. */
    private fun handle(list: List<String>) {
        h.removeCallbacks(yesRun)
        Store.log(this, "Heard: ${list.first()}")
        val sp = getSharedPreferences("pickup", 0)
        val key = sp.getString("key", "") ?: ""
        if (key.isBlank() || Net.offline(this)) return local(list)
        val me = sp.getString("name", "") ?: ""
        val sw = spoken()
        val heard = list.take(3).joinToString(" / ")
        Thread {
            val r = try { Ai.interpret(key, sw, me, heard) } catch (e: Exception) { null }
            h.post {
                when {
                    r == null -> local(list)
                    r.action == "UNCLEAR" -> retry()
                    else -> finish(r.action, r.message, r.minutes)
                }
            }
        }.start()
    }

    private fun has(t: String, vararg w: String) = w.any { it in t }

    private fun classify(raw: String): Decision? {
        val t = raw.lowercase()
        val mins = Actions.parseMinutes(t)
        val tell = Regex("tell (him|her|them|\\w+) (.+)").find(t)
        return when {
            tell != null -> Decision("CUSTOM", tell.groupValues[2].replaceFirstChar { it.uppercase() }, null)
            Regex("\\bwho('s| is| are)\\b|what('s| is) it about|\\bask\\b").containsMatchIn(t) ||
                has(t, "कौन", "kaun", "ఎవరు", "ಯಾರು", "யார்") -> Decision("ASK", null, null)
            "later" in t || has(t, "baad", "बाद", "తర్వాత", "తరువాత", "ನಂತರ", "பிறகு", "அப்புறம்") ||
                (mins != null && ("call" in t || "back" in t)) -> Decision("LATER", null, mins)
            has(t, "meeting", "मीटिंग", "మీటింగ్", "ಮೀಟಿಂಗ್", "மீட்டிங்") -> Decision("MEETING", null, null)
            has(t, "driving", "drive", "gaadi", "गाड़ी", "ड्राइव", "డ్రైవింగ్", "డ్రైవ్", "ಡ್ರೈವ್", "ಡ್ರೈವಿಂಗ್", "ட்ரைவ்", "ட்ரைவிங்", "வண்டி") -> Decision("DRIVING", null, null)
            Regex("\\b(no|decline|reject|ignore|don't)\\b").containsMatchIn(t) ||
                has(t, "nahi", "nahin", "नहीं", "नही", "काट", "kaat", "వద్దు", "కాదు", "లేదు", "కట్", "ಬೇಡ", "ಇಲ್ಲ", "ಕಟ್", "வேண்டாம்", "இல்லை", "கட்") -> Decision("DECLINE", null, null)
            Regex("\\b(yes|yeah|yep|yup|answer|pick|accept|receive|connect|sure|okay|ok)\\b").containsMatchIn(t) ||
                has(t, "haan", "हाँ", "हां", "उठा", "uthao", "utha", "అవును", "ఎత్తు", "ಹೌದು", "ಎತ್ತು", "ஆம்", "எடு") -> Decision("ANSWER", null, null)
            else -> null
        }
    }

    private fun local(list: List<String>) {
        for (raw in list) {
            val d = classify(raw)
            if (d != null) { finish(d.action, d.message, d.minutes); return }
        }
        retry()
    }

    /** Stop talking the moment the call is answered (by hand or by voice) or ends. */
    private fun watchCall() {
        try {
            val tm = getSystemService(TelephonyManager::class.java)
            if (Build.VERSION.SDK_INT >= 31) {
                val c = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) { h.post { callState(state) } }
                }
                tm.registerTelephonyCallback(mainExecutor, c); tcb = c
            } else {
                @Suppress("DEPRECATION")
                val l = object : PhoneStateListener() {
                    override fun onCallStateChanged(state: Int, number: String?) { h.post { callState(state) } }
                }
                @Suppress("DEPRECATION")
                tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE); tcb = l
            }
        } catch (e: Throwable) { Store.log(this, "Call watching unavailable: ${e.javaClass.simpleName}") }
    }

    private fun callState(state: Int) {
        if (finished || destroyed) return
        if (state == TelephonyManager.CALL_STATE_RINGING) { sawRinging = true; return }
        // ignore a bogus first "idle" report right at start; after that any non-ringing state means answered/ended
        if (!sawRinging && android.os.SystemClock.elapsedRealtime() - startAt < 2500) return
        Store.log(this, "Call answered or ended - voice stopped")
        finished = true
        h.removeCallbacksAndMessages(null)
        try { tts?.stop(); mp?.stop(); sr?.cancel() } catch (e: Exception) { }
        try { getSystemService(NotificationManager::class.java).cancel(Notifier.NID) } catch (e: Exception) { }
        stopSelf()
    }

    private fun finish(action: String, text: String?, minutes: Int?) {
        if (finished) return
        finished = true
        h.removeCallbacks(yesRun); try { sr?.cancel() } catch (e: Exception) { }
        if (test) {
            Store.log(this, "Test: understood $action")
            say("Test works. I understood $action.", "ack")
            return
        }
        Actions.run(this, action, number, text, minutes)
        val ack = when (action) {
            "ANSWER" -> ""
            "DECLINE" -> Strings.declined(sl())
            else -> Strings.texted(sl(), spoken())
        }
        if (ack.isEmpty()) { if (Store.flag(this, "speaker", true)) h.postDelayed({ stopSelf() }, 6000) else stopSelf() } else say(ack, "ack")
    }

    override fun onDestroy() {
        destroyed = true; finished = true
        sr?.destroy(); tts?.shutdown(); mp?.release(); h.removeCallbacksAndMessages(null); Overlay.hide(this)
        try {
            val c = tcb
            val tm = getSystemService(TelephonyManager::class.java)
            if (c != null && Build.VERSION.SDK_INT >= 31 && c is TelephonyCallback) tm.unregisterTelephonyCallback(c)
            else if (c is PhoneStateListener) @Suppress("DEPRECATION") tm.listen(c, PhoneStateListener.LISTEN_NONE)
        } catch (e: Throwable) { }
    }
}

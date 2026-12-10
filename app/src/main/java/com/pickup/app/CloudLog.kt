package com.pickup.app

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Sends call events to your private Firestore, end-to-end encrypted (PBKDF2 + AES-256-GCM, same scheme as the vault).
 * Only the phone-account can add entries; only the admin account can read them, and only your passphrase can decrypt them.
 */
object CloudLog {
    private const val API_KEY = "AIzaSyAF1nxXeZhz7LvWpQFTnFYNifuZII_R-mE"   // public Firebase web key (same as vault.html)
    private const val PROJECT = "onekey-5067d"
    private const val EMAIL = "phone@calls.nir8.invalid"
    private const val ITER = 600_000
    private val lock = Any()
    private var token = ""
    private var tokenExp = 0L
    private val pollLock = Any()
    @Volatile private var lastGetCode = 0
    private var lastLive = 0L
    private var lastDiagMsg = ""
    private var lastDiagAt = 0L
    private var lastDiagSent = ""

    private fun setDiag(c: Context, s: String) { Store.sp(c).edit().putString("cmd_diag", s).apply() }

    /** Writes a problem to the call log at most once an hour, so you can read it on the website. */
    private fun diag(c: Context, msg: String) {
        val now = System.currentTimeMillis()
        if (msg == lastDiagMsg && now - lastDiagAt < 3_600_000L) return
        lastDiagMsg = msg; lastDiagAt = now
        Store.log(c, msg)
    }
    private val skip = listOf("Listening error", "Heard:", "Test:", "Foreground mode", "Call watching", "No speech",
        "Voice command", "Screening error", "SMS to ", "Call answered or ended")

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)

    /** Derives the key from your passphrase once (a few seconds), stores only the key, signs in as a test. */
    fun setup(c: Context, pass: String, done: (Boolean, String) -> Unit) {
        val app = c.applicationContext
        Thread {
            var ok = false
            var msg = ""
            try {
                val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(PBEKeySpec(pass.toCharArray(), salt, ITER, 256)).encoded
                Store.sp(app).edit().putString("cl_salt", b64(salt)).putString("cl_key", b64(key)).putString("cl_pw", pass).putBoolean("cloud_log", true).apply()
                token = ""
                if (signIn(app) == null) {
                    msg = "Saved, but sign-in failed. Check your internet, and that the phone account in Firebase uses this same password."
                } else {
                    enqueue(app, "Call log connected")
                    if (flush(app)) {
                        ok = true; msg = "Connected. Open your calls page and unlock it with this password."
                        Heartbeat.schedule(app)
                        heartbeat(app)
                    }
                    else msg = "Signed in, but the test entry was not accepted. Publish the new Firestore rules, then try again."
                }
            } catch (e: Exception) { msg = "Failed: " + e.javaClass.simpleName }
            done(ok, msg)
        }.start()
    }

    /** Offline mode just ended: send everything that was kept on the phone. */
    fun sendQueued(c: Context) {
        if (!Store.flag(c, "cloud_log", false)) return
        val app = c.applicationContext
        Thread { try { if (Net.usable(app)) flush(app) } catch (e: Exception) { } }.start()
    }

    /** Called from Store.log for every event. Runs in the background; failed sends are kept and retried later. */
    fun push(c: Context, line: String) {
        if (!Store.flag(c, "cloud_log", false)) return
        if (skip.any { line.startsWith(it) }) return
        val app = c.applicationContext
        Thread { try { enqueue(app, line); if (Net.usable(app)) flush(app) } catch (e: Exception) { } }.start()
    }

    private fun encrypt(c: Context, line: String): Triple<String, String, String>? =
        encryptJson(c, JSONObject().put("t", System.currentTimeMillis()).put("l", line))

    private fun encryptJson(c: Context, obj: JSONObject): Triple<String, String, String>? {
        val sp = Store.sp(c)
        val ks = sp.getString("cl_key", "") ?: ""
        val salt = sp.getString("cl_salt", "") ?: ""
        if (ks.isEmpty() || salt.isEmpty()) return null
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val ci = Cipher.getInstance("AES/GCM/NoPadding")
        ci.init(Cipher.ENCRYPT_MODE, SecretKeySpec(Base64.decode(ks, Base64.NO_WRAP), "AES"), GCMParameterSpec(128, iv))
        val ts = System.currentTimeMillis()
        val ct = ci.doFinal(obj.toString().toByteArray(Charsets.UTF_8))
        return Triple(ts.toString(), salt, b64(iv + ct))
    }

    private fun decryptStr(c: Context, b64: String): String {
        val raw = Base64.decode(b64, Base64.NO_WRAP)
        val ci = Cipher.getInstance("AES/GCM/NoPadding")
        val key = Base64.decode(Store.sp(c).getString("cl_key", "") ?: "", Base64.NO_WRAP)
        ci.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
        return String(ci.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }

    private fun enqueue(c: Context, line: String) {
        val e = encrypt(c, line) ?: return
        synchronized(lock) {
            val q = (Store.sp(c).getString("cl_queue", "") ?: "").split("\n").filter { it.isNotBlank() } + "${e.first}|${e.second}|${e.third}"
            Store.sp(c).edit().putString("cl_queue", q.takeLast(100).joinToString("\n")).apply()
        }
    }

    /** Sends everything waiting. Returns true when every entry was accepted. */
    private fun flush(c: Context): Boolean {
        synchronized(lock) {
            val q = (Store.sp(c).getString("cl_queue", "") ?: "").split("\n").filter { it.isNotBlank() }.toMutableList()
            if (q.isEmpty()) return true
            val tk = signIn(c) ?: return false
            var allOk = true
            while (q.isNotEmpty()) {
                val p = q.first().split("|")
                if (p.size != 3) { q.removeAt(0); continue }
                val body = JSONObject().put("fields", JSONObject()
                    .put("ts", JSONObject().put("integerValue", p[0]))
                    .put("salt", JSONObject().put("stringValue", p[1]))
                    .put("data", JSONObject().put("stringValue", p[2]))).toString()
                val (code, _) = post("https://firestore.googleapis.com/v1/projects/$PROJECT/databases/(default)/documents/calllogs", body, tk)
                if (code == 200) { q.removeAt(0); continue }
                allOk = false
                if (code == 401) token = ""
                if (code in 400..499 && code != 401 && code != 429) q.removeAt(0) else break   // rejected for good: drop; otherwise retry later
            }
            Store.sp(c).edit().putString("cl_queue", q.joinToString("\n")).apply()
            return allOk
        }
    }

    /** Every ~2 minutes (see Heartbeat): retry unsent logs, report phone status, run commands sent from the website. */
    fun heartbeat(c: Context) {
        if (!Net.usable(c)) return
        flush(c)
        val tk = signIn(c) ?: return
        sendStatus(c, tk)
        if (synchronized(pollLock) { pollCommands(c, tk) }) sendStatus(c, tk)
        applyPending(c)
    }

    /** "Go offline" from the website: switch only after the answer has been reported. */
    private fun applyPending(c: Context) {
        if (!Store.flag(c, "offline_pending", false)) return
        Store.sp(c).edit().putBoolean("offline_pending", false).apply()
        Net.set(c, true)
    }

/** Called every ~10 s by LiveService: runs website commands almost at once. False means the network or login failed, so the caller backs off. */
fun fastPoll(c: Context): Boolean {
    if (!Net.usable(c)) return false
    val tk = signIn(c) ?: run { setDiag(c, "login failed or no internet"); return false }
    lastGetCode = 0
    val applied = synchronized(pollLock) { pollCommands(c, tk) }
    val dg = Store.sp(c).getString("cmd_diag", "") ?: ""
    if (applied || dg != lastDiagSent) { lastDiagSent = dg; sendStatus(c, tk) }   // also report when the check result changes
    val now = System.currentTimeMillis()
    if (now - lastLive > 15 * 60_000L) { lastLive = now; flush(c); sendStatus(c, tk) }   // keeps "last seen" fresh without waiting for the alarm
    val okCode = lastGetCode == 200
    applyPending(c)
    return okCode
}

    private fun sendStatus(c: Context, tk: String) {
        val bi = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bi?.let {
            val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val sc = it.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (l >= 0 && sc > 0) l * 100 / sc else -1
        } ?: -1
        val st = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        val screening = try { c.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_CALL_SCREENING) } catch (e: Exception) { false }
        val queued = (Store.sp(c).getString("cl_queue", "") ?: "").split("\n").count { it.isNotBlank() }
        val obj = JSONObject().put("t", System.currentTimeMillis()).put("bat", level).put("chg", charging)
            .put("busy", Store.busyUntil(c)).put("on", Store.flag(c, "enabled", true)).put("scr", screening)
            .put("q", queued).put("ver", Updater.installedName(c)).put("off", Net.offline(c) || Store.flag(c, "offline_pending", false)).put("rg", try { c.getSystemService(android.media.AudioManager::class.java).ringerMode } catch (e: Exception) { -1 }).put("live", Store.flag(c, "live_cmds", false)).put("pd", Store.sp(c).getString("cmd_diag", "") ?: "")
            .put("lc", Store.sp(c).getLong("cmd_last_t", 0L)).put("lcm", Store.sp(c).getString("cmd_last", "") ?: "")
        val e = encryptJson(c, obj) ?: return
        val doc = JSONObject().put("name", "projects/$PROJECT/databases/(default)/documents/status/phone").put("fields", JSONObject()
            .put("ts", JSONObject().put("integerValue", e.first))
            .put("salt", JSONObject().put("stringValue", e.second))
            .put("data", JSONObject().put("stringValue", e.third)))
        commit(JSONArray().put(JSONObject().put("update", doc)), tk)
    }

    /** Reads commands the website left for us, runs the ones that decrypt with our key, then deletes them all. */
    private fun pollCommands(c: Context, tk: String): Boolean {
        val (code, txt) = get("https://firestore.googleapis.com/v1/projects/$PROJECT/databases/(default)/documents/commands?pageSize=20", tk)
        lastGetCode = code
        if (code == 401) token = ""
        if (code != 200) {
            setDiag(c, "HTTP $code" + (if (code == 403) " (Firestore rules refuse the phone)" else if (code == -1) " (no internet)" else ""))
            if (code == 403 || code == 401) diag(c, "Command check failed: HTTP $code. Publish the latest Firestore rules and check the website password.")
            return false
        }
        val docs = JSONObject(txt).optJSONArray("documents")
        setDiag(c, "HTTP 200, " + (docs?.length() ?: 0) + " waiting")
        if (docs == null) return false
        val mySalt = Store.sp(c).getString("cl_salt", "") ?: ""
        var applied = false
        val dels = JSONArray()
        val items = ArrayList<Pair<Long, JSONObject>>()
        for (i in 0 until docs.length()) {
            val d = docs.getJSONObject(i)
            dels.put(JSONObject().put("delete", d.getString("name")))
            try {
                val f = d.getJSONObject("fields")
                if (f.getJSONObject("salt").getString("stringValue") != mySalt) { diag(c, "Command ignored: the website used a different key salt. Unlock the Calls page again, or set the call log up again in the app."); continue }
                val j = JSONObject(decryptStr(c, f.getJSONObject("data").getString("stringValue")))
                items.add(j.optLong("t", 0L) to j)
            } catch (e: Exception) { diag(c, "Command ignored: could not decrypt it. The website passphrase must be the same as in the app.") }
        }
        items.sortBy { it.first }   // "30 min" then "I'm back" must run in that order
        for ((_, j) in items) {
            try { if (runCommand(c, j)) applied = true } catch (e: Exception) { }
        }
        if (dels.length() > 0) commit(dels, tk)
        return applied
    }

    private fun ack(c: Context, sent: Long, what: String) {
        val sp = Store.sp(c)
        if (sent >= sp.getLong("cmd_last_t", 0L)) sp.edit().putLong("cmd_last_t", sent).putString("cmd_last", what.take(120)).apply()
    }

    private fun runCommand(c: Context, j: JSONObject): Boolean {
        val sent = j.optLong("t", 0L)
        val age = System.currentTimeMillis() - sent
        if (age > 30 * 60_000L || age < -10 * 60_000L) { ack(c, sent, "Ignored (too old, or the clocks differ)"); return true }
        when (j.optString("c")) {
            "busy" -> {
                val asked = j.optInt("m", 0).coerceIn(5, 720)
                val left = asked - (maxOf(age, 0L) / 60_000L).toInt()   // time already spent waiting for this phone check-in counts
                if (left < 1) { ack(c, sent, "Ignored (the time had already passed)"); return true }
                Store.startBusy(c, left); PickupWidget.refresh(c)
                val msg = j.optString("msg", "").trim().take(300)
                if (msg.isNotEmpty()) Store.sp(c).edit().putString("busy_custom", msg).apply()
                Store.log(c, "Remote command: handle calls for ${Actions.human(left)}" + if (msg.isNotEmpty()) " (custom reply)" else "")
                ack(c, sent, "Handling calls for ${Actions.human(left)}")
            }
            "stop" -> {
                Store.stopBusy(c); PickupWidget.refresh(c)
                Store.log(c, "Remote command: back to normal")
                ack(c, sent, "Back to normal")
            }
            "sms" -> {
                val to = j.optString("to", "").filter { it.isDigit() || it == '+' }
                val text = j.optString("text", "").trim().take(480)
                if (to.count { it.isDigit() } < 5 || text.isEmpty()) { ack(c, sent, "Text refused (bad number or empty)"); return true }
                Actions.sms(c, to, text, true)
                Store.log(c, "Remote command: text sent to $to")
                ack(c, sent, "Text sent to $to")
            }
            "offline" -> {
                // applied right after the status is sent, so the website still sees the answer; coming back online is done on the phone
                Store.sp(c).edit().putBoolean("offline_pending", true).apply()
                Store.log(c, "Remote command: going offline")
                ack(c, sent, "Going offline (switch it back on the phone)")
            }
            "ringer" -> {
                val am = c.getSystemService(android.media.AudioManager::class.java)
                val want = when (j.optString("mode")) {
                    "normal" -> android.media.AudioManager.RINGER_MODE_NORMAL
                    "vibrate" -> android.media.AudioManager.RINGER_MODE_VIBRATE
                    "silent" -> android.media.AudioManager.RINGER_MODE_SILENT
                    else -> -1
                }
                if (want < 0) { ack(c, sent, "Ringer refused (unknown mode)"); return true }
                var got = want
                try {
                    if (want == android.media.AudioManager.RINGER_MODE_SILENT && !c.getSystemService(android.app.NotificationManager::class.java).isNotificationPolicyAccessGranted)
                        got = android.media.AudioManager.RINGER_MODE_VIBRATE
                    am.ringerMode = got
                } catch (e: Exception) { ack(c, sent, "Ringer change refused by the phone"); return true }
                val name = when (got) { android.media.AudioManager.RINGER_MODE_NORMAL -> "normal"; android.media.AudioManager.RINGER_MODE_VIBRATE -> "vibrate"; else -> "silent" }
                val msg = "Ringer set to $name" + if (got != want) " (silent needs Do Not Disturb access for Pickup)" else ""
                Store.log(c, "Remote command: $msg")
                ack(c, sent, msg)
            }
            else -> { ack(c, sent, "Unknown command"); }
        }
        return true
    }

    private fun commit(writes: JSONArray, tk: String): Int =
        post("https://firestore.googleapis.com/v1/projects/$PROJECT/databases/(default)/documents:commit",
            JSONObject().put("writes", writes).toString(), tk).first

    private fun signIn(c: Context): String? {
        if (token.isNotEmpty() && System.currentTimeMillis() < tokenExp - 60_000) return token
        val pw = Store.sp(c).getString("cl_pw", "") ?: ""
        if (pw.isEmpty()) return null
        val body = JSONObject().put("email", EMAIL).put("password", pw).put("returnSecureToken", true).toString()
        val (code, txt) = post("https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=$API_KEY", body, null)
        if (code != 200) return null
        val j = JSONObject(txt)
        token = j.getString("idToken")
        tokenExp = System.currentTimeMillis() + (j.optString("expiresIn", "3600").toLongOrNull() ?: 3600L) * 1000
        return token
    }

    private fun post(url: String, body: String, bearer: String?): Pair<Int, String> {
        return try {
            val cn = URL(url).openConnection() as HttpURLConnection
            cn.requestMethod = "POST"; cn.connectTimeout = 10_000; cn.readTimeout = 15_000; cn.doOutput = true
            cn.setRequestProperty("Content-Type", "application/json")
            if (bearer != null) cn.setRequestProperty("Authorization", "Bearer $bearer")
            cn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = cn.responseCode
            val txt = (if (code in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.readText() ?: ""
            cn.disconnect()
            code to txt
        } catch (e: Exception) { -1 to "" }
    }

    private fun get(url: String, bearer: String): Pair<Int, String> {
        return try {
            val cn = URL(url).openConnection() as HttpURLConnection
            cn.requestMethod = "GET"; cn.connectTimeout = 10_000; cn.readTimeout = 15_000
            cn.setRequestProperty("Authorization", "Bearer $bearer")
            val code = cn.responseCode
            val txt = (if (code in 200..299) cn.inputStream else cn.errorStream)?.bufferedReader()?.readText() ?: ""
            cn.disconnect()
            code to txt
        } catch (e: Exception) { -1 to "" }
    }
}

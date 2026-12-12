package com.pickup.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.provider.CallLog
import android.telephony.TelephonyManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.content.pm.PackageManager
import android.Manifest

/**
 * Detects the result of incoming calls after the phone returns to IDLE.
 * The call log is the authoritative source for distinguishing answered from missed calls.
 */
class MissedCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val prefs = Store.sp(context)
        if (state == TelephonyManager.EXTRA_STATE_RINGING) {
            val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER).orEmpty()
            if (number.isNotBlank()) {
                val audio = context.getSystemService(AudioManager::class.java)
                prefs.edit()
                    .putString("miss_pending_number", number)
                    .putLong("miss_pending_since", System.currentTimeMillis())
                    .putInt("miss_pending_ringer", audio.ringerMode)
                    .apply()
            }
            return
        }
        if (state != TelephonyManager.EXTRA_STATE_IDLE) return
        val number = prefs.getString("miss_pending_number", "").orEmpty()
        val since = prefs.getLong("miss_pending_since", 0L)
        val ringer = prefs.getInt("miss_pending_ringer", AudioManager.RINGER_MODE_NORMAL)
        if (number.isBlank() || since == 0L) return
        // Clear immediately to prevent duplicate IDLE broadcasts from sending duplicate texts.
        prefs.edit().remove("miss_pending_number").remove("miss_pending_since").remove("miss_pending_ringer").apply()
        if (context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            Store.log(context, "Missed-call reply skipped: grant Call history permission")
            return
        }
        val pending = goAsync()
        Thread {
            try {
                Thread.sleep(1200L)
                val missed = isMissedCall(context, number, since)
                if (missed) {
                    val silent = ringer == AudioManager.RINGER_MODE_SILENT || ringer == AudioManager.RINGER_MODE_VIBRATE
                    val enabled = Store.flag(context, if (silent) "reply_silent" else "reply_missed", true)
                    if (enabled) {
                        val message = if (Store.isCoworker(context, number)) {
                            Store.coworkerReply(context, if (silent) "silent" else "missed")
                        } else {
                            val key = if (silent) "silent_msg" else "missed_msg"
                            val fallback = if (silent) "Sorry, I couldn't answer your call because my phone was on silent or vibrate. I'll get back to you." else "Sorry, I missed your call. I'll get back to you as soon as I can."
                            Store.text(context, key, fallback)
                        }
                        Actions.sms(context, number, message)
                        Store.addHandled(context, number, if (silent) "Missed call (silent/vibrate): reply sent" else "Missed call: reply sent")
                        Store.log(context, if (silent) "  -> missed call while silent/vibrate: auto-reply sent" else "  -> unanswered call: auto-reply sent")
                    } else {
                        Store.addHandled(context, number, if (silent) "Missed call (silent/vibrate)" else "Missed call")
                        Store.log(context, "  -> missed call recorded; automatic reply is off")
                    }
                }
            } catch (e: Exception) {
                Store.log(context, "Missed-call check failed: ${e.javaClass.simpleName}")
            } finally { pending.finish() }
        }.start()
    }

    private fun isMissedCall(c: Context, number: String, since: Long): Boolean {
        val projection = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE)
        val uri = CallLog.Calls.CONTENT_URI
        val cursor: Cursor = c.contentResolver.query(uri, projection,
            "${CallLog.Calls.DATE} >= ?", arrayOf((since - 10_000L).toString()),
            "${CallLog.Calls.DATE} DESC LIMIT 8") ?: return false
        cursor.use {
            while (it.moveToNext()) {
                val loggedNumber = it.getString(0).orEmpty()
                val type = it.getInt(1)
                val date = it.getLong(2)
                if (date >= since - 10_000L && sameNumber(number, loggedNumber)) {
                    return type == CallLog.Calls.MISSED_TYPE
                }
            }
        }
        Store.log(c, "Could not confirm missed-call status for ${number.takeLast(4)}; no SMS sent")
        return false
    }

    private fun sameNumber(a: String, b: String): Boolean {
        val x = a.filter { it.isDigit() }.takeLast(10)
        val y = b.filter { it.isDigit() }.takeLast(10)
        return x.isNotEmpty() && x == y
    }
}

package com.pickup.app

import android.app.Activity
import android.app.TimePickerDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.format.DateFormat
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Calendar
import java.util.Date

/** Opens from the widget's Busy button: choose for how long Pickup handles your calls, or until what time. */
class BusyTimeActivity : Activity() {
    private val teal = Color.parseColor("#00796B")
    private val red = Color.parseColor("#B71C1C")

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val until = Store.busyUntil(this)
        val active = until > System.currentTimeMillis()

        fun pill(label: String, color: Int, fill: Boolean, onClick: () -> Unit) = Button(this).apply {
            text = label; isAllCaps = false; textSize = 15f
            setTextColor(if (fill) Color.WHITE else color)
            background = GradientDrawable().apply {
                cornerRadius = px(22).toFloat()
                if (fill) setColor(color) else { setColor(Color.WHITE); setStroke(px(1), color) }
            }
            setOnClickListener { onClick() }
        }
        fun row(vararg items: Pair<String, Int>): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((label, mins) in items) {
                addView(pill(label, teal, false) { start(mins) }, LinearLayout.LayoutParams(0, px(46), 1f).apply { setMargins(px(3), px(3), px(3), px(3)) })
            }
        }

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(18), px(18), px(18), px(12)) }
        root.addView(TextView(this).apply {
            text = if (active) "Busy until " + DateFormat.getTimeFormat(this@BusyTimeActivity).format(Date(until)) else "Handle my calls for…"
            textSize = 18f; setTextColor(Color.parseColor("#1B2B2A")); setTypeface(typeface, Typeface.BOLD)
            setPadding(px(3), 0, 0, px(8))
        })
        root.addView(row("15 min" to 15, "30 min" to 30, "1 hour" to 60))
        root.addView(row("2 hours" to 120, "4 hours" to 240, "8 hours" to 480))
        root.addView(pill("Until a time…", teal, true) { pickTime() }, LinearLayout.LayoutParams(-1, px(46)).apply { setMargins(px(3), px(8), px(3), px(3)) })
        if (active) root.addView(pill("Stop busy mode", red, true) {
            Store.stopBusy(this); PickupWidget.refresh(this); finish()
        }, LinearLayout.LayoutParams(-1, px(46)).apply { setMargins(px(3), px(3), px(3), px(3)) })
        setContentView(root)
    }

    /** Opens the clock: busy mode runs until the time you pick (tomorrow if that time has already passed today). */
    private fun pickTime() {
        val now = Calendar.getInstance()
        TimePickerDialog(this, { _, h, m ->
            val t = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, m); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
            if (t.timeInMillis <= System.currentTimeMillis()) t.add(Calendar.DAY_OF_YEAR, 1)
            start(((t.timeInMillis - System.currentTimeMillis() + 59_999L) / 60_000L).toInt().coerceIn(1, 1440))
        }, now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), DateFormat.is24HourFormat(this)).show()
    }

    private fun start(mins: Int) {
        Store.startBusy(this, mins); PickupWidget.refresh(this); finish()
    }
}

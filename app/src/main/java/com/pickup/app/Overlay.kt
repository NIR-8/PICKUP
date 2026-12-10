package com.pickup.app

import android.content.Context
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/** A 1-pixel invisible window nobody can touch. While it is on screen Android treats Pickup as visible, which is what allows the microphone to work during an incoming call. */
object Overlay {
    private var view: View? = null

    fun show(c: Context) {
        try {
            val app = c.applicationContext
            if (view != null || !Settings.canDrawOverlays(app)) return
            val v = View(app)
            val lp = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.START
            app.getSystemService(WindowManager::class.java).addView(v, lp)
            view = v
        } catch (e: Throwable) { view = null }
    }

    fun hide(c: Context) {
        try {
            val v = view ?: return
            view = null
            c.applicationContext.getSystemService(WindowManager::class.java).removeView(v)
        } catch (e: Throwable) { }
    }
}

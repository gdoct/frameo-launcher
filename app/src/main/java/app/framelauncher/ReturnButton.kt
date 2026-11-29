package app.framelauncher

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The frame hides the system navigation bar, so an app opened from settings (Wi-Fi,
 * Android settings, other apps) has no way back. While one is open, a floating
 * "Back to frame" button sits on top of it and brings our task back to the front.
 *
 * Needs the "draw over other apps" permission:
 * `adb shell appops set app.framelauncher SYSTEM_ALERT_WINDOW allow`
 */
object ReturnButton {
    private var view: View? = null

    /** Opens [intent] in its own task and shows the button over it. */
    fun launch(from: Activity, intent: Intent) {
        val taskId = from.taskId
        from.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        show(from.applicationContext, taskId)
    }

    private fun show(ctx: Context, taskId: Int) {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx)) {
            Log.w(TAG, "no overlay permission; no way back from the external app")
            return
        }
        hide(ctx)
        val d = ctx.resources.displayMetrics.density
        val button = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((16 * d).toInt(), (12 * d).toInt(), (22 * d).toInt(), (12 * d).toInt())
            background = GradientDrawable().apply {
                setColor(0xF01E2229.toInt()); cornerRadius = 28 * d
                setStroke((1 * d).toInt(), 0x33FFFFFF)
            }
            elevation = 8 * d
            addView(ImageView(ctx).apply { setImageResource(R.drawable.ic_arrow_back) },
                LinearLayout.LayoutParams((26 * d).toInt(), (26 * d).toInt()))
            addView(TextView(ctx).apply {
                text = "Back to frame"
                setTextColor(Color.WHITE); textSize = 18f
                setPadding((10 * d).toInt(), 0, 0, 0)
            })
            setOnClickListener {
                hide(ctx)
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                runCatching { am.moveTaskToFront(taskId, 0) }.onFailure {
                    ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        }
        @Suppress("DEPRECATION")
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = (20 * d).toInt(); y = (20 * d).toInt()
        }
        runCatching { wm(ctx).addView(button, lp); view = button }
            .onFailure { Log.w(TAG, "could not show the return button", it) }
    }

    /** Called when the frame or its settings are back in front. */
    fun hide(ctx: Context) {
        view?.let { runCatching { wm(ctx).removeView(it) } }
        view = null
    }

    private fun wm(ctx: Context) = ctx.applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
}

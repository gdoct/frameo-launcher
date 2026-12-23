package app.framelauncher

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The native screensavers, in toolbar order. */
private val SHOW_ORDER = listOf(ModeType.PHOTOS, ModeType.PICSUM, ModeType.FLIP_CLOCK, ModeType.WIRE)

class MainActivity : Activity() {
    companion object {
        const val EXTRA_FROM_ENGINE = "fromEngine"
        /**
         * Testing aid: `adb shell am start -n app.framelauncher/.MainActivity --es preview WIRE`
         * shows that mode type for 10 minutes (optional --es url ..., --ei interval ...).
         * `--es preview none` ends it (any name that is not a mode type).
         */
        const val EXTRA_PREVIEW = "preview"
        private const val PREVIEW_MS = 10 * 60_000L
        private const val PEEK_MS = 60_000L
        private const val CHECK_MS = 30_000L
        private const val TOOLBAR_MS = 12_000L
        private const val GRIP_FADE_MS = 10_000L
        private const val GRIP_DIM_ALPHA = 0.1f
        private const val TAP_MS = 400L
        /** Backlight level while a web page is dimmed: barely visible, but still on. */
        private const val DIM_LEVEL = 1
        const val INTERCOM_URL = "https://intercom.drdata.nl"
        /** The guest Wi-Fi page goes back to the schedule after this, so the password doesn't linger. */
        private const val WIFI_SHOW_MS = 60_000L
        private const val WIFI_ID = "wifi"
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var clock: ClockView
    private lateinit var showHost: FrameLayout
    private lateinit var black: View
    private lateinit var banner: TextView
    /** The gripper tab with the toolbar under it; slides up from the bottom edge. */
    private lateinit var drawer: LinearLayout
    private lateinit var grip: FrameLayout
    private lateinit var toolbar: LinearLayout
    private var drawerOpen = false
    /** Details of the photo(s) on screen, floating above the open toolbar during a NAS photo show. */
    private lateinit var infoPanel: LinearLayout
    private var infoShown = false
    /** Set when a page is loaded from a toolbar button, so Back can't leave its start page. */
    private var clearHistoryOnLoad = false

    private var shownPresetId: String? = null
    private var shownUrl: String? = null
    private var shownType: ModeType? = null
    private var shownKey: String? = null
    private var currentShow: Show? = null
    private var advanceMs = 0L
    private var previewPreset: Preset? = null
    private var previewUntil = 0L
    /** Settings revision when the preview started; any later save in settings ends it. */
    private var previewRev = 0L
    private var shownBrightness = 200
    private var shownIntervalSec = 30
    private var shownDimMin = 0
    private var peeking = false
    private var resumed = false
    /** The web page timed out and the backlight is down to [DIM_LEVEL] until the next touch. */
    private var dimmed = false
    /** Swallow the rest of the touch that woke a dimmed screen, so it can't press anything. */
    private var swallowTouch = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != Intent.ACTION_SCREEN_ON) return
            if (shownType == ModeType.OFF) startPeek() else undim()
        }
    }

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        buildUi()
        handlePreview(intent)
        registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))
        // Make sure an alarm is armed even if we were started by hand.
        Engine.sync(this, bringToFront = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePreview(intent)
        apply(force = false)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        ReturnButton.hide(this)
        hideSystemUi()
        web.onResume()
        apply(force = false)
        restartAdvance()
        undim()
        ui.removeCallbacks(periodicCheck)
        ui.postDelayed(periodicCheck, CHECK_MS)
    }

    override fun onPause() {
        resumed = false
        ui.removeCallbacks(dimRunnable)
        ui.removeCallbacks(periodicCheck)
        ui.removeCallbacks(advance)
        if (shownType != ModeType.WEB) web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        ui.removeCallbacksAndMessages(null)
        stopShow()
        web.destroy()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (shownType == ModeType.WEB && web.canGoBack()) web.goBack()
        // Otherwise swallow: this is the home screen.
    }

    private val periodicCheck = object : Runnable {
        override fun run() {
            apply(force = false)
            ui.postDelayed(this, CHECK_MS)
        }
    }

    // ---------- UI ----------

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webChromeClient = WebChromeClient()
            webViewClient = FrameWebClient()
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            // No long-press text selection on a kiosk screen.
            setOnLongClickListener { true }
            isLongClickable = false
            isHapticFeedbackEnabled = false
        }
        clock = ClockView(this)
        showHost = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        black = View(this).apply { setBackgroundColor(Color.BLACK) }
        banner = TextView(this).apply {
            setTextColor(0xFFB0BEC5.toInt())
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }

        val match = FrameLayout.LayoutParams.MATCH_PARENT
        root.addView(web, FrameLayout.LayoutParams(match, match))
        root.addView(clock, FrameLayout.LayoutParams(match, match))
        root.addView(showHost, FrameLayout.LayoutParams(match, match))
        root.addView(black, FrameLayout.LayoutParams(match, match))
        root.addView(banner, FrameLayout.LayoutParams(match, match))
        root.addView(buildInfoPanel(), FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        root.addView(buildDrawer(), FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        setContentView(root)
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    private fun setBrightness(level: Int) {
        val lp = window.attributes
        lp.screenBrightness = (level.coerceIn(1, 255)) / 255f
        window.attributes = lp
    }

    private fun keepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun showOnly(v: View?) {
        for (x in listOf(web, clock, showHost, black, banner)) x.visibility = if (x === v) View.VISIBLE else View.GONE
    }

    // ---------- mode switching ----------

    private fun apply(force: Boolean) {
        if (peeking && !force) return
        val cfg = Store.load(this)
        Net.allowInsecureSsl = cfg.allowInsecureSsl
        if (previewPreset != null &&
            (System.currentTimeMillis() >= previewUntil || Store.revision(this) != previewRev)
        ) previewPreset = null
        val p = previewPreset ?: Schedule.state(cfg).active
        if (p == null) {
            stopShow()
            showOnly(banner)
            banner.text = "No modes configured.\n\nSlide up the tab at the bottom and choose Settings."
            keepScreenOn(true); setBrightness(150)
            shownPresetId = null; shownType = null
            return
        }
        val changed = force || p.id != shownPresetId || p.type != shownType ||
            (p.type == ModeType.WEB && p.url != shownUrl) ||
            (currentShow != null && p.showKey() != shownKey)
        if (!changed) {
            shownBrightness = p.brightness
            if (shownDimMin != p.dimAfterMin) { shownDimMin = p.dimAfterMin; undim() }
            if (!dimmed) setBrightness(p.brightness) // brightness edits apply without a reload
            return
        }
        Log.i(TAG, "showing ${p.name} (${p.type})")
        shownPresetId = p.id; shownType = p.type
        shownBrightness = p.brightness; shownIntervalSec = p.intervalSec
        shownDimMin = if (p.type == ModeType.WEB) p.dimAfterMin else 0
        dimmed = false
        ui.removeCallbacks(dimRunnable)
        ui.removeCallbacks(reloadRunnable)

        if (p.type != ModeType.WEB) web.onPause()
        when (p.type) {
            ModeType.PHOTOS, ModeType.PICSUM, ModeType.FLIP_CLOCK, ModeType.WIRE -> {
                if (p.type == ModeType.PHOTOS && p.url.isBlank()) {
                    stopShow()
                    showOnly(banner)
                    banner.text = "\"${p.name}\" has no photo service URL yet.\n\nSlide up the tab at the bottom and choose Settings."
                } else {
                    startShow(p)
                }
                keepScreenOn(true); setBrightness(p.brightness)
                Engine.wakeScreen(this)
            }
            ModeType.WEB -> {
                stopShow()
                if (p.url.isBlank()) {
                    showOnly(banner)
                    banner.text = "\"${p.name}\" has no URL yet.\n\nSlide up the tab at the bottom and choose Settings."
                    shownUrl = p.url
                } else {
                    showOnly(web)
                    web.onResume()
                    if (p.url != shownUrl || force) web.loadUrl(p.url)
                    shownUrl = p.url
                    if (p.reloadMinutes > 0) ui.postDelayed(reloadRunnable, p.reloadMinutes * 60_000L)
                }
                keepScreenOn(true); setBrightness(p.brightness)
                Engine.wakeScreen(this)
                scheduleDim()
            }
            ModeType.CLOCK -> {
                stopShow()
                showOnly(clock)
                keepScreenOn(true); setBrightness(p.brightness)
                Engine.wakeScreen(this)
            }
            ModeType.OFF -> {
                stopShow()
                showOnly(black)
                keepScreenOn(false); setBrightness(1)
                // Let the black frame draw, then cut the display.
                ui.postDelayed({ goDark() }, 1500)
            }
        }
    }

    // ---------- native shows ----------

    private fun startShow(p: Preset) {
        stopShow()
        val interval = p.intervalSec * 1000L
        val show: Show = when (p.type) {
            ModeType.PHOTOS -> PhotoShowView(this, NasSource(p.url), interval)
            ModeType.PICSUM -> PhotoShowView(this, PicsumSource(), interval)
            ModeType.FLIP_CLOCK -> FlipClockView(this, p.lat, p.lon)
            else -> WireView(this)
        }
        val match = FrameLayout.LayoutParams.MATCH_PARENT
        showHost.addView(show.view, FrameLayout.LayoutParams(match, match))
        currentShow = show
        if (show is PhotoShowView) show.onSlide = { if (infoShown) refreshInfo() }
        shownKey = p.showKey()
        advanceMs = if (p.type.timed) interval else 0
        showOnly(showHost)
        restartAdvance()
    }

    private fun stopShow() {
        ui.removeCallbacks(advance)
        hideInfoPanel()
        currentShow?.stop()
        currentShow = null
        shownKey = null
        advanceMs = 0
        showHost.removeAllViews()
    }

    private val advance = object : Runnable {
        override fun run() {
            currentShow?.next()
            ui.postDelayed(this, advanceMs)
        }
    }

    private fun restartAdvance() {
        ui.removeCallbacks(advance)
        if (advanceMs > 0 && resumed && currentShow != null) ui.postDelayed(advance, advanceMs)
    }

    private fun handlePreview(i: Intent?) {
        val type = i?.getStringExtra(EXTRA_PREVIEW) ?: return
        i.removeExtra(EXTRA_PREVIEW)
        val t = runCatching { ModeType.valueOf(type.uppercase(Locale.ROOT)) }.getOrNull()
        previewPreset = t?.let {
            Preset(name = "Preview", type = it, url = i.getStringExtra("url") ?: "",
                intervalSec = i.getIntExtra("interval", 30).coerceAtLeast(5), brightness = 200)
        }
        previewUntil = System.currentTimeMillis() + PREVIEW_MS
        previewRev = Store.revision(this)
        Log.i(TAG, "preview: ${previewPreset?.type ?: "off"}")
        if (::showHost.isInitialized) apply(force = true)
    }

    private fun goDark() {
        if (shownType != ModeType.OFF) return
        if (!Engine.screenOff(this)) {
            Log.w(TAG, "device admin not active; relying on screen timeout")
        }
    }

    private val reloadRunnable = object : Runnable {
        override fun run() {
            if (shownType == ModeType.WEB && resumed) web.reload()
            val p = Store.load(this@MainActivity).preset(shownPresetId) ?: return
            if (p.reloadMinutes > 0) ui.postDelayed(this, p.reloadMinutes * 60_000L)
        }
    }

    /** Someone woke the screen during "off": show a dim clock briefly, then go dark again. */
    private fun startPeek() {
        if (peeking) return
        peeking = true
        showOnly(clock)
        keepScreenOn(true); setBrightness(40)
        ui.postDelayed(endPeek, PEEK_MS)
    }

    private val endPeek = Runnable {
        peeking = false
        apply(force = true)
    }

    // ---------- dimming a web page after a while without touches ----------

    private val dimRunnable = Runnable {
        if (shownType != ModeType.WEB || shownDimMin <= 0 || !resumed) return@Runnable
        Log.i(TAG, "no touches for ${shownDimMin}m; dimming")
        dimmed = true
        setBrightness(DIM_LEVEL)
    }

    /** (Re)starts the countdown to dimming, if the showing page has one. */
    private fun scheduleDim() {
        ui.removeCallbacks(dimRunnable)
        if (shownType == ModeType.WEB && shownDimMin > 0 && resumed) ui.postDelayed(dimRunnable, shownDimMin * 60_000L)
    }

    /** Back to full brightness and restart the countdown. */
    private fun undim() {
        if (dimmed) {
            dimmed = false
            if (shownType == ModeType.WEB) setBrightness(shownBrightness)
        }
        scheduleDim()
    }

    // ---------- touch: swipes for shows, tap outside closes the drawer ----------

    private var swipeX = 0f
    private var swipeY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var multiTouch = false
    private var downInDrawer = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            swallowTouch = dimmed
            undim()
            if (swallowTouch) wakeGrip()
        }
        if (swallowTouch) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) swallowTouch = false
            return true
        }
        if (peeking && ev.action == MotionEvent.ACTION_DOWN) {
            // Touch during a peek extends it.
            ui.removeCallbacks(endPeek)
            ui.postDelayed(endPeek, PEEK_MS)
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = ev.x; downY = ev.y; downAt = ev.eventTime; multiTouch = false
            downInDrawer = inDrawer(ev)
            ui.removeCallbacks(hideToolbar)   // don't close under a finger
            wakeGrip()
        }
        // Dragging the gripper must not count as a swipe on the show behind it.
        if (currentShow != null && !peeking && !downInDrawer) when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { swipeX = ev.x; swipeY = ev.y }
            MotionEvent.ACTION_UP -> onSwipe(ev.x - swipeX, ev.y - swipeY)
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> multiTouch = true
            MotionEvent.ACTION_UP -> if (drawerOpen && !downInDrawer) {
                val slop = 24 * resources.displayMetrics.density
                val tap = !multiTouch && ev.eventTime - downAt < TAP_MS &&
                    Math.abs(ev.x - downX) < slop && Math.abs(ev.y - downY) < slop
                if (tap) hideToolbar.run() else ui.postDelayed(hideToolbar, TOOLBAR_MS)
            } else if (drawerOpen) ui.postDelayed(hideToolbar, TOOLBAR_MS)
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun inDrawer(ev: MotionEvent): Boolean {
        val r = android.graphics.Rect()
        drawer.getHitRect(r)   // includes the slide offset
        if (r.contains(ev.x.toInt(), ev.y.toInt())) return true
        if (!infoShown) return false
        infoPanel.getHitRect(r)
        return r.contains(ev.x.toInt(), ev.y.toInt())
    }

    // ---------- slide-up toolbar with a gripper ----------

    private fun buildDrawer(): View {
        val d = resources.displayMetrics.density
        fun topRounded(r: Float, top: Int, bottom: Int) = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom)
        ).apply {
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setStroke((1 * d).toInt(), 0x1FFFFFFF)
        }
        grip = FrameLayout(this).apply {
            background = topRounded(16 * d, 0xE62A2F38.toInt(), 0xF01E2229.toInt())
            addView(View(context).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xCCFFFFFF.toInt()); cornerRadius = 3 * d
                }
            }, FrameLayout.LayoutParams((36 * d).toInt(), (4 * d).toInt(), Gravity.CENTER))
            setOnTouchListener(GripDrag())
        }
        toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((18 * d).toInt(), (14 * d).toInt(), (18 * d).toInt(), (12 * d).toInt())
            background = topRounded(26 * d, 0xF01E2229.toInt(), 0xF5121418.toInt())
        }
        drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            elevation = 12f
            addView(grip, LinearLayout.LayoutParams((96 * d).toInt(), (26 * d).toInt()).apply { bottomMargin = (-1 * d).toInt() })
            addView(toolbar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            // Closed means only the gripper peeks out above the bottom edge.
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (!drawerOpen && !dragging) translationY = toolbar.height.toFloat()
            }
        }
        buildToolbarButtons()
        ui.postDelayed(fadeGrip, GRIP_FADE_MS)
        return drawer
    }

    private var dragging = false

    /** Tap the gripper to toggle; drag it to pull the toolbar up or push it back down. */
    private inner class GripDrag : View.OnTouchListener {
        private var startRawY = 0f
        private var startT = 0f
        private var moved = false

        override fun onTouch(v: View, ev: MotionEvent): Boolean {
            val closedT = toolbar.height.toFloat()
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    drawer.animate().cancel()
                    if (!drawerOpen) buildToolbarButtons()
                    startRawY = ev.rawY; startT = drawer.translationY
                    moved = false; dragging = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.rawY - startRawY
                    if (Math.abs(dy) > 8 * resources.displayMetrics.density) moved = true
                    if (moved) drawer.translationY = (startT + dy).coerceIn(0f, closedT)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    val open = if (moved) drawer.translationY < closedT / 2 else !drawerOpen
                    if (open) openDrawer() else hideToolbar.run()
                }
            }
            return true
        }
    }

    private fun openDrawer() {
        drawerOpen = true
        drawer.animate().cancel()
        drawer.animate().translationY(0f).setDuration(260)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        ui.removeCallbacks(hideToolbar)
        ui.postDelayed(hideToolbar, TOOLBAR_MS)
        showInfoPanel()
    }

    /** Slides the toolbar back down so only the gripper shows. */
    private val hideToolbar = Runnable {
        drawerOpen = false
        hideInfoPanel()
        drawer.animate().cancel()
        drawer.animate().translationY(toolbar.height.toFloat()).setDuration(200)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f)).start()
        wakeGrip()
    }

    /** After a while without touches the closed gripper fades to a faint hint; any touch brings it back. */
    private val fadeGrip = Runnable {
        if (!drawerOpen) grip.animate().alpha(GRIP_DIM_ALPHA).setDuration(1200).start()
    }

    private fun wakeGrip() {
        grip.animate().cancel()
        grip.alpha = 1f
        ui.removeCallbacks(fadeGrip)
        ui.postDelayed(fadeGrip, GRIP_FADE_MS)
    }

    // ---------- photo details panel ----------

    private fun buildInfoPanel(): View {
        val d = resources.displayMetrics.density
        infoPanel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((22 * d).toInt(), (16 * d).toInt(), (22 * d).toInt(), (16 * d).toInt())
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xF01E2229.toInt(), 0xF5121418.toInt())
            ).apply { cornerRadius = 20 * d; setStroke((1 * d).toInt(), 0x1FFFFFFF) }
            elevation = 12f
            visibility = View.GONE
            isClickable = true   // touches on the panel don't reach the show behind it
        }
        return infoPanel
    }

    /** Shows the panel above the open toolbar when the show on screen is one with photo details. */
    private fun showInfoPanel() {
        val show = currentShow as? PhotoShowView ?: return
        if (!show.hasInfo || show.current.isEmpty()) return
        val d = resources.displayMetrics.density
        (infoPanel.layoutParams as FrameLayout.LayoutParams).bottomMargin = drawer.height + (12 * d).toInt()
        infoPanel.requestLayout()
        if (!infoShown) {
            infoShown = true
            infoPanel.animate().cancel()
            infoPanel.alpha = 0f
            infoPanel.translationY = 16 * d
            infoPanel.visibility = View.VISIBLE
            infoPanel.animate().alpha(1f).translationY(0f).setDuration(240)
                .setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        }
        refreshInfo()
    }

    private fun hideInfoPanel() {
        ui.removeCallbacks(showInfoLoading)
        if (!infoShown) return
        infoShown = false
        infoPanel.animate().cancel()
        infoPanel.animate().alpha(0f).setDuration(160).withEndAction {
            if (!infoShown) { infoPanel.visibility = View.GONE; infoPanel.removeAllViews() }
        }.start()
    }

    /** "Loading" only appears when the lookup is slow, so cached details don't flicker. */
    private val showInfoLoading = Runnable { if (infoShown) fillInfoPanel(null, 1) }

    private fun refreshInfo() {
        val show = currentShow as? PhotoShowView ?: return
        ui.removeCallbacks(showInfoLoading)
        ui.postDelayed(showInfoLoading, 250)
        show.details { infos ->
            ui.removeCallbacks(showInfoLoading)
            if (infoShown && currentShow === show) fillInfoPanel(infos, infos.size)
        }
    }

    /** One column per photo on screen; [infos] null means still loading. */
    private fun fillInfoPanel(infos: List<PhotoInfo?>?, count: Int) {
        val d = resources.displayMetrics.density
        infoPanel.removeAllViews()
        val colWidth = ((if (count > 1) 340 else 520) * d).toInt()
        for (i in 0 until count) {
            if (i > 0) infoPanel.addView(View(this).apply { setBackgroundColor(0x24FFFFFF) },
                LinearLayout.LayoutParams((1 * d).toInt(), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                    setMargins((18 * d).toInt(), 0, (18 * d).toInt(), 0)
                })
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val info = infos?.getOrNull(i)
            when {
                infos == null -> col.addView(infoText("Loading photo details…", 15f, 0x99FFFFFF.toInt(), colWidth))
                info == null -> col.addView(infoText("No details for this photo", 15f, 0x99FFFFFF.toInt(), colWidth))
                else -> fillInfoColumn(col, info, colWidth)
            }
            infoPanel.addView(col, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun fillInfoColumn(col: LinearLayout, info: PhotoInfo, width: Int) {
        val d = resources.displayMetrics.density
        val title = info.date?.let { SimpleDateFormat("EEEE d MMMM yyyy", Locale.getDefault()).format(it) }
            ?: info.fileName ?: "Unknown date"
        col.addView(infoText(title + if (info.favorite) "  ♥" else "", 20f, Color.WHITE, width).apply {
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        })
        info.date?.let {
            col.addView(infoText(SimpleDateFormat("HH:mm", Locale.getDefault()).format(it) + "  ·  " + yearsAgo(it),
                14f, 0x99FFFFFF.toInt(), width))
        }
        val rows = listOf(
            R.drawable.ic_folder to info.folder?.replace("/", "  ›  "),
            R.drawable.ic_place to info.place,
            R.drawable.ic_person to info.people.takeIf { it.isNotEmpty() }?.joinToString(", "),
            R.drawable.ic_camera to info.camera,
        )
        var first = true
        for ((icon, value) in rows) {
            if (value == null) continue
            col.addView(infoText(value, 15f, 0xFFDDE3EA.toInt(), width).apply {
                val dr = getDrawable(icon)!!.mutate()
                dr.setTint(0x99FFFFFF.toInt())
                val sz = (18 * d).toInt()
                dr.setBounds(0, 0, sz, sz)
                setCompoundDrawablesRelative(dr, null, null, null)
                compoundDrawablePadding = (10 * d).toInt()
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, ((if (first) 12 else 6) * d).toInt(), 0, 0)
            })
            first = false
        }
        info.description?.let {
            col.addView(infoText(it, 15f, 0xFFDDE3EA.toInt(), width).apply {
                setTypeface(typeface, android.graphics.Typeface.ITALIC)
                setPadding(0, (8 * d).toInt(), 0, 0)
            })
        }
        if (info.date != null && info.fileName != null) {
            col.addView(infoText(info.fileName, 12f, 0x66FFFFFF, width).apply { setPadding(0, (10 * d).toInt(), 0, 0) })
        }
    }

    private fun infoText(text: String, size: Float, color: Int, maxW: Int) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        maxWidth = maxW
        maxLines = 3
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** One button per slideshow, Home Assistant, the intercom, guest Wi-Fi and settings. Rebuilt each time so settings edits show up. */
    private fun buildToolbarButtons() {
        toolbar.removeAllViews()
        val cfg = Store.load(this)
        for (t in SHOW_ORDER) {
            val configured = configuredShow(cfg, t)
            if (t == ModeType.PHOTOS && configured == null) continue   // no photo service to ask
            val p = configured ?: Preset(name = t.label, type = t, brightness = shownBrightness, intervalSec = shownIntervalSec)
            val (icon, caption) = when (t) {
                ModeType.PHOTOS -> R.drawable.ic_photo to "Photos"
                ModeType.PICSUM -> R.drawable.ic_collections to "Picsum"
                ModeType.FLIP_CLOCK -> R.drawable.ic_clock to "Clock"
                else -> R.drawable.ic_wire to "Wireframe"
            }
            addToolbarButton(icon, caption, active = shownType == t) { showManually(p) }
        }
        addToolbarDivider()
        val ha = homeAssistant(cfg)
        if (ha != null) {
            addToolbarButton(R.drawable.ic_home, "Home", active = shownType == ModeType.WEB && shownUrl == ha.url) { showManually(ha) }
        }
        val intercom = Preset(id = "intercom", name = "Intercom", type = ModeType.WEB, url = INTERCOM_URL,
            brightness = ha?.brightness ?: shownBrightness)
        addToolbarButton(R.drawable.ic_videocam, "Intercom", active = shownType == ModeType.WEB && shownUrl == INTERCOM_URL) { showManually(intercom) }
        // The photo service also serves the guest Wi-Fi QR code (home LAN only).
        val service = configuredShow(cfg, ModeType.PHOTOS)?.url?.trimEnd('/')
        if (service != null) {
            val wifi = Preset(id = WIFI_ID, name = "Wi-Fi", type = ModeType.WEB, url = "$service/wifi",
                brightness = ha?.brightness ?: shownBrightness)
            addToolbarButton(R.drawable.ic_wifi, "Wi-Fi", active = shownType == ModeType.WEB && shownUrl == wifi.url) { showManually(wifi) }
        }
        addToolbarDivider()
        addToolbarButton(R.drawable.ic_settings, "Settings", active = false) { hideToolbar.run(); openSettings() }
        addToolbarButton(R.drawable.ic_power, "Off", active = false) { hideToolbar.run(); turnOffNow() }
    }

    /** A round icon with a small caption under it; the showing mode gets the accent fill. */
    private fun addToolbarButton(iconRes: Int, caption: String, active: Boolean, onClick: () -> Unit) {
        val d = resources.displayMetrics.density
        val size = (58 * d).toInt()
        fun circle(vararg colors: Int) = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
            if (colors.size == 1) intArrayOf(colors[0], colors[0]) else colors
        ).apply { shape = android.graphics.drawable.GradientDrawable.OVAL }
        val icon = android.widget.ImageView(this).apply {
            setImageResource(iconRes)
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            val pad = (16 * d).toInt()
            setPadding(pad, pad, pad, pad)
            setColorFilter(if (active) Color.WHITE else 0xFFDDE3EA.toInt())
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), circle(0x59FFFFFF))
                addState(intArrayOf(),
                    if (active) circle(0xFF4F8CFF.toInt(), 0xFF7A5CFA.toInt()) else circle(0x17FFFFFF))
            }
            isDuplicateParentStateEnabled = true
        }
        val label = TextView(this).apply {
            text = caption
            textSize = 12f
            letterSpacing = 0.04f
            setTextColor(if (active) Color.WHITE else 0x99FFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, (6 * d).toInt(), 0, 0)
        }
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(icon, LinearLayout.LayoutParams(size, size))
            addView(label)
            isClickable = true
            setOnClickListener { onClick() }
        }
        toolbar.addView(b, LinearLayout.LayoutParams((78 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun addToolbarDivider() {
        val d = resources.displayMetrics.density
        toolbar.addView(View(this).apply { setBackgroundColor(0x24FFFFFF) },
            LinearLayout.LayoutParams((1 * d).toInt(), (44 * d).toInt()).apply {
                setMargins((10 * d).toInt(), 0, (10 * d).toInt(), (18 * d).toInt())
            })
    }

    private fun configuredShow(cfg: Config, t: ModeType) =
        cfg.presets.firstOrNull { it.type == t && (t != ModeType.PHOTOS || it.url.isNotBlank()) }

    /** The first configured web page that isn't the intercom. */
    private fun homeAssistant(cfg: Config) =
        cfg.presets.firstOrNull { it.type == ModeType.WEB && it.url.isNotBlank() && it.url.trimEnd('/') != INTERCOM_URL }

    /**
     * Show [p] from scratch until the next scheduled switch: native shows restart,
     * web pages reload their start URL with a fresh Back history.
     */
    private fun showManually(p: Preset) {
        hideToolbar.run()
        if (peeking) { peeking = false; ui.removeCallbacks(endPeek) }
        previewPreset = p
        previewUntil = Schedule.state(Store.load(this)).nextAt ?: Long.MAX_VALUE
        previewRev = Store.revision(this)
        ui.removeCallbacks(endWifi)
        if (p.id == WIFI_ID) {
            previewUntil = minOf(previewUntil, System.currentTimeMillis() + WIFI_SHOW_MS)
            ui.postDelayed(endWifi, WIFI_SHOW_MS)
        }
        Log.i(TAG, "toolbar: ${p.name} (${p.type}) until ${if (p.id == WIFI_ID) "a minute has passed" else "next switch"}")
        if (p.type == ModeType.WEB) clearHistoryOnLoad = true
        apply(force = true)
    }

    /** Back to the schedule when the Wi-Fi page's minute is up ([apply] sees the preview has expired). */
    private val endWifi = Runnable {
        if (previewPreset?.id == WIFI_ID) { previewUntil = 0; apply(force = false) }
    }

    /** Left/right: next/previous photo or scene. Down: restart the show. (Up is left to the toolbar gripper.) */
    private fun onSwipe(dx: Float, dy: Float) {
        val show = currentShow ?: return
        if (maxOf(Math.abs(dx), Math.abs(dy)) < 50 * resources.displayMetrics.density) return
        when {
            Math.abs(dx) > Math.abs(dy) -> if (dx < 0) show.next() else show.prev()
            dy > 0 -> apply(force = true)
            else -> return   // swipe up does nothing
        }
        restartAdvance()
    }


    /**
     * Cuts the display without changing the mode: waking the frame (power button, or the next
     * scheduled switch) shows the same thing again.
     */
    private fun turnOffNow() {
        Log.i(TAG, "toolbar: screen off")
        // Let the toolbar finish sliding away before the display goes.
        ui.postDelayed({
            if (!Engine.screenOff(this)) {
                android.widget.Toast.makeText(this, "Can't turn the screen off: device admin not active", android.widget.Toast.LENGTH_LONG).show()
            }
        }, 300)
    }

    private fun openSettings() {
        val pin = Store.load(this).pin
        if (pin.isBlank()) {
            startActivity(Intent(this, SettingsActivity::class.java)); return
        }
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            gravity = Gravity.CENTER
        }
        AlertDialog.Builder(this)
            .setTitle("PIN")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                if (input.text.toString() == pin) startActivity(Intent(this, SettingsActivity::class.java))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- web ----------

    private inner class FrameWebClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = false

        override fun onPageFinished(view: WebView, url: String?) {
            if (clearHistoryOnLoad) { clearHistoryOnLoad = false; view.clearHistory() }
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            if (Store.load(this@MainActivity).allowInsecureSsl) handler.proceed() else handler.cancel()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            Log.w(TAG, "page error ${error.errorCode} ${error.description}; retrying in 30s")
            ui.postDelayed({
                if (shownType == ModeType.WEB && shownUrl != null) view.loadUrl(shownUrl!!)
            }, 30_000)
        }
    }
}

/** Large, simple clock with date. */
class ClockView(ctx: Context) : LinearLayout(ctx) {
    private val time = TextView(ctx).apply {
        setTextColor(0xFFE0E0E0.toInt()); textSize = 160f; gravity = Gravity.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-thin", android.graphics.Typeface.NORMAL)
    }
    private val date = TextView(ctx).apply {
        setTextColor(0xFF9E9E9E.toInt()); textSize = 34f; gravity = Gravity.CENTER
    }
    private val tick = object : Runnable {
        override fun run() {
            val now = Date()
            time.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(now)
            date.text = SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(now)
            postDelayed(this, 1000)
        }
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(Color.BLACK)
        addView(time); addView(date)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(tick) }
    override fun onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow() }
}

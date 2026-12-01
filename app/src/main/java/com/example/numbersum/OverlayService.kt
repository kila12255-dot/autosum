package com.example.numbersum

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.max
import kotlin.math.min

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var vDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private val lock = Any()
    private var latest: Image? = null
    private val bgThread = HandlerThread("capture").apply { start() }
    private val bg by lazy { Handler(bgThread.looper) }
    private val mainHandler = Handler(Looper.getMainLooper())

    private var screenW = 0
    private var screenH = 0
    private lateinit var panel: LinearLayout
    private lateinit var panelLp: WindowManager.LayoutParams
    private lateinit var resultView: TextView
    private lateinit var autoBtn: TextView
    private lateinit var frameView: FrameLayout
    private lateinit var frameLp: WindowManager.LayoutParams
    private val chips = ArrayList<TextView>()
    private var adjusting = false
    private lateinit var handleBtn: TextView
    private val hideWhenCollapsed = ArrayList<View>()
    private var collapsed = false
    private val alphaLevels = intArrayOf(100, 80, 60, 40, 20, 0)
    private var alphaPct = 80
    @Volatile private var auto = false
    private var uiScale = 1f
    private var lastHash = 0L
    @Volatile private var lastShown = ""
    private val prefs by lazy { getSharedPreferences("frame", MODE_PRIVATE) }

    /** 自動モード: 0.3秒ごとに枠の中を読み、変化があったときだけ表示を更新する */
    private val autoTick: Runnable = object : Runnable {
        override fun run() {
            if (!auto) return
            if (!adjusting) autoOnce()
            bg.postDelayed(this, 300)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || projection != null) return START_NOT_STICKY
        startAsForeground()

        val code = intent.getIntExtra("code", 0)
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra("data", Intent::class.java) else intent.getParcelableExtra("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mpm.getMediaProjection(code, data)
        if (p == null) { stopSelf(); return START_NOT_STICKY }
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, mainHandler)

        val r = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 3)
        reader = r
        r.setOnImageAvailableListener({ ir ->
            val img = try { ir.acquireLatestImage() } catch (e: Exception) { null }
            if (img != null) synchronized(lock) { latest?.close(); latest = img }
        }, bg)
        vDisplay = p.createVirtualDisplay(
            "numbersum", screenW, screenH, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
        )

        addOverlays()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("ns", "数字合計", NotificationManager.IMPORTANCE_LOW))
        val n: Notification = Notification.Builder(this, "ns")
            .setContentTitle("数字合計を実行中")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun newLp(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private fun chipBg(active: Boolean) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(if (active) Color.argb(230, 20, 140, 70) else Color.argb(210, 30, 60, 160))
    }

    private fun chip(label: String): TextView {
        val t = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = chipBg(false)
        }
        chips.add(t)
        return t
    }

    /** ボタンと結果表示の大きさを、uiScale に合わせる */
    private fun applyScale() {
        val d = resources.displayMetrics.density
        val size = (44 * uiScale * d).toInt()
        val m = (6 * uiScale * d).toInt()
        for (c in chips) {
            c.layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = m; bottomMargin = m }
            c.textSize = 18f * uiScale
        }
        resultView.textSize = 16f * uiScale
        if (panel.isAttachedToWindow) wm.updateViewLayout(panel, panelLp)
    }

    private fun setScale(v: Float) {
        uiScale = (Math.round(v * 10f) / 10f).coerceIn(0.6f, 1.8f)
        prefs.edit().putFloat("scale", uiScale).apply()
        applyScale()
    }

    private fun addOverlays() {
        uiScale = prefs.getFloat("scale", 1f).coerceIn(0.6f, 1.8f)
        alphaPct = prefs.getInt("alpha", 80)
        collapsed = prefs.getBoolean("collapsed", false)

        // ---- 読み取り範囲の枠（初期位置は画面に対する割合）----
        val l = prefs.getFloat("l", 0.31f)
        val t = prefs.getFloat("t", 0.37f)
        val r = prefs.getFloat("r", 0.64f)
        val b = prefs.getFloat("b", 0.575f)
        frameLp = newLp(((r - l) * screenW).toInt(), ((b - t) * screenH).toInt()).apply {
            x = (l * screenW).toInt(); y = (t * screenH).toInt()
        }
        frameView = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(40, 255, 0, 0)); setStroke(dp(2), Color.RED)
            }
            visibility = View.GONE
        }
        val grip = View(this).apply { setBackgroundColor(Color.RED) }
        frameView.addView(grip, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.BOTTOM or Gravity.END))

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        frameView.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = frameLp.x; startY = frameLp.y }
                MotionEvent.ACTION_MOVE -> {
                    frameLp.x = startX + (e.rawX - downX).toInt()
                    frameLp.y = startY + (e.rawY - downY).toInt()
                    wm.updateViewLayout(frameView, frameLp)
                }
                MotionEvent.ACTION_UP -> saveFrame()
            }
            true
        }
        var gDownX = 0f; var gDownY = 0f; var startW = 0; var startH = 0
        grip.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { gDownX = e.rawX; gDownY = e.rawY; startW = frameLp.width; startH = frameLp.height }
                MotionEvent.ACTION_MOVE -> {
                    frameLp.width = max(dp(60), startW + (e.rawX - gDownX).toInt())
                    frameLp.height = max(dp(60), startH + (e.rawY - gDownY).toInt())
                    wm.updateViewLayout(frameView, frameLp)
                }
                MotionEvent.ACTION_UP -> saveFrame()
            }
            true
        }
        wm.addView(frameView, frameLp)

        // ---- ボタンと結果表示 ----
        handleBtn = chip("≡")
        val calcBtn = chip("Σ")
        autoBtn = chip("自")
        val frameBtn = chip("枠")
        val minusBtn = chip("－")
        val plusBtn = chip("＋")
        val alphaBtn = chip("透")
        val closeBtn = chip("×")
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(handleBtn); addView(calcBtn); addView(autoBtn); addView(frameBtn)
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(minusBtn); addView(plusBtn); addView(alphaBtn); addView(closeBtn)
        }
        hideWhenCollapsed.addAll(listOf(calcBtn, autoBtn, frameBtn, row2))
        resultView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
            setOnClickListener { visibility = View.GONE }
        }
        applyAlpha()
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(row1); addView(row2); addView(resultView)
        }
        panelLp = newLp(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            x = dp(8); y = dp(120)
        }

        // ≡ : ドラッグで移動、タップで折りたたみ／展開
        var pDownX = 0f; var pDownY = 0f; var pStartX = 0; var pStartY = 0; var pMoved = false
        handleBtn.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    pDownX = e.rawX; pDownY = e.rawY; pStartX = panelLp.x; pStartY = panelLp.y; pMoved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - pDownX
                    val dy = e.rawY - pDownY
                    if (pMoved || dx * dx + dy * dy > (dp(8) * dp(8)).toFloat()) {
                        pMoved = true
                        panelLp.x = pStartX + dx.toInt()
                        panelLp.y = pStartY + dy.toInt()
                        wm.updateViewLayout(panel, panelLp)
                    }
                }
                MotionEvent.ACTION_UP -> if (!pMoved) setCollapsed(!collapsed)
            }
            true
        }
        calcBtn.setOnClickListener { calc() }
        autoBtn.setOnClickListener { setAuto(!auto) }
        frameBtn.setOnClickListener { setAdjusting(!adjusting) }
        minusBtn.setOnClickListener { setScale(uiScale - 0.1f) }
        plusBtn.setOnClickListener { setScale(uiScale + 0.1f) }
        alphaBtn.setOnClickListener { cycleAlpha() }
        closeBtn.setOnClickListener { stopSelf() }
        wm.addView(panel, panelLp)
        applyScale()
        setCollapsed(collapsed)
    }

    /** 折りたたみ中は ≡（▶）だけを残す。結果の表示はそのまま出る */
    private fun setCollapsed(on: Boolean) {
        collapsed = on
        prefs.edit().putBoolean("collapsed", on).apply()
        for (v in hideWhenCollapsed) v.visibility = if (on) View.GONE else View.VISIBLE
        handleBtn.text = if (on) "▶" else "≡"
        if (panel.isAttachedToWindow) wm.updateViewLayout(panel, panelLp)
    }

    private fun applyAlpha() {
        resultView.setBackgroundColor(Color.argb(alphaPct * 255 / 100, 0, 0, 0))
    }

    /** 結果の背景の濃さを 100 → 80 → 60 → 40 → 20 → 0 → 100 … と切り替える */
    private fun cycleAlpha() {
        val i = alphaLevels.indexOf(alphaPct)
        alphaPct = alphaLevels[(i + 1) % alphaLevels.size]
        prefs.edit().putInt("alpha", alphaPct).apply()
        applyAlpha()
        Toast.makeText(this, "結果の背景の濃さ $alphaPct%", Toast.LENGTH_SHORT).show()
    }

    private fun setAdjusting(on: Boolean) {
        adjusting = on
        frameView.visibility = if (on) View.VISIBLE else View.GONE
    }

    private fun setAuto(on: Boolean) {
        auto = on
        autoBtn.background = chipBg(on)
        bg.removeCallbacks(autoTick)
        if (on) {
            if (adjusting) setAdjusting(false)
            lastHash = 0L
            lastShown = ""
            bg.post(autoTick)
        }
    }

    private fun saveFrame() {
        prefs.edit()
            .putFloat("l", frameLp.x / screenW.toFloat())
            .putFloat("t", frameLp.y / screenH.toFloat())
            .putFloat("r", (frameLp.x + frameLp.width) / screenW.toFloat())
            .putFloat("b", (frameLp.y + frameLp.height) / screenH.toFloat())
            .apply()
    }

    private fun show(msg: String) {
        resultView.text = msg
        resultView.visibility = View.VISIBLE
    }

    private fun calc() {
        if (adjusting) {
            setAdjusting(false)
            Toast.makeText(this, "枠を隠しました。もう一度 Σ を押してください", Toast.LENGTH_SHORT).show()
            return
        }
        val x = frameLp.x; val y = frameLp.y; val w = frameLp.width; val h = frameLp.height
        bg.post {
            val crop = grabCrop(x, y, w, h)
            if (crop == null) {
                mainHandler.post { show("画面をまだ取得できていません。少し待って、もう一度押してください") }
                return@post
            }
            val msg = DigitReader.read(crop)
            lastShown = msg
            mainHandler.post { show(msg) }
        }
    }

    /** 自動モードの1回ぶん。枠の中が変わっていて、結果も変わったときだけ表示を更新する */
    private fun autoOnce() {
        val crop = grabCrop(frameLp.x, frameLp.y, frameLp.width, frameLp.height) ?: return
        val hash = quickHash(crop)
        if (hash == lastHash) return
        lastHash = hash
        val r = DigitReader.readDetailed(crop)
        // 数字が2つ未満、または読めない文字があるときは「読み取りなし」として扱い、結果の表示を隠す
        val msg = if (r.count < 2 || r.unknown) DigitReader.NONE else r.text
        if (msg == lastShown) return
        lastShown = msg
        mainHandler.post {
            if (msg == DigitReader.NONE) resultView.visibility = View.GONE else show(msg)
        }
    }

    private fun quickHash(b: Bitmap): Long {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        var hash = 1125899906842597L
        var i = 0
        while (i < px.size) {
            hash = 31 * hash + px[i]
            i += 2
        }
        return hash
    }

    /** 最新フレームから、枠の範囲だけを切り出す（必要な行だけを読むので軽い） */
    private fun grabCrop(x: Int, y: Int, w: Int, h: Int): Bitmap? {
        return try {
            synchronized(lock) {
                val img = latest ?: return@synchronized null
                val p = img.planes[0]
                val rowStride = p.rowStride
                val rowPx = rowStride / p.pixelStride
                val cx = x.coerceIn(0, screenW - 1)
                val cy = y.coerceIn(0, screenH - 2)
                val cw = max(1, min(w, screenW - cx))
                val ch = max(1, min(h, screenH - 1 - cy))
                val buf = p.buffer
                buf.position(cy * rowStride)
                val strip = Bitmap.createBitmap(rowPx, ch, Bitmap.Config.ARGB_8888)
                strip.copyPixelsFromBuffer(buf)
                val out = Bitmap.createBitmap(strip, cx, 0, cw, ch)
                if (out !== strip) strip.recycle()
                out
            }
        } catch (e: Exception) { null }
    }

    override fun onDestroy() {
        auto = false
        bg.removeCallbacksAndMessages(null)
        try { wm.removeView(panel) } catch (e: Exception) { }
        try { wm.removeView(frameView) } catch (e: Exception) { }
        vDisplay?.release()
        reader?.close()
        synchronized(lock) { latest?.close(); latest = null }
        projection?.stop()
        bgThread.quitSafely()
        super.onDestroy()
    }
}

package com.pinzone.overlay

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.DisplayMetrics
import android.util.Log
import android.view.*
import android.widget.*
import androidx.core.app.NotificationCompat
import rikka.shizuku.Shizuku
import kotlin.math.hypot

class OverlayService : Service() {

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private lateinit var overlay: OverlayView
    private lateinit var wm: WindowManager

    private lateinit var menuRoot: FrameLayout
    private lateinit var menuBtn: TextView
    private lateinit var panel: LinearLayout
    private lateinit var tabEsp: TextView
    private lateinit var tabAim: TextView
    private lateinit var espPage: LinearLayout
    private lateinit var aimPage: LinearLayout

    private lateinit var boxToggle: Button
    private lateinit var skelToggle: Button
    private lateinit var lineToggle: Button
    private lateinit var wallToggle: Button
    private lateinit var espFovSeek: SeekBar
    private lateinit var espDistSeek: SeekBar
    private lateinit var espFovLabel: TextView
    private lateinit var espDistLabel: TextView
    private lateinit var uiScaleSeek: SeekBar
    private lateinit var uiScaleLabel: TextView
    private lateinit var espScaleSeek: SeekBar
    private lateinit var espScaleLabel: TextView

    private lateinit var aimToggle: Button
    private lateinit var aimFovSeek: SeekBar
    private lateinit var aimDistSeek: SeekBar
    private lateinit var aimFovLabel: TextView
    private lateinit var aimDistLabel: TextView

    private var menuExpanded = false
    private var currentTab = 0

    private var sw = 0
    private var sh = 0

    @Volatile private var boxOn = true
    @Volatile private var skelOn = true
    @Volatile private var lineOn = true
    @Volatile private var wallOn = false   // «сквозь стены» — мягкий фильтр

    // Базовый порог белого (для дальней дистанции)
    private val whiteVMin = 120f
    private val whiteSMax = 95f
    private val minWhiteArea = 12
    private val minWhiteBox = 8f

    private var aimFovPx = 360f
    private var espFovFactor = 1.6f       // 160% — почти весь экран
    private var aimDistM = 120f
    private var espDistM = 400f           // 400 м
    private var uiScale = 1.0f
    private var espScale = 1.0f

    @Volatile private var aimOn = false
    @Volatile private var espOn = true

    private var debugText = "init"
    private var lastDebugTime = 0L
    private var lastWhitePixels = 0
    private var lastBoxes = 0
    private var shizukuOk = false
    private var injectErrors = 0

    private var steering = false
    private var lastTx = 0f
    private var lastTy = 0f

    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification())

        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        sw = dm.widthPixels
        sh = dm.heightPixels

        aimFovPx = sh * 0.30f

        overlay = OverlayView(this)
        wm.addView(overlay, WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT))

        buildMenu()

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)

        val w = 720
        val h = (sh * (w.toFloat() / sw)).toInt()
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        vd = projection?.createVirtualDisplay(
            "cap", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader?.surface, null, handler)

        reader?.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val bmp = toBitmap(img)
                val boxes = if (espOn) findEnemies(bmp) else emptyList()
                overlay.boxes = boxes
                overlay.aimOn = aimOn
                overlay.debugText = debugText
                overlay.postInvalidate()
                if (aimOn) steerToNearest(boxes)
            } finally {
                img.close()
            }
        }, handler)

        return START_STICKY
    }

    // ===== МЕНЮ =====

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density * uiScale).toInt()

    private fun label(t: String): TextView = TextView(this).apply {
        text = t
        setTextColor(Color.WHITE)
        textSize = 13f * uiScale
    }

    private fun seek(max: Int, progress: Int, onChange: (Int) -> Unit): SeekBar =
        SeekBar(this).apply {
            this.max = max
            this.progress = progress
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                private var last = progress
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    if (p != last) { last = p; onChange(p) }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }

    private fun toggleBtn(textOn: String, textOff: String, initial: Boolean, onChange: (Boolean) -> Unit): Button =
        Button(this).apply {
            text = if (initial) textOn else textOff
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor(if (initial) "#00B400" else "#C80000"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val newState = !(tag as Boolean)
                tag = newState
                text = if (newState) textOn else textOff
                setBackgroundColor(Color.parseColor(if (newState) "#00B400" else "#C80000"))
                onChange(newState)
            }
            tag = initial
        }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildMenu() {
        menuRoot = FrameLayout(this)

        menuBtn = TextView(this).apply {
            text = "C"
            setTextColor(Color.WHITE)
            textSize = 20f * uiScale
            gravity = Gravity.CENTER
            val size = dp(56)
            layoutParams = FrameLayout.LayoutParams(size, size)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.parseColor("#CC1E1E1E"))
                setStroke(dp(2), Color.parseColor("#FF4444"))
            }
        }

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#E0121212"))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            visibility = View.INVISIBLE
            alpha = 0f
        }
        panel.layoutParams = FrameLayout.LayoutParams(
            dp(300).coerceAtLeast(dp(260)), FrameLayout.LayoutParams.WRAP_CONTENT)

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabEsp = TextView(this).apply {
            text = "ESP"
            setTextColor(Color.WHITE)
            textSize = 15f * uiScale
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { switchTab(0) }
        }
        tabAim = TextView(this).apply {
            text = "AIM"
            setTextColor(Color.WHITE)
            textSize = 15f * uiScale
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { switchTab(1) }
        }
        tabRow.addView(tabEsp); tabRow.addView(tabAim)
        panel.addView(tabRow)

        // === ESP ===
        espPage = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val espFuncRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        boxToggle = toggleBtn("Box ON", "Box OFF", true) { boxOn = it; overlay.invalidate() }
        skelToggle = toggleBtn("Skel ON", "Skel OFF", true) { skelOn = it; overlay.invalidate() }
        lineToggle = toggleBtn("Line ON", "Line OFF", true) { lineOn = it; overlay.invalidate() }
        wallToggle = toggleBtn("Wall ON", "Wall OFF", false) { wallOn = it; overlay.invalidate() }
        espFuncRow.addView(boxToggle); espFuncRow.addView(skelToggle)
        espFuncRow.addView(lineToggle); espFuncRow.addView(wallToggle)
        espPage.addView(espFuncRow)

        espFovLabel = label("ESP FOV: 160%")
        espFovSeek = seek(400, 160) { p ->
            espFovFactor = (p + 50) / 100f
            espFovLabel.text = "ESP FOV: ${p + 50}%"
        }
        espPage.addView(espFovLabel); espPage.addView(espFovSeek)

        espDistLabel = label("ESP дист: 400 м")
        espDistSeek = seek(400, 400) { p ->
            espDistM = p.toFloat()
            espDistLabel.text = "ESP дист: $p м"
        }
        espPage.addView(espDistLabel); espPage.addView(espDistSeek)

        uiScaleLabel = label("Размер UI: 100%")
        uiScaleSeek = seek(100, 50) { p ->
            uiScale = (p + 50) / 100f
            uiScaleLabel.text = "Размер UI: ${p + 50}%"
        }
        espPage.addView(uiScaleLabel); espPage.addView(uiScaleSeek)

        espScaleLabel = label("Размер ESP: 100%")
        espScaleSeek = seek(150, 50) { p ->
            espScale = (p + 50) / 100f
            espScaleLabel.text = "Размер ESP: ${p + 50}%"
        }
        espPage.addView(espScaleLabel); espPage.addView(espScaleSeek)

        // === AIM ===
        aimPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        aimToggle = toggleBtn("AIM ON", "AIM OFF", false) {
            aimOn = it; overlay.aimOn = it; overlay.invalidate(); if (!it) releaseSteer()
        }
        aimToggle.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        aimPage.addView(aimToggle)

        aimFovLabel = label("AIM FOV: 360")
        aimFovSeek = seek(360, 360) { p ->
            aimFovPx = p * sh * 0.0025f
            aimFovLabel.text = "AIM FOV: $p"
        }
        aimPage.addView(aimFovLabel); aimPage.addView(aimFovSeek)

        aimDistLabel = label("Аим дист: 120 м")
        aimDistSeek = seek(150, 120) { p ->
            aimDistM = p.toFloat()
            aimDistLabel.text = "Аим дист: $p м"
        }
        aimPage.addView(aimDistLabel); aimPage.addView(aimDistSeek)

        panel.addView(espPage); panel.addView(aimPage)
        menuRoot.addView(panel); menuRoot.addView(menuBtn)

        switchTab(0)

        var downX = 0f; var downY = 0f
        var startX = 0f; var startY = 0f
        var moved = false
        val dragThreshold = dp(8).toFloat()

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24; y = 160
        }

        menuBtn.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = lp.x.toFloat(); startY = lp.y.toFloat()
                    moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (!moved && hypot(dx, dy) > dragThreshold) moved = true
                    if (moved) {
                        lp.x = (startX + dx).toInt(); lp.y = (startY + dy).toInt()
                        wm.updateViewLayout(menuRoot, lp)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) { menuExpanded = !menuExpanded; animatePanel(menuExpanded) }
                    true
                }
                else -> false
            }
        }

        wm.addView(menuRoot, lp)
    }

    private fun switchTab(tab: Int) {
        currentTab = tab
        if (tab == 0) {
            espPage.visibility = View.VISIBLE; aimPage.visibility = View.GONE
            tabEsp.setBackgroundColor(Color.parseColor("#33FFFFFF")); tabAim.setBackgroundColor(Color.TRANSPARENT)
        } else {
            espPage.visibility = View.GONE; aimPage.visibility = View.VISIBLE
            tabAim.setBackgroundColor(Color.parseColor("#33FFFFFF")); tabEsp.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    private fun animatePanel(show: Boolean) {
        if (show) {
            panel.visibility = View.VISIBLE
            panel.alpha = 0f
            panel.translationY = -dp(16).toFloat()
            android.animation.ObjectAnimator.ofFloat(panel, "alpha", 0f, 1f).setDuration(160).start()
            android.animation.ObjectAnimator.ofFloat(panel, "translationY", -dp(16).toFloat(), 0f).setDuration(160).start()
        } else {
            val anim = android.animation.ObjectAnimator.ofFloat(panel, "alpha", panel.alpha, 0f).setDuration(120)
            anim.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!menuExpanded) panel.visibility = View.INVISIBLE
                }
            })
            anim.start()
        }
    }

    // ===== ЗАХВАТ =====

    private fun toBitmap(img: Image): Bitmap {
        val p = img.planes[0]; val buf = p.buffer
        val bmp = Bitmap.createBitmap(
            img.width + (p.rowStride - p.pixelStride * img.width) / p.pixelStride,
            img.height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buf)
        return Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
    }

    // ===== ДЕТЕКТОР — расширенный на 400 м и мягкий фильтр =====

    private fun findEnemies(bmp: Bitmap): List<RectF> {
        val hsv = FloatArray(3)
        val res = mutableListOf<RectF>()
        val step = 2 // мельче шаг — ловим мелкие силуэты вдали
        val mapW = bmp.width / step
        val mapH = bmp.height / step

        val zoneW = espFovFactor
        val zoneXMin = (0.5f - zoneW * 0.5f).coerceAtLeast(0f)
        val zoneXMax = (0.5f + zoneW * 0.5f).coerceAtMost(1f)
        val zoneYMin = 0.05f
        val zoneYMax = 0.95f

        val xStart = (mapW * zoneXMin).toInt().coerceIn(0, mapW - 1)
        val xEnd   = (mapW * zoneXMax).toInt().coerceIn(1, mapW)
        val yStart = (mapH * zoneYMin).toInt().coerceIn(0, mapH - 1)
        val yEnd   = (mapH * zoneYMax).toInt().coerceIn(1, mapH)

        val visited = BooleanArray(mapW * mapH)
        val stack = IntArray(mapW * mapH)
        val match = BooleanArray(mapW * mapH)
        var whiteCount = 0

        // Порог белого: с wallOn — мягче, ловим и сероватые/затенённые части
        val vMin = if (wallOn) 90f else whiteVMin
        val sMax = if (wallOn) 110f else whiteSMax
        val areaMin = if (wallOn) 8 else minWhiteArea
        val boxMin = if (wallOn) 5f else minWhiteBox

        for (y in yStart until yEnd) {
            for (x in xStart until xEnd) {
                val px = bmp.getPixel(x * step, y * step)
                Color.colorToHSV(px, hsv)
                if (hsv[2] >= vMin && hsv[1] <= sMax) {
                    match[y * mapW + x] = true
                    whiteCount++
                }
            }
        }

        for (y in yStart until yEnd) {
            for (x in xStart until xEnd) {
                val idx = y * mapW + x
                if (!match[idx] || visited[idx]) continue
                var sp = 0
                stack[sp++] = idx
                visited[idx] = true
                var x1 = x; var x2 = x; var y1 = y; var y2 = y
                var area = 0
                while (sp > 0) {
                    val cur = stack[--sp]
                    val cy = cur / mapW; val cx = cur % mapW
                    area++
                    if (cx < x1) x1 = cx; if (cx > x2) x2 = cx
                    if (cy < y1) y1 = cy; if (cy > y2) y2 = cy
                    if (cx > xStart && match[cur - 1] && !visited[cur - 1]) {
                        visited[cur - 1] = true; stack[sp++] = cur - 1 }
                    if (cx < xEnd - 1 && match[cur + 1] && !visited[cur + 1]) {
                        visited[cur + 1] = true; stack[sp++] = cur + 1 }
                    if (cy > yStart && match[cur - mapW] && !visited[cur - mapW]) {
                        visited[cur - mapW] = true; stack[sp++] = cur - mapW }
                    if (cy < yEnd - 1 && match[cur + mapW] && !visited[cur + mapW]) {
                        visited[cur + mapW] = true; stack[sp++] = cur + mapW }
                }
                if (area < areaMin) continue

                val sx1 = x1 * step.toFloat() * sw / bmp.width
                val sx2 = x2 * step.toFloat() * sw / bmp.width
                val sy1 = y1 * step.toFloat() * sh / bmp.height
                val sy2 = y2 * step.toFloat() * sh / bmp.height
                val rw = sx2 - sx1; val rh = sy2 - sy1
                if (rw < boxMin || rh < boxMin) continue

                val padX = rw * 0.6f
                val padTop = rh * 1.2f
                val padBottom = rh * 1.6f
                res.add(RectF(sx1 - padX, sy1 - padTop, sx2 + padX, sy2 + padBottom))
            }
        }

        lastWhitePixels = whiteCount; lastBoxes = res.size
        val now = System.currentTimeMillis()
        if (now - lastDebugTime > 300) {
            lastDebugTime = now
            shizukuOk = try { Shizuku.pingBinder() } catch (_: Throwable) { false }
            debugText = "w:$whiteCount b:${res.size} sh:${if (shizukuOk) "ok" else "no"} err:$injectErrors"
        }

        res.sortByDescending { it.width() * it.height() }
        return res.take(4)
    }

    // ===== АИМ =====

    private fun steerToNearest(boxes: List<RectF>) {
        val cx = sw / 2f; val cy = sh / 2f
        val aimRadiusPx = (aimDistM / 150f) * aimFovPx
        var best: RectF? = null
        var bestDist = aimRadiusPx
        for (b in boxes) {
            val d = hypot(b.centerX() - cx, b.centerY() - cy)
            if (d < bestDist) { bestDist = d; best = b }
        }
        if (best == null) { if (steering) { releaseSteer(); steering = false }; return }
        val tx = best.centerX(); val ty = best.centerY()
        val px = cx + (tx - cx) * 0.22f; val py = cy + (ty - cy) * 0.22f
        if (!steering) { injectTouch(px, py, true); steering = true }
        else injectTouch(px, py, false)
        lastTx = px; lastTy = py
    }

    private fun injectTouch(x: Float, y: Float, down: Boolean) {
        try {
            if (!Shizuku.pingBinder()) return
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "input") as IBinder
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val im = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            val action = if (down) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_MOVE
            val ev = MotionEvent.obtain(0, System.currentTimeMillis(), action, x, y, 0)
            im.javaClass.getMethod("injectInputEvent",
                android.view.InputEvent::class.java, Int::class.java).invoke(im, ev, 2)
            ev.recycle()
        } catch (e: Throwable) {
            injectErrors++
            Log.e("PINZONE", "inject failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun releaseSteer() {
        try {
            if (!Shizuku.pingBinder()) return
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "input") as IBinder
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val im = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            val ev = MotionEvent.obtain(0, System.currentTimeMillis(), MotionEvent.ACTION_UP, lastTx, lastTy, 0)
            im.javaClass.getMethod("injectInputEvent",
                android.view.InputEvent::class.java, Int::class.java).invoke(im, ev, 2)
            ev.recycle()
        } catch (e: Throwable) {
            injectErrors++
            Log.e("PINZONE", "release failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun notification(): Notification {
        val ch = "cap"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(ch, "Capture", NotificationManager.IMPORTANCE_LOW))
        }
        return NotificationCompat.Builder(this, ch)
            .setContentTitle("PinZone Overlay")
            .setContentText("Cheat активен")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
    }

    override fun onDestroy() {
        if (steering) releaseSteer()
        reader?.close(); vd?.release(); projection?.stop()
        if (::overlay.isInitialized) wm.removeView(overlay)
        if (::menuRoot.isInitialized) wm.removeView(menuRoot)
        super.onDestroy()
    }

    inner class OverlayView(ctx: Context) : View(ctx) {
        var boxes: List<RectF> = emptyList()
        var aimOn: Boolean = false
        var debugText: String = ""

        private val boxPaint = Paint().apply {
            color = Color.RED; style = Paint.Style.STROKE; strokeWidth = 4f * espScale }
        private val radiusPaint = Paint().apply {
            color = Color.argb(80, 255, 255, 0); style = Paint.Style.STROKE; strokeWidth = 2f * espScale }
        private val skelPaint = Paint().apply {
            color = Color.CYAN; style = Paint.Style.STROKE; strokeWidth = 2f * espScale }
        private val dbgPaint = Paint().apply {
            color = Color.GREEN; textSize = 32f; setShadowLayer(4f, 0f, 0f, Color.BLACK) }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f; val cy = height / 2f
            if (aimOn) {
                val aimRadiusPx = (aimDistM / 150f) * aimFovPx
                canvas.drawCircle(cx, cy, aimRadiusPx, radiusPaint)
            }
            for (b in boxes) {
                if (boxOn) canvas.drawRect(b, boxPaint)
                if (skelOn) drawSkeleton(canvas, b, skelPaint)
                if (lineOn) canvas.drawLine(cx, cy, b.centerX(), b.centerY(), radiusPaint)
            }
            canvas.drawText(debugText, 20f, height - 40f, dbgPaint)
        }

        private fun drawSkeleton(canvas: Canvas, b: RectF, p: Paint) {
            val cxp = b.centerX()
            val headY = b.top + b.height() * 0.18f
            val neckY = b.top + b.height() * 0.30f
            val hipY = b.top + b.height() * 0.60f
            val footY = b.bottom
            val headR = b.width() * 0.18f
            canvas.drawCircle(cxp, headY, headR, p)
            canvas.drawLine(cxp, neckY, cxp, hipY, p)
            canvas.drawLine(cxp, neckY, b.left + b.width() * 0.2f, neckY + b.height() * 0.2f, p)
            canvas.drawLine(cxp, neckY, b.right - b.width() * 0.2f, neckY + b.height() * 0.2f, p)
            canvas.drawLine(cxp, hipY, b.left + b.width() * 0.25f, footY, p)
            canvas.drawLine(cxp, hipY, b.right - b.width() * 0.25f, footY, p)
        }
    }
}

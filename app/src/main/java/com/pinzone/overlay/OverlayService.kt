package com.pinzone.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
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
import android.view.*
import android.view.animation.DecelerateInterpolator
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

    // Меню
    private lateinit var menuRoot: FrameLayout
    private lateinit var menuBtn: TextView
    private lateinit var panel: LinearLayout
    private lateinit var aimFovSeek: SeekBar
    private lateinit var espFovSeek: SeekBar
    private lateinit var aimDistSeek: SeekBar
    private lateinit var espDistSeek: SeekBar
    private lateinit var uiScaleSeek: SeekBar
    private lateinit var espScaleSeek: SeekBar
    private lateinit var aimLabel: TextView
    private lateinit var espFovLabel: TextView
    private lateinit var aimDistLabel: TextView
    private lateinit var espDistLabel: TextView
    private lateinit var uiScaleLabel: TextView
    private lateinit var espScaleLabel: TextView
    private lateinit var aimToggle: Button
    private var menuExpanded = false

    private var sw = 0
    private var sh = 0

    // === ДЕТЕКТОР (белая грудка врага) ===
    private val whiteVMin = 170f
    private val whiteSMax = 70f
    private val minWhiteArea = 60
    private val minWhiteBox = 30f

    // === ПАРАМЕТРЫ, УПРАВЛЯЕМЫЕ ПОЛЗУНКАМИ ===
    private var aimFovPx = 360f
    private var espFovFactor = 1.0f
    private var aimDistM = 120f
    private var espDistM = 200f
    private var uiScale = 1.0f
    private var espScale = 1.0f

    @Volatile private var aimOn = false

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

        // 1) Слой ESP (не ловит касания)
        overlay = OverlayView(this)
        wm.addView(overlay, WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT))

        // 2) Окно меню
        buildMenu()

        // 3) Захват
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
                val boxes = findEnemies(bmp)
                overlay.boxes = boxes
                overlay.aimOn = aimOn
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

    private fun animatePanel(show: Boolean) {
        if (show) {
            panel.visibility = View.VISIBLE
            panel.alpha = 0f
            panel.translationY = -dp(16).toFloat()
            val anim = ObjectAnimator.ofFloat(panel, "alpha", 0f, 1f).setDuration(160)
            val trans = ObjectAnimator.ofFloat(panel, "translationY", -dp(16).toFloat(), 0f).setDuration(160)
            anim.interpolator = DecelerateInterpolator()
            trans.interpolator = DecelerateInterpolator()
            anim.start(); trans.start()
        } else {
            val anim = ObjectAnimator.ofFloat(panel, "alpha", panel.alpha, 0f).setDuration(120)
            anim.interpolator = DecelerateInterpolator()
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!menuExpanded) panel.visibility = View.INVISIBLE
                }
            })
            anim.start()
        }
    }

    private fun label(t: String): TextView = TextView(this).apply {
        text = t
        setTextColor(Color.WHITE)
        textSize = 14f * uiScale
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

    @SuppressLint("ClickableViewAccessibility")
    private fun buildMenu() {
        menuRoot = FrameLayout(this)

        menuBtn = TextView(this).apply {
            text = "Cheat"
            setTextColor(Color.WHITE)
            textSize = 16f * uiScale
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#CC1E1E1E"))
            setPadding(dp(28), dp(18), dp(28), dp(18))
        }

        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#E0121212"))
            setPadding(dp(24), dp(20), dp(24), dp(20))
            visibility = View.INVISIBLE
            alpha = 0f
        }
        panel.layoutParams = FrameLayout.LayoutParams(
            dp(280).coerceAtLeast(dp(220)), FrameLayout.LayoutParams.WRAP_CONTENT)

        aimLabel = label("AIM FOV: 360")
        aimFovSeek = seek(360, 360) { p ->
            aimFovPx = p * sh * 0.0025f
            aimLabel.text = "AIM FOV: $p"
        }

        espFovLabel = label("ESP FOV: 100%")
        espFovSeek = seek(250, 100) { p ->
            espFovFactor = (p + 50) / 100f
            espFovLabel.text = "ESP FOV: ${p + 50}%"
        }

        aimDistLabel = label("Аим дист: 120 м")
        aimDistSeek = seek(150, 120) { p ->
            aimDistM = p.toFloat()
            aimDistLabel.text = "Аим дист: $p м"
        }

        espDistLabel = label("ESP дист: 200 м")
        espDistSeek = seek(200, 200) { p ->
            espDistM = p.toFloat()
            espDistLabel.text = "ESP дист: $p м"
        }

        uiScaleLabel = label("Размер UI: 100%")
        uiScaleSeek = seek(100, 50) { p ->
            uiScale = (p + 50) / 100f
            uiScaleLabel.text = "Размер UI: ${p + 50}%"
        }

        espScaleLabel = label("Размер ESP: 100%")
        espScaleSeek = seek(150, 50) { p ->
            espScale = (p + 50) / 100f
            espScaleLabel.text = "Размер ESP: ${p + 50}%"
        }

        aimToggle = Button(this).apply {
            text = "AIM OFF"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#C80000"))
            setOnClickListener {
                aimOn = !aimOn
                text = if (aimOn) "AIM ON" else "AIM OFF"
                setBackgroundColor(Color.parseColor(if (aimOn) "#00B400" else "#C80000"))
                this@OverlayService.overlay.aimOn = aimOn
                this@OverlayService.overlay.invalidate()
                if (!aimOn) releaseSteer()
            }
        }

        panel.addView(aimLabel); panel.addView(aimFovSeek)
        panel.addView(espFovLabel); panel.addView(espFovSeek)
        panel.addView(aimDistLabel); panel.addView(aimDistSeek)
        panel.addView(espDistLabel); panel.addView(espDistSeek)
        panel.addView(uiScaleLabel); panel.addView(uiScaleSeek)
        panel.addView(espScaleLabel); panel.addView(espScaleSeek)
        panel.addView(aimToggle)

        // Панель снизу, кнопка сверху — тап идёт в кнопку
        menuRoot.addView(panel)
        menuRoot.addView(menuBtn)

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
            x = 24
            y = 160
        }

        menuBtn.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = lp.x.toFloat(); startY = lp.y.toFloat()
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!moved && hypot(dx, dy) > dragThreshold) moved = true
                    if (moved) {
                        lp.x = (startX + dx).toInt()
                        lp.y = (startY + dy).toInt()
                        wm.updateViewLayout(menuRoot, lp)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        menuExpanded = !menuExpanded
                        animatePanel(menuExpanded)
                    }
                    true
                }
                else -> false
            }
        }

        wm.addView(menuRoot, lp)
    }

    // ===== ЗАХВАТ =====

    private fun toBitmap(img: Image): Bitmap {
        val p = img.planes[0]
        val buf = p.buffer
        val bmp = Bitmap.createBitmap(
            img.width + (p.rowStride - p.pixelStride * img.width) / p.pixelStride,
            img.height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buf)
        return Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
    }

    // ===== ДЕТЕКТОР (белая грудка врага) =====

    private fun findEnemies(bmp: Bitmap): List<RectF> {
        val hsv = FloatArray(3)
        val res = mutableListOf<RectF>()
        val step = 3
        val mapW = bmp.width / step
        val mapH = bmp.height / step

        val zoneW = espFovFactor
        val zoneXMin = 0.5f - zoneW * 0.5f
        val zoneXMax = 0.5f + zoneW * 0.5f
        val zoneYMin = 0.10f
        val zoneYMax = 0.85f

        val xStart = (mapW * zoneXMin).toInt().coerceIn(0, mapW - 1)
        val xEnd   = (mapW * zoneXMax).toInt().coerceIn(1, mapW)
        val yStart = (mapH * zoneYMin).toInt().coerceIn(0, mapH - 1)
        val yEnd   = (mapH * zoneYMax).toInt().coerceIn(1, mapH)

        val visited = BooleanArray(mapW * mapH)
        val stack = IntArray(mapW * mapH)
        val match = BooleanArray(mapW * mapH)

        for (y in yStart until yEnd) {
            for (x in xStart until xEnd) {
                val px = bmp.getPixel(x * step, y * step)
                Color.colorToHSV(px, hsv)
                if (hsv[2] >= whiteVMin && hsv[1] <= whiteSMax) {
                    match[y * mapW + x] = true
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
                    val cy = cur / mapW
                    val cx = cur % mapW
                    area++
                    if (cx < x1) x1 = cx
                    if (cx > x2) x2 = cx
                    if (cy < y1) y1 = cy
                    if (cy > y2) y2 = cy
                    if (cx > xStart && match[cur - 1] && !visited[cur - 1]) {
                        visited[cur - 1] = true; stack[sp++] = cur - 1 }
                    if (cx < xEnd - 1 && match[cur + 1] && !visited[cur + 1]) {
                        visited[cur + 1] = true; stack[sp++] = cur + 1 }
                    if (cy > yStart && match[cur - mapW] && !visited[cur - mapW]) {
                        visited[cur - mapW] = true; stack[sp++] = cur - mapW }
                    if (cy < yEnd - 1 && match[cur + mapW] && !visited[cur + mapW]) {
                        visited[cur + mapW] = true; stack[sp++] = cur + mapW }
                }
                if (area < minWhiteArea) continue

                val sx1 = x1 * step.toFloat() * sw / bmp.width
                val sx2 = x2 * step.toFloat() * sw / bmp.width
                val sy1 = y1 * step.toFloat() * sh / bmp.height
                val sy2 = y2 * step.toFloat() * sh / bmp.height
                val rw = sx2 - sx1
                val rh = sy2 - sy1
                if (rw < minWhiteBox || rh < minWhiteBox) continue

                // Расширяем рамку вниз и в стороны — белая грудка это центр врага
                val padX = rw * 0.6f
                val padTop = rh * 1.2f
                val padBottom = rh * 1.6f
                res.add(RectF(sx1 - padX, sy1 - padTop, sx2 + padX, sy2 + padBottom))
            }
        }
        res.sortByDescending { it.width() * it.height() }
        return res.take(3)
    }

    // ===== АИМ =====

    private fun steerToNearest(boxes: List<RectF>) {
        val cx = sw / 2f
        val cy = sh / 2f

        val aimRadiusPx = (aimDistM / 150f) * aimFovPx

        var best: RectF? = null
        var bestDist = aimRadiusPx
        for (b in boxes) {
            val d = hypot(b.centerX() - cx, b.centerY() - cy)
            if (d < bestDist) { bestDist = d; best = b }
        }
        if (best == null) {
            if (steering) { releaseSteer(); steering = false }
            return
        }

        val tx = best.centerX()
        val ty = best.centerY()
        val px = cx + (tx - cx) * 0.22f
        val py = cy + (ty - cy) * 0.22f

        if (!steering) {
            injectTouch(px, py, true)
            steering = true
        } else {
            injectTouch(px, py, false)
        }
        lastTx = px
        lastTy = py
    }

    private fun injectTouch(x: Float, y: Float, down: Boolean) {
        if (!Shizuku.pingBinder()) return
        try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java)
                .invoke(null, "input") as IBinder
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val im = stub.getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
            val action = if (down) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_MOVE
            val ev = MotionEvent.obtain(0, System.currentTimeMillis(), action, x, y, 0)
            im.javaClass.getMethod("injectInputEvent",
                android.view.InputEvent::class.java, Int::class.java)
                .invoke(im, ev, 0)
            ev.recycle()
        } catch (_: Throwable) {}
    }

    private fun releaseSteer() {
        if (!Shizuku.pingBinder()) return
        try {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java)
                .invoke(null, "input") as IBinder
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val im = stub.getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
            val ev = MotionEvent.obtain(0, System.currentTimeMillis(),
                MotionEvent.ACTION_UP, lastTx, lastTy, 0)
            im.javaClass.getMethod("injectInputEvent",
                android.view.InputEvent::class.java, Int::class.java)
                .invoke(im, ev, 0)
            ev.recycle()
        } catch (_: Throwable) {}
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
        reader?.close()
        vd?.release()
        projection?.stop()
        if (::overlay.isInitialized) wm.removeView(overlay)
        if (::menuRoot.isInitialized) wm.removeView(menuRoot)
        super.onDestroy()
    }

    inner class OverlayView(ctx: Context) : View(ctx) {
        var boxes: List<RectF> = emptyList()
        var aimOn: Boolean = false

        private val boxPaint = Paint().apply {
            color = Color.RED
            style = Paint.Style.STROKE
            strokeWidth = 4f * espScale
        }
        private val radiusPaint = Paint().apply {
            color = Color.argb(80, 255, 255, 0)
            style = Paint.Style.STROKE
            strokeWidth = 2f * espScale
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            if (aimOn) {
                val aimRadiusPx = (aimDistM / 150f) * aimFovPx
                canvas.drawCircle(cx, cy, aimRadiusPx, radiusPaint)
            }
            for (b in boxes) canvas.drawRect(b, boxPaint)
        }
    }
}

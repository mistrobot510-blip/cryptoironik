package com.pinzone.overlay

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
import android.widget.Button
import androidx.core.app.NotificationCompat
import rikka.shizuku.Shizuku
import kotlin.math.hypot

class OverlayService : Service() {

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private lateinit var overlay: OverlayView
    private lateinit var wm: WindowManager

    private var sw = 0
    private var sh = 0

    // === ДЕТЕКТОР ПОД PINZONE: тёмный силуэт врага (чёрный костюм) ===
    // HSV: насыщенность низкая, яркость низкая (тёмный), оттенок любой.
    private val sMax = 80f
    private val vMin = 10f
    private val vMax = 75f
    private val minBoxSize = 60f
    private val aspectMin = 1.3f   // высота / ширина ≥ 1.3 — вытянутый силуэт

    // Зона поиска: центральная часть экрана (30–70% по X, 15–75% по Y)
    private val zoneXMin = 0.30f
    private val zoneXMax = 0.70f
    private val zoneYMin = 0.15f
    private val zoneYMax = 0.75f

    // Радиус 120 м ≈ 30% высоты экрана
    private var aimRadiusPx = 250f

    @Volatile private var aimOn = false

    private var steering = false
    private var lastTx = 0f
    private var lastTy = 0f

    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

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
        aimRadiusPx = sh * 0.30f

        overlay = OverlayView(this)
        wm.addView(overlay, WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT))

        // Кнопка-тумблер AIM
        val btn = Button(this).apply {
            text = "AIM OFF"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(200, 200, 0, 0))
            setOnClickListener {
                aimOn = !aimOn
                text = if (aimOn) "AIM ON" else "AIM OFF"
                setBackgroundColor(if (aimOn) Color.argb(200, 0, 200, 0)
                                   else Color.argb(200, 200, 0, 0))
                overlay.aimOn = aimOn
                overlay.invalidate()
                if (!aimOn) releaseSteer()
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 40
            y = 120
        }
        wm.addView(btn, lp)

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

    private fun toBitmap(img: Image): Bitmap {
        val p = img.planes[0]
        val buf = p.buffer
        val bmp = Bitmap.createBitmap(
            img.width + (p.rowStride - p.pixelStride * img.width) / p.pixelStride,
            img.height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buf)
        return Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
    }

    // Поиск врагов: тёмный силуэт в центральной зоне + фильтр формы
    private fun findEnemies(bmp: Bitmap): List<RectF> {
        val hsv = FloatArray(3)
        val res = mutableListOf<RectF>()
        val step = 4
        val mapW = bmp.width / step
        val mapH = bmp.height / step

        val xStart = (mapW * zoneXMin).toInt()
        val xEnd   = (mapW * zoneXMax).toInt()
        val yStart = (mapH * zoneYMin).toInt()
        val yEnd   = (mapH * zoneYMax).toInt()

        // Копим маску совпадений и ищем связные компоненты
        val visited = BooleanArray(mapW * mapH)
        val stack = IntArray(mapW * mapH)
        val match = BooleanArray(mapW * mapH)

        for (y in yStart until yEnd) {
            for (x in xStart until xEnd) {
                val px = bmp.getPixel(x * step, y * step)
                Color.colorToHSV(px, hsv)
                // тёмный слабонасыщенный пиксель
                if (hsv[1] <= sMax && hsv[2] in vMin..vMax) {
                    match[y * mapW + x] = true
                }
            }
        }

        // Flood fill по маске
        val minArea = 40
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
                    // 4 соседа
                    if (cx > xStart && match[cur - 1] && !visited[cur - 1]) {
                        visited[cur - 1] = true; stack[sp++] = cur - 1 }
                    if (cx < xEnd - 1 && match[cur + 1] && !visited[cur + 1]) {
                        visited[cur + 1] = true; stack[sp++] = cur + 1 }
                    if (cy > yStart && match[cur - mapW] && !visited[cur - mapW]) {
                        visited[cur - mapW] = true; stack[sp++] = cur - mapW }
                    if (cy < yEnd - 1 && match[cur + mapW] && !visited[cur + mapW]) {
                        visited[cur + mapW] = true; stack[sp++] = cur + mapW }
                }
                if (area < minArea) continue

                val sx1 = x1 * step.toFloat() * sw / bmp.width
                val sx2 = x2 * step.toFloat() * sw / bmp.width
                val sy1 = y1 * step.toFloat() * sh / bmp.height
                val sy2 = y2 * step.toFloat() * sh / bmp.height
                val rw = sx2 - sx1
                val rh = sy2 - sy1
                if (rw < minBoxSize || rh < minBoxSize) continue
                if (rh / rw < aspectMin) continue
                res.add(RectF(sx1, sy1, sx2, sy2))
            }
        }
        // Оставляем только самые крупные / близкие к центру
        res.sortByDescending { it.width() * it.height() }
        return res.take(3)
    }

    private fun steerToNearest(boxes: List<RectF>) {
        val cx = sw / 2f
        val cy = sh / 2f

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
            .setContentText("AIM готов")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
    }

    override fun onDestroy() {
        if (steering) releaseSteer()
        reader?.close()
        vd?.release()
        projection?.stop()
        if (::overlay.isInitialized) wm.removeView(overlay)
        super.onDestroy()
    }

    inner class OverlayView(ctx: Context) : View(ctx) {
        var boxes: List<RectF> = emptyList()
        var aimOn: Boolean = false

        private val boxPaint = Paint().apply {
            color = Color.RED
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val radiusPaint = Paint().apply {
            color = Color.argb(80, 255, 255, 0)
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            if (aimOn) canvas.drawCircle(cx, cy, aimRadiusPx, radiusPaint)
            for (b in boxes) canvas.drawRect(b, boxPaint)
        }
    }
}

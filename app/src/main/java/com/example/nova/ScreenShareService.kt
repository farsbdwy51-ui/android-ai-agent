package com.example.nova

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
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
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import androidx.core.app.NotificationCompat
import com.example.MainActivity

/** مؤشرات اللمس فوق الشاشة — بتترسم على أوفرلاي ظاهر دايمًا. */
object TouchFx {
    @Volatile var view: TouchOverlayView? = null

    fun tap(x: Float, y: Float) {
        view?.moveCursorAndTap(x, y)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        view?.moveCursorAndSwipe(x1, y1, x2, y2)
    }

    fun label(text: String) {
        view?.addFx(TouchOverlayView.Fx(-1f, -1f, TouchOverlayView.KIND_LABEL, text))
    }
}

/** الرسم الفعلي للمؤشرات (دوائر للضغط، خط للسحب، صندوق للنص المكتوب). */
class TouchOverlayView(context: Context) : View(context) {

    companion object {
        const val KIND_TAP = 1
        const val KIND_SWIPE = 2
        const val KIND_LABEL = 3
        private const val LIFE_MS = 1100L
    }

    data class Fx(val x: Float, val y: Float, val kind: Int, val data: String?, val start: Long = System.currentTimeMillis())

    private val items = ArrayList<Fx>()
    private var pointerX = -1f
    private var pointerY = -1f
    private var animFromX = 0f
    private var animFromY = 0f
    private var animToX = 0f
    private var animToY = 0f
    private var animStart = 0L
    private var animating = false
    private var pendingTap = false
    private var pendingSwipe: String? = null

    fun moveCursorAndTap(x: Float, y: Float) {
        startMove(x, y, tap = true, swipe = null)
    }

    fun moveCursorAndSwipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        if (pointerX < 0f) {
            pointerX = x1
            pointerY = y1
        }
        startMove(x2, y2, tap = false, swipe = "$x1,$y1")
    }

    private fun startMove(x: Float, y: Float, tap: Boolean, swipe: String?) {
        if (pointerX < 0f) {
            pointerX = x
            pointerY = y
        }
        animFromX = pointerX
        animFromY = pointerY
        animToX = x
        animToY = y
        animStart = System.currentTimeMillis()
        animating = true
        pendingTap = tap
        pendingSwipe = swipe
        invalidate()
    }
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF3D7BFF") }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF3D7BFF")
        strokeWidth = 6f
        style = Paint.Style.STROKE
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E6111827") }
    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF3D7BFF") }
    private val cursorRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
        typeface = Typeface.DEFAULT_BOLD
    }

    fun addFx(fx: Fx) {
        synchronized(items) { items.add(fx) }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.currentTimeMillis()
        val snapshot: List<Fx> = synchronized(items) {
            items.removeAll { now - it.start > LIFE_MS }
            ArrayList(items)
        }

        if (animating) {
            val t = ((now - animStart).toFloat() / 320f).coerceIn(0f, 1f)
            val eased = t * t * (3f - 2f * t)
            pointerX = animFromX + (animToX - animFromX) * eased
            pointerY = animFromY + (animToY - animFromY) * eased
            if (t >= 1f) {
                animating = false
                pointerX = animToX
                pointerY = animToY
                if (pendingTap) {
                    synchronized(items) { items.add(Fx(pointerX, pointerY, KIND_TAP, null)) }
                }
                pendingSwipe?.let { data ->
                    val parts = data.split(",")
                    if (parts.size == 2) {
                        val sx = parts[0].toFloatOrNull() ?: pointerX
                        val sy = parts[1].toFloatOrNull() ?: pointerY
                        synchronized(items) { items.add(Fx(sx, sy, KIND_SWIPE, "$pointerX,$pointerY")) }
                    }
                }
                pendingTap = false
                pendingSwipe = null
            }
        }

        if (pointerX >= 0f) {
            canvas.drawCircle(pointerX, pointerY, 22f, cursorFill)
            canvas.drawCircle(pointerX, pointerY, 22f, cursorRing)
        }

        for (fx in snapshot) {
            val age = (now - fx.start).toFloat() / LIFE_MS
            val alpha = (255 * (1f - age)).toInt().coerceIn(0, 255)
            when (fx.kind) {
                KIND_TAP -> {
                    circlePaint.alpha = alpha / 2
                    canvas.drawCircle(fx.x, fx.y, 34f + 40f * age, circlePaint)
                    dotPaint.alpha = alpha
                    canvas.drawCircle(fx.x, fx.y, 14f, dotPaint)
                }
                KIND_SWIPE -> {
                    val parts = (fx.data ?: "").split(",")
                    if (parts.size == 2) {
                        val x2 = parts[0].toFloatOrNull() ?: fx.x
                        val y2 = parts[1].toFloatOrNull() ?: fx.y
                        linePaint.alpha = alpha
                        canvas.drawLine(fx.x, fx.y, x2, y2, linePaint)
                        canvas.drawCircle(fx.x, fx.y, 16f, linePaint)
                        canvas.drawCircle(x2, y2, 16f, linePaint)
                    }
                }
                KIND_LABEL -> {
                    val label = "⌨ " + (fx.data ?: "").take(30)
                    boxPaint.alpha = (alpha * 0.9f).toInt().coerceIn(0, 255)
                    val width = textPaint.measureText(label) + 40f
                    val rect = RectF(40f, 260f, 40f + width, 320f)
                    canvas.drawRoundRect(rect, 18f, 18f, boxPaint)
                    textPaint.alpha = alpha
                    canvas.drawText(label, 60f, 305f, textPaint)
                }
            }
        }

        if (snapshot.isNotEmpty() || animating) postInvalidateOnAnimation()
    }
}

/**
 * خدمة مشاركة الشاشة: MediaProjection + أوفرلاي مؤشرات + أزرار إيقاف.
 * كل حاجة ظاهرة للمستخدم، ومفيش أي تسجيل أو إرسال سحابي.
 */
class ScreenShareService : Service() {

    companion object {
        private const val TAG = "NovaShare"
        const val ACTION_START = "com.example.nova.action.START_SHARE"
        const val ACTION_STOP = "com.example.nova.action.STOP_SHARE"
        const val EXTRA_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        const val CHANNEL_ID = "nova_share"
        const val NOTIF_ID = 4242

        fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, ScreenShareService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }

        fun stopIntent(context: Context): Intent =
            Intent(context, ScreenShareService::class.java).apply { action = ACTION_STOP }
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var windowManager: WindowManager? = null
    private var indicatorView: TouchOverlayView? = null
    private var controlBar: View? = null
    private var lastFrameAt = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "projection stopped by system")
            NovaBus.log("WARN", "النظام وقف مشاركة الشاشة.")
            teardown()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                NovaBus.log("WARN", "المستخدم وقف مشاركة الشاشة.")
                teardown()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForegroundCompat()
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }
                if (data == null) {
                    NovaBus.log("ERR", "مفيش موافقة مشاركة شاشة. جرّب زرار المشاركة تاني.")
                    stopSelf()
                    return START_NOT_STICKY
                }
                beginProjection(code, data)
            }
            else -> {
                if (projection == null) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun beginProjection(resultCode: Int, data: Intent) {
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val newProjection = manager.getMediaProjection(resultCode, data)
            if (newProjection == null) {
                NovaBus.log("ERR", "مش قادر أبدأ مشاركة الشاشة. جرّب تاني.")
                stopSelf()
                return
            }
            projection = newProjection
            newProjection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

            val metrics = resources.displayMetrics
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val density = metrics.densityDpi

            val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            reader = imageReader

            val thread = HandlerThread("nova-capture").also { it.start() }
            captureThread = thread
            val handler = Handler(thread.looper)
            captureHandler = handler

            imageReader.setOnImageAvailableListener({ source ->
                drainImage(source)
            }, handler)

            virtualDisplay = newProjection.createVirtualDisplay(
                "nova-share",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface,
                null,
                handler
            )

            NovaBus.sharing.value = true
            showOverlay()
            NovaBus.log("OK", "مشاركة الشاشة بدأت — أي حركة من الوكيل هتظهر على الشاشة.")
        } catch (e: Exception) {
            Log.e(TAG, "beginProjection failed", e)
            NovaBus.log("ERR", "فشل بدء مشاركة الشاشة: ${e.message ?: "خطأ غير معروف"}")
            teardown()
            stopSelf()
        }
    }

    private fun drainImage(source: ImageReader) {
        val image: Image? = try {
            source.acquireLatestImage()
        } catch (e: Exception) {
            null
        }
        if (image == null) return
        try {
            val now = System.currentTimeMillis()
            if (now - lastFrameAt < 320) return
            lastFrameAt = now

            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val paddedWidth = image.width + rowPadding / pixelStride

            val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(plane.buffer)
            val exact = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
            if (exact !== padded) padded.recycle()

            val targetWidth = 480
            val scale = targetWidth.toFloat() / exact.width
            val scaled = Bitmap.createScaledBitmap(
                exact,
                targetWidth,
                (exact.height * scale).toInt().coerceAtLeast(1),
                true
            )
            if (scaled !== exact) exact.recycle()

            NovaBus.screen.value = scaled
        } catch (e: Exception) {
            Log.w(TAG, "frame failed", e)
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            NovaBus.log("WARN", "إذن العرض فوق التطبيقات مش مفعّل — المؤشرات مش هتظهر، بس التحكم شغال.")
            return
        }
        val wm = windowManager ?: return
        val indicator = TouchOverlayView(this)
        val indicatorParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        try {
            wm.addView(indicator, indicatorParams)
            indicatorView = indicator
            TouchFx.view = indicator
        } catch (e: Exception) {
            Log.w(TAG, "indicator overlay failed", e)
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#EE111827"))
            setPadding(16, 12, 16, 12)
            val stopControls = Button(context).apply {
                text = "إيقاف التحكم"
                setOnClickListener {
                    NovaBus.stopRequested = true
                    NovaAgent.get(context).stop("إيقاف التحكم من الأوفرلاي")
                }
            }
            val stopShare = Button(context).apply {
                text = "إيقاف المشاركة"
                setOnClickListener {
                    context.startService(stopIntent(context))
                }
            }
            addView(stopControls)
            addView(stopShare)
        }
        val barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 120
        }
        try {
            wm.addView(bar, barParams)
            controlBar = bar
        } catch (e: Exception) {
            Log.w(TAG, "control bar failed", e)
        }
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun teardown() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        try {
            reader?.setOnImageAvailableListener(null, null)
            reader?.close()
        } catch (_: Exception) {
        }
        reader = null
        try {
            projection?.unregisterCallback(projectionCallback)
            projection?.stop()
        } catch (_: Exception) {
        }
        projection = null
        try {
            captureThread?.quitSafely()
        } catch (_: Exception) {
        }
        captureThread = null
        captureHandler = null

        val wm = windowManager
        try {
            indicatorView?.let { wm?.removeView(it) }
        } catch (_: Exception) {
        }
        indicatorView = null
        TouchFx.view = null
        try {
            controlBar?.let { wm?.removeView(it) }
        } catch (_: Exception) {
        }
        controlBar = null

        NovaBus.sharing.value = false
        NovaBus.screen.value = null
    }

    override fun onDestroy() {
        teardown()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "NOVA AI — مشاركة الشاشة",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار ثابت وقت مشاركة الشاشة"
            }
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this,
            1,
            stopIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("NOVA AI بيشارك الشاشة")
            .setContentText("أي حركة من الوكيل ظاهرة على الشاشة. اضغط لإيقاف المشاركة.")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "إيقاف المشاركة", stop)
            .build()
    }
}

package com.overlay.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat

/**
 * 前台服务 — 在系统顶层显示半透明图片浮动层。
 *
 * - 拖拽模式：触摸可拖动叠加层位置
 * - 底部把手：拖动调整裁剪高度
 * - 支持亮度/大小动态调节
 * - 控制通过 Binder 由 MainActivity 远程调用
 */
class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: FrameLayout
    private lateinit var imageView: ImageView
    private lateinit var handleBar: FrameLayout
    private lateinit var hintText: TextView
    private lateinit var windowParams: WindowManager.LayoutParams
    private var alpha = 0.5f
    private var sizePercent = 80  // 当前大小百分比 30~100（默认80% = 裁剪底部20%）
    private var bitmap: Bitmap? = null  // 当前显示的图片（处理后）
    private var originalBmp: Bitmap? = null  // 原始图片（用于重新处理）
    private var overlayRemoved = false  // 长按关闭后标记
    private var mode = MODE_NORMAL  // 当前叠加模式

    // 图片 FIT_CENTER 缩放因子和基座尺寸
    private var fitScale = 1f
    private var baseImageW = 0
    private var baseImageH = 0

    // 拖拽相关
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var initialWindowX = 0
    private var initialWindowY = 0

    // 缩放把手偏移补偿（手指在把手内位置）
    private var resizeTouchOffset = 0

    // 长按：其他 app → 切回 Overlay；Overlay 在前台 → 关闭叠加层
    private val longPressHandler = Handler(Looper.getMainLooper())
    private val hintHandler = Handler(Looper.getMainLooper())
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }
    private val longPressRunnable = Runnable {
        if (isActivityVisible) {
            // Overlay 在前台 → 关闭叠加层
            overlayRemoved = true
            binder.notifyClosed()
            if (::overlayView.isInitialized && overlayView.isAttachedToWindow) {
                try {
                    windowManager.removeView(overlayView)
                } catch (_: Exception) { }
            }
            stopForeground(true)
            stopSelf()
        } else {
            // 其他 app → 切回 Overlay 控制面板
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            startActivity(intent)
            showHint(getString(R.string.toast_longpress_next))
        }
    }

    // 底部缩放把手的像素高度
    private val HANDLE_HEIGHT = 30

    // 屏幕尺寸（像素）
    private var screenWidth = 0
    private var screenHeight = 0

    inner class OverlayBinder : Binder() {
        private var onSizeChanged: ((Int) -> Unit)? = null
        private var onClosed: (() -> Unit)? = null

        fun getService(): OverlayService = this@OverlayService

        fun setOnSizeChangedListener(listener: (Int) -> Unit) {
            onSizeChanged = listener
        }

        fun setOnClosedListener(listener: () -> Unit) {
            onClosed = listener
        }

        fun notifySizeChanged(percent: Int) {
            onSizeChanged?.invoke(percent)
        }

        fun notifyClosed() {
            onClosed?.invoke()
        }
    }

    private val binder = OverlayBinder()

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        getScreenSize()
        createNotificationChannel()
    }

    private fun getScreenSize() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val uri = intent?.data
        alpha = intent?.getFloatExtra("alpha", 0.5f) ?: 0.5f
        sizePercent = intent?.getIntExtra("sizePercent", 100)?.coerceIn(30, 100) ?: 100

        if (uri == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        showOverlay(uri)
        startForeground(NOTIFICATION_ID, createNotification())

        return START_STICKY
    }

    private fun showOverlay(uri: Uri) {
        // 图片层 — MATRIX 模式，固定左上角显示
        imageView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.MATRIX
            alpha = this@OverlayService.alpha
            isClickable = false
            isFocusable = false
            contentDescription = getString(R.string.overlay_image_desc)
        }

        // 底部缩放把手 — 深色半透明条 + 白色分割线 + 方向图标
        val handleLine = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, 3
            )
            setBackgroundColor(Color.WHITE)
        }
        // 经典拖动手柄 — 三横线 grip 图标
        val gripLayout = LinearLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER
            }
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            // 三条横线，中间有间隔
            for (i in 0 until 3) {
                if (i > 0) {
                    addView(View(this@OverlayService).apply {
                        layoutParams = LinearLayout.LayoutParams(22, 3).apply { topMargin = 3 }
                        setBackgroundColor(Color.argb(120, 255, 255, 255))
                    })
                }
                addView(View(this@OverlayService).apply {
                    layoutParams = LinearLayout.LayoutParams(22, 3)
                    setBackgroundColor(Color.argb(200, 255, 255, 255))
                })
            }
        }
        handleBar = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, HANDLE_HEIGHT
            ).apply {
                gravity = Gravity.BOTTOM
            }
            setBackgroundColor(Color.argb(160, 0, 0, 0))
            addView(handleLine)
            addView(gripLayout)
        }

        // 根容器
        overlayView = FrameLayout(this).apply {
            layoutParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
            addView(imageView)
            addView(handleBar)
        }

        // 提示文字（覆盖在叠加层最上方，默认隐藏）
        hintText = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER
            }
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(180, 0, 0, 0))
            setPadding(24, 12, 24, 12)
            visibility = android.view.View.GONE
        }
        overlayView.addView(hintText)

        // 加载图片
        try {
            val inputStream = contentResolver.openInputStream(uri)
            val bmp = BitmapFactory.decodeStream(inputStream)
            inputStream?.close()
            this@OverlayService.bitmap = bmp
            this@OverlayService.originalBmp = bmp
            imageView.setImageBitmap(bmp)

            // 计算 FIT_CENTER 缩放因子
            val scaleX = screenWidth.toFloat() / bmp.width.toFloat()
            val scaleY = screenHeight.toFloat() / bmp.height.toFloat()
            fitScale = minOf(scaleX, scaleY)
            baseImageW = (bmp.width * fitScale).toInt()
            baseImageH = (bmp.height * fitScale).toInt()

            // 用 Matrix 将图片缩放至 baseImageW x baseImageH，左上角对齐
            val matrix = Matrix()
            matrix.postScale(fitScale, fitScale)
            imageView.imageMatrix = matrix
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, R.string.error_load_image, Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }

        // 创建窗口参数
        windowParams = createLayoutParams(sizePercent)

        // 初始居中（后续调整大小时 y 不变，顶部固定）
        windowParams.x = (screenWidth - windowParams.width) / 2
        windowParams.y = (screenHeight - windowParams.height) / 2

        windowManager.addView(overlayView, windowParams)

        updateTouchListener()

        // 启动后提示长按操作
        showHint(getString(R.string.toast_longpress_hint))
    }

    /** 根据百分比创建 LayoutParams — 底部裁剪模式 */
    private fun createLayoutParams(percent: Int): WindowManager.LayoutParams {
        val p = percent.coerceIn(30, 100)

        if (bitmap == null) {
            return createDefaultParams(screenWidth, screenHeight)
        }

        val w = baseImageW
        val h = baseImageH * p / 100

        return createDefaultParams(w, h)
    }

    private fun createDefaultParams(w: Int, h: Int): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

        return WindowManager.LayoutParams(
            w,
            h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
    }

    // ─── 远程控制方法（由 MainActivity 通过 Binder 调用） ──

    /** 设置叠加模式，重新处理图片 */
    fun setMode(newMode: Int) {
        if (newMode == mode) return
        mode = newMode
        originalBmp?.let { applyMode(it) }
    }

    /** 根据当前模式处理图片并显示 */
    private fun applyMode(bmp: Bitmap) {
        val processed = when (mode) {
            MODE_EDGE -> edgeDetect(bmp)
            MODE_INVERT -> invertColors(bmp)
            MODE_GRAYSCALE -> toGrayscale(bmp)
            else -> bmp  // MODE_NORMAL
        }
        imageView.setImageBitmap(processed)
        bitmap = processed
    }

    // ─── 图像处理 ────────────────────────────────

    private fun edgeDetect(bmp: Bitmap): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val result = IntArray(w * h)

        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val tl = pixels[(y - 1) * w + (x - 1)]
                val t  = pixels[(y - 1) * w + x]
                val tr = pixels[(y - 1) * w + (x + 1)]
                val l  = pixels[y * w + (x - 1)]
                val r  = pixels[y * w + (x + 1)]
                val bl = pixels[(y + 1) * w + (x - 1)]
                val b  = pixels[(y + 1) * w + x]
                val br = pixels[(y + 1) * w + (x + 1)]

                fun gray(p: Int) = (Color.red(p) + Color.green(p) + Color.blue(p)) / 3

                val gx = -gray(tl) + gray(tr) - 2 * gray(l) + 2 * gray(r) - gray(bl) + gray(br)
                val gy = -gray(tl) - 2 * gray(t) - gray(tr) + gray(bl) + 2 * gray(b) + gray(br)
                val mag = kotlin.math.sqrt((gx * gx + gy * gy).toDouble()).toInt().coerceIn(0, 255)
                result[y * w + x] = Color.rgb(mag, mag, mag)
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(result, 0, w, 0, 0, w, h)
        return out
    }

    private fun invertColors(bmp: Bitmap): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val p = pixels[i]
            pixels[i] = Color.rgb(255 - Color.red(p), 255 - Color.green(p), 255 - Color.blue(p))
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun toGrayscale(bmp: Bitmap): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val gray = (Color.red(p) + Color.green(p) + Color.blue(p)) / 3
            pixels[i] = Color.rgb(gray, gray, gray)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    /** 在叠加层中央显示提示文字，3 秒后自动隐藏 */
    private fun showHint(text: String) {
        hintText.text = text
        hintText.visibility = android.view.View.VISIBLE
        hintHandler.removeCallbacksAndMessages(null)
        hintHandler.postDelayed({
            hintText.visibility = android.view.View.GONE
        }, 3000L)
    }

    /** 调节透明度 */
    fun setAlpha(newAlpha: Float) {
        alpha = newAlpha.coerceIn(0f, 1f)
        if (::imageView.isInitialized) {
            imageView.alpha = alpha
        }
    }

    /** 调节大小 (30%~100%) */
    fun setSize(percent: Int) {
        if (overlayRemoved) return
        val p = percent.coerceIn(30, 100)
        if (p == sizePercent) return
        sizePercent = p

        if (!::windowParams.isInitialized) return

        val newParams = createLayoutParams(p)
        newParams.x = windowParams.x
        newParams.y = windowParams.y
        newParams.type = windowParams.type

        windowParams = newParams
        try {
            windowManager.updateViewLayout(overlayView, windowParams)
        } catch (_: Exception) { }
    }

    // ─── 触摸监听 ────────────────────────────────

    /** 设置触摸监听 */
    private fun updateTouchListener() {
        imageView.setOnTouchListener(moveTouchListener)
        handleBar.setOnTouchListener(resizeTouchListener)
    }

    /** 在图片区域拖动 → 移动叠加层；长按 → 返回 Overlay 控制面板 */
    private val moveTouchListener = View.OnTouchListener { _, event ->
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                dragStartX = event.rawX
                dragStartY = event.rawY
                initialWindowX = windowParams.x
                initialWindowY = windowParams.y
                // 长按动画：1 秒内透明度从当前值渐变到不透明
                imageView.animate()
                    .alpha(1.0f)
                    .setDuration(1000L)
                    .start()
                longPressHandler.postDelayed(longPressRunnable, 1000L)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - dragStartX
                val dy = event.rawY - dragStartY
                if (dx * dx + dy * dy > touchSlop * touchSlop) {
                    // 手指移动超过阈值 → 取消长按，进入拖动
                    cancelLongPress()
                    windowParams.x = initialWindowX + dx.toInt()
                    windowParams.y = initialWindowY + dy.toInt()
                    try {
                        windowManager.updateViewLayout(overlayView, windowParams)
                    } catch (_: Exception) { }
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPress()
                true
            }
            else -> false
        }
    }

    /** 取消长按：移除回调、恢复透明度、取消动画 */
    private fun cancelLongPress() {
        longPressHandler.removeCallbacks(longPressRunnable)
        imageView.animate().cancel()
        imageView.alpha = alpha
    }

    /** 在把手上拖动 → 缩放裁剪高度 */
    private val resizeTouchListener = View.OnTouchListener { _, event ->
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                // 计算手指到窗口底部的偏移，防止触摸时窗口跳跃
                resizeTouchOffset = (windowParams.y + windowParams.height) - event.rawY.toInt()
                true
            }
            MotionEvent.ACTION_MOVE -> {
                // 窗口底部 = 触点Y + 偏移，高度 = 底部 - 窗口顶部Y
                val targetHeight = (event.rawY + resizeTouchOffset - windowParams.y).toInt().coerceIn(
                    baseImageH * 30 / 100,
                    baseImageH
                )
                if (targetHeight != windowParams.height) {
                    sizePercent = (targetHeight * 100 / baseImageH).coerceIn(30, 100)
                    windowParams.height = targetHeight
                    binder.notifySizeChanged(sizePercent)
                    try {
                        windowManager.updateViewLayout(overlayView, windowParams)
                    } catch (_: Exception) { }
                }
                true
            }
            else -> false
        }
    }

    override fun onDestroy() {
        if (::overlayView.isInitialized && overlayView.isAttachedToWindow) {
            try {
                windowManager.removeView(overlayView)
            } catch (_: IllegalArgumentException) { }
        }
        super.onDestroy()
    }

    // ─── 通知 ─────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "overlay_service"
        private const val NOTIFICATION_ID = 1001

        const val MODE_NORMAL = 0
        const val MODE_EDGE = 1
        const val MODE_INVERT = 2
        const val MODE_GRAYSCALE = 3

        /** MainActivity 是否在前台（由 onResume/onPause 自动更新） */
        var isActivityVisible = false
    }
}

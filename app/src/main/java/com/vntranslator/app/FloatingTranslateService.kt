package com.vntranslator.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 核心悬浮翻译前台服务：
 * 1. 持有 MediaProjection + VirtualDisplay + ImageReader 按需截屏
 * 2. 提供可拖动悬浮控制台（框选 / 单次 / 自动开关 / 离线在线双模切换）与全屏框选蒙层
 * 3. 使用离线 ML Kit 识别英文台词并去重，按当前模式分流至离线 ML Kit 或在线 OpenAI 接口翻译
 */
class FloatingTranslateService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var prefsManager: PrefsManager
    private lateinit var translator: OpenAiTranslator
    private lateinit var offlineTranslator: OfflineTranslator
    private lateinit var textRecognizer: TextRecognizer

    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val captureLock = Any()

    // 录屏相关对象
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var screenWidth: Int = 1080
    private var screenHeight: Int = 1920
    private var screenDensityDpi: Int = DisplayMetrics.DENSITY_DEFAULT
    private var lastFullScreenBitmap: Bitmap? = null

    // 悬浮窗 View 及布局参数
    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var btnToggleAuto: TextView? = null
    private var btnToggleMode: TextView? = null

    private var translationView: View? = null
    private var translationParams: WindowManager.LayoutParams? = null
    private var tvTranslatedText: TextView? = null

    private var selectionView: SelectionOverlayView? = null

    // 扫描与翻译状态
    private var isAutoMode = false
    private var isSelectionMode = false
    private var forceRescanCurrentFrame = false
    private val isOcrBusy = AtomicBoolean(false)
    private val requestTokenGen = AtomicLong(0L)
    private var lastSourceText: String = ""
    private var lastNormalizedText: String = ""
    private var lastKnownOfflineMode: Boolean = false

    private val prefsChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == PrefsManager.KEY_IS_OFFLINE_MODE) {
                mainHandler.post {
                    onTranslationModeSynced()
                }
            }
        }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                Toast.makeText(
                    this@FloatingTranslateService,
                    "系统已停止录屏权限，悬浮翻译服务已退出",
                    Toast.LENGTH_SHORT
                ).show()
                stopSelf()
            }
        }
    }

    private val autoScanRunnable = object : Runnable {
        override fun run() {
            if (!isAutoMode) return
            if (!isSelectionMode && !isOcrBusy.get()) {
                triggerCaptureAndTranslate(isManual = false)
            }
            val delayMs = (prefsManager.scanIntervalSec * 1000f)
                .roundToInt()
                .coerceAtLeast(300)
                .toLong()
            mainHandler.postDelayed(this, delayMs)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefsManager = PrefsManager(this)
        lastKnownOfflineMode = prefsManager.isOfflineMode
        prefsManager.registerChangeListener(prefsChangeListener)
        translator = OpenAiTranslator()
        offlineTranslator = OfflineTranslator()
        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        updateScreenMetrics()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+ 必须先进入 mediaProjection 前台服务状态，才能调用 getMediaProjection()
        startForegroundWithNotification()

        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Toast.makeText(this, "未获取到录屏授权，无法启动悬浮翻译", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        releaseMediaProjectionResources()

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            projectionManager.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            Toast.makeText(this, "初始化录屏失败：${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        if (projection == null) {
            Toast.makeText(this, "获取 MediaProjection 失败", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        mediaProjection = projection
        // Android 14+ 要求在 createVirtualDisplay 前先注册回调
        projection.registerCallback(projectionCallback, mainHandler)

        updateScreenMetrics()
        setupVirtualDisplay(projection)
        showFloatingOverlays()

        isRunning = true
        Toast.makeText(this, "悬浮翻译已启动，请切换到游戏界面", Toast.LENGTH_SHORT).show()
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val oldW = screenWidth
        val oldH = screenHeight
        updateScreenMetrics()
        if (oldW != screenWidth || oldH != screenHeight) {
            resizeVirtualDisplayForNewMetrics()
            repositionOverlaysAfterScreenChange()
            forceRescanCurrentFrame = true
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        requestTokenGen.incrementAndGet()
        stopAutoMode()

        translator.cancelActiveCall()

        removeSelectionOverlay()
        removeFloatingOverlays()

        captureExecutor.shutdownNow()
        releaseMediaProjectionResources()

        synchronized(captureLock) {
            lastFullScreenBitmap?.recycle()
            lastFullScreenBitmap = null
        }

        prefsManager.unregisterChangeListener(prefsChangeListener)

        try {
            textRecognizer.close()
        } catch (_: Exception) {
        }

        offlineTranslator.close()

        super.onDestroy()
    }

    private fun startForegroundWithNotification() {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        notificationManager.createNotificationChannel(channel)

        val openMainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openMainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_content))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        val foregroundServiceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundServiceType)
    }

    private fun updateScreenMetrics() {
        val metrics = resources.displayMetrics
        screenDensityDpi = metrics.densityDpi

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            screenWidth = bounds.width().coerceAtLeast(1)
            screenHeight = bounds.height().coerceAtLeast(1)
        } else {
            val realMetrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(realMetrics)
            screenWidth = realMetrics.widthPixels.coerceAtLeast(1)
            screenHeight = realMetrics.heightPixels.coerceAtLeast(1)
            screenDensityDpi = realMetrics.densityDpi
        }
    }

    private fun setupVirtualDisplay(projection: MediaProjection) {
        synchronized(captureLock) {
            imageReader?.close()
            val reader = ImageReader.newInstance(
                screenWidth,
                screenHeight,
                PixelFormat.RGBA_8888,
                2
            )
            imageReader = reader
            virtualDisplay = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                screenWidth,
                screenHeight,
                screenDensityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null
            )
        }
    }

    private fun resizeVirtualDisplayForNewMetrics() {
        synchronized(captureLock) {
            val vd = virtualDisplay ?: return
            val oldReader = imageReader
            val newReader = ImageReader.newInstance(
                screenWidth,
                screenHeight,
                PixelFormat.RGBA_8888,
                2
            )
            try {
                vd.resize(screenWidth, screenHeight, screenDensityDpi)
                vd.surface = newReader.surface
                imageReader = newReader
                oldReader?.close()
                lastFullScreenBitmap?.recycle()
                lastFullScreenBitmap = null
            } catch (_: Exception) {
                newReader.close()
            }
        }
    }

    private fun releaseMediaProjectionResources() {
        synchronized(captureLock) {
            try {
                virtualDisplay?.release()
            } catch (_: Exception) {
            }
            virtualDisplay = null

            try {
                imageReader?.close()
            } catch (_: Exception) {
            }
            imageReader = null
        }

        mediaProjection?.let { projection ->
            try {
                projection.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            try {
                projection.stop()
            } catch (_: Exception) {
            }
        }
        mediaProjection = null
    }

    private fun showFloatingOverlays() {
        if (panelView == null) {
            createControlPanelOverlay()
        }
        if (translationView == null) {
            createTranslationOverlay()
        }
    }

    private fun createControlPanelOverlay() {
        val view = LayoutInflater.from(this).inflate(R.layout.layout_floating_panel, null)
        val density = resources.displayMetrics.density

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth - (68 * density).roundToInt()).coerceAtLeast(0)
            y = (screenHeight * 0.28f).roundToInt()
        }

        val dragHandle = view.findViewById<View>(R.id.tvDragHandle)
        val btnSelect = view.findViewById<TextView>(R.id.btnSelectArea)
        val btnOnce = view.findViewById<TextView>(R.id.btnTranslateOnce)
        val btnAuto = view.findViewById<TextView>(R.id.btnToggleAuto)
        val btnMode = view.findViewById<TextView>(R.id.btnToggleMode)
        btnToggleAuto = btnAuto
        btnToggleMode = btnMode

        // 为拖动把手与四个按钮绑定统一的「拖动移动 + 轻点触发」手势，单手操作更顺滑
        attachDragOrClickTouch(dragHandle, view, params, onClick = null)
        attachDragOrClickTouch(btnSelect, view, params) {
            openSelectionOverlay()
        }
        attachDragOrClickTouch(btnOnce, view, params) {
            triggerCaptureAndTranslate(isManual = true)
        }
        attachDragOrClickTouch(btnAuto, view, params) {
            toggleAutoMode()
        }
        attachDragOrClickTouch(btnMode, view, params) {
            toggleTranslationMode()
        }

        windowManager.addView(view, params)
        panelView = view
        panelParams = params
        updateAutoButtonAppearance()
        updateModeButtonAppearance()
    }

    private fun createTranslationOverlay() {
        val view = LayoutInflater.from(this).inflate(R.layout.layout_translation_overlay, null)
        val density = resources.displayMetrics.density
        val boxWidth = (screenWidth * 0.88f).roundToInt().coerceAtMost((560 * density).roundToInt())

        val captureRect = prefsManager.getCaptureRect(screenWidth, screenHeight)
        val initialY = computeSuggestedTranslationY(captureRect)

        val params = WindowManager.LayoutParams(
            boxWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenWidth - boxWidth) / 2).coerceAtLeast(0)
            y = initialY
        }

        tvTranslatedText = view.findViewById(R.id.tvTranslatedText)

        // 支持自由拖动；轻点译文框即可隐藏
        attachDragOrClickTouch(view, view, params) {
            view.visibility = View.GONE
        }

        // 启动时默认先隐藏，首次翻译或报错时自动显示
        view.visibility = View.GONE
        windowManager.addView(view, params)
        translationView = view
        translationParams = params
    }

    private fun computeSuggestedTranslationY(captureRect: Rect): Int {
        val density = resources.displayMetrics.density
        val estimatedBoxH = (108 * density).roundToInt()
        val margin = (10 * density).roundToInt()
        val topSafeMargin = (36 * density).roundToInt()

        return if (captureRect.top - estimatedBoxH - margin >= topSafeMargin) {
            // 默认贴近框选区域上方，避免遮挡英文台词导致二次截屏 OCR 失败
            captureRect.top - estimatedBoxH - margin
        } else {
            // 若选区本身很靠顶部，则覆盖在选区上方或贴近顶部安全位置
            captureRect.top.coerceAtLeast(topSafeMargin)
        }
    }

    private fun repositionOverlaysAfterScreenChange() {
        val density = resources.displayMetrics.density
        panelView?.let { pv ->
            panelParams?.let { pp ->
                pp.x = pp.x.coerceIn(0, (screenWidth - (60 * density).roundToInt()).coerceAtLeast(0))
                pp.y = pp.y.coerceIn(0, (screenHeight - (205 * density).roundToInt()).coerceAtLeast(0))
                try {
                    windowManager.updateViewLayout(pv, pp)
                } catch (_: Exception) {
                }
            }
        }

        translationView?.let { tv ->
            translationParams?.let { tp ->
                val newWidth = (screenWidth * 0.88f).roundToInt().coerceAtMost((560 * density).roundToInt())
                tp.width = newWidth
                tp.x = ((screenWidth - newWidth) / 2).coerceAtLeast(0)
                tp.y = computeSuggestedTranslationY(prefsManager.getCaptureRect(screenWidth, screenHeight))
                try {
                    windowManager.updateViewLayout(tv, tp)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun openSelectionOverlay() {
        if (isSelectionMode) return
        isSelectionMode = true

        // 框选期间暂时隐藏控制台与译文框，避免遮挡画面
        panelView?.visibility = View.GONE
        translationView?.visibility = View.GONE

        val overlay = SelectionOverlayView(
            context = this,
            onRegionSelected = { rect ->
                prefsManager.saveCaptureRect(rect, screenWidth, screenHeight)
                removeSelectionOverlay()
                panelView?.visibility = View.VISIBLE

                // 框选完成后，把译文框贴近框选区域上方
                translationView?.let { tv ->
                    translationParams?.let { tp ->
                        tp.y = computeSuggestedTranslationY(rect)
                        try {
                            windowManager.updateViewLayout(tv, tp)
                        } catch (_: Exception) {
                        }
                    }
                }

                // 重置去重缓存并立即翻译一次新区域
                lastSourceText = ""
                lastNormalizedText = ""
                forceRescanCurrentFrame = true
                Toast.makeText(this, "已保存框选区域 (${rect.width()}×${rect.height()})", Toast.LENGTH_SHORT).show()
                triggerCaptureAndTranslate(isManual = true)
            },
            onSelectionCancelled = {
                removeSelectionOverlay()
                panelView?.visibility = View.VISIBLE
            }
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        windowManager.addView(overlay, params)
        selectionView = overlay
    }

    private fun removeSelectionOverlay() {
        selectionView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        selectionView = null
        isSelectionMode = false
    }

    private fun removeFloatingOverlays() {
        panelView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        panelView = null
        panelParams = null
        btnToggleAuto = null
        btnToggleMode = null

        translationView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        translationView = null
        translationParams = null
        tvTranslatedText = null
    }

    private fun toggleAutoMode() {
        if (isAutoMode) {
            stopAutoMode()
        } else {
            isAutoMode = true
            updateAutoButtonAppearance()
            mainHandler.removeCallbacks(autoScanRunnable)
            mainHandler.post(autoScanRunnable)
        }
    }

    private fun stopAutoMode() {
        isAutoMode = false
        mainHandler.removeCallbacks(autoScanRunnable)
        updateAutoButtonAppearance()
    }

    private fun updateAutoButtonAppearance() {
        val btn = btnToggleAuto ?: return
        if (isAutoMode) {
            btn.setText(R.string.panel_auto_on)
            btn.setBackgroundResource(R.drawable.bg_panel_btn_active)
        } else {
            btn.setText(R.string.panel_auto_off)
            btn.setBackgroundResource(R.drawable.bg_panel_btn)
        }
    }

    private fun toggleTranslationMode() {
        val nextOffline = !prefsManager.isOfflineMode
        prefsManager.isOfflineMode = nextOffline
        onTranslationModeSynced()
        val modeTip = if (nextOffline) "已切换为离线翻译" else "已切换为在线 API 翻译"
        Toast.makeText(this, modeTip, Toast.LENGTH_SHORT).show()
    }

    private fun onTranslationModeSynced() {
        val currentOffline = prefsManager.isOfflineMode
        updateModeButtonAppearance()
        if (currentOffline != lastKnownOfflineMode) {
            lastKnownOfflineMode = currentOffline
            // 切换模式后使旧请求失效并清空上次去重原文，方便立即用新引擎重翻当前句
            requestTokenGen.incrementAndGet()
            translator.cancelActiveCall()
            lastSourceText = ""
            lastNormalizedText = ""
            forceRescanCurrentFrame = true
        }
    }

    private fun updateModeButtonAppearance() {
        val btn = btnToggleMode ?: return
        if (prefsManager.isOfflineMode) {
            btn.setText(R.string.panel_mode_offline)
            btn.setBackgroundResource(R.drawable.bg_panel_btn_offline)
        } else {
            btn.setText(R.string.panel_mode_online)
            btn.setBackgroundResource(R.drawable.bg_panel_btn)
        }
    }

    /**
     * 触发一次截屏 -> 裁剪 -> ML Kit 离线 OCR -> 断行合并与去重 -> 离线或 SSE 流式在线翻译
     */
    private fun triggerCaptureAndTranslate(isManual: Boolean) {
        if (isSelectionMode || !isRunning) return

        val manualTriggerToken = if (isManual) {
            // 手动单次点击时立即取消上一个未完成的网络请求，优先响应本次操作
            val token = requestTokenGen.incrementAndGet()
            translator.cancelActiveCall()
            token
        } else {
            if (!isOcrBusy.compareAndSet(false, true)) {
                return
            }
            0L
        }

        if (captureExecutor.isShutdown) {
            if (!isManual) isOcrBusy.set(false)
            return
        }

        try {
            captureExecutor.execute {
                val allowCached = isManual || forceRescanCurrentFrame
                forceRescanCurrentFrame = false

                val croppedBitmap = captureAndCropBitmap(allowCachedFrame = allowCached)
                if (croppedBitmap == null) {
                    if (!isManual) isOcrBusy.set(false)
                    if (isManual) {
                        mainHandler.post {
                            if (isRunning && manualTriggerToken == requestTokenGen.get()) {
                                showTranslationMessage("未能截取屏幕画面，请稍后重试")
                            }
                        }
                    }
                    return@execute
                }

                val inputImage = InputImage.fromBitmap(croppedBitmap, 0)
                textRecognizer.process(inputImage)
                    .addOnSuccessListener { visionText ->
                        if (!isRunning) return@addOnSuccessListener
                        if (isManual && manualTriggerToken != requestTokenGen.get()) {
                            return@addOnSuccessListener
                        }

                        // 将多行英文台词的换行与多余空白合并为单个空格，防止多行长句被截断腰斩
                        val mergedText = visionText.text
                            .replace("\r\n", "\n")
                            .replace('\r', '\n')
                            .replace(OCR_LINE_BREAK_REGEX, " ")
                            .replace(MULTI_SPACE_REGEX, " ")
                            .trim()

                        val normalized = normalizeForDedup(mergedText)
                        if (mergedText.isEmpty() || normalized.isEmpty()) {
                            if (isManual) {
                                showTranslationMessage("未识别到英文台词，请重新框选台词区域")
                            }
                            return@addOnSuccessListener
                        }

                        // 自动模式下，若与上次已派发翻译的文本一致（或去除标点空白后一致），直接跳过不打断在途流式输出
                        if (!isManual && (mergedText == lastSourceText || normalized == lastNormalizedText)) {
                            return@addOnSuccessListener
                        }

                        // 确认出现新台词（或手动重翻）：生成新原子令牌并取消上一句尚未完成的旧请求
                        val currentToken = requestTokenGen.incrementAndGet()
                        translator.cancelActiveCall()
                        lastSourceText = mergedText
                        lastNormalizedText = normalized

                        showTranslationMessage("翻译中...")

                        if (prefsManager.isOfflineMode) {
                            offlineTranslator.translate(
                                text = mergedText,
                                onSuccess = { translated ->
                                    mainHandler.post {
                                        if (!isRunning || currentToken != requestTokenGen.get()) return@post
                                        showTranslationMessage(translated)
                                    }
                                },
                                onError = { errMsg ->
                                    mainHandler.post {
                                        if (!isRunning || currentToken != requestTokenGen.get()) return@post
                                        showTranslationMessage(errMsg)
                                    }
                                }
                            )
                        } else {
                            dispatchStreamingOnlineTranslate(
                                englishText = mergedText,
                                currentToken = currentToken
                            )
                        }
                    }
                    .addOnFailureListener { error ->
                        if (!isRunning) return@addOnFailureListener
                        if (isManual && manualTriggerToken == requestTokenGen.get()) {
                            showTranslationMessage("离线 OCR 失败：${error.message ?: "未知错误"}")
                        }
                    }
                    .addOnCompleteListener {
                        if (!isManual) {
                            isOcrBusy.set(false)
                        }
                        // 等 ML Kit 完整读取完毕后再回收裁剪 Bitmap，防止内存泄漏
                        if (!croppedBitmap.isRecycled) {
                            croppedBitmap.recycle()
                        }
                    }
            }
        } catch (_: Exception) {
            if (!isManual) isOcrBusy.set(false)
        }
    }

    /**
     * 发起在线 SSE 流式翻译，并以约 50ms 节流间隔在主线程实时刷新悬浮窗译文
     */
    private fun dispatchStreamingOnlineTranslate(
        englishText: String,
        currentToken: Long
    ) {
        var lastUiUpdateMs = 0L
        var pendingPartialText = ""
        var isFlushScheduled = false

        val flushStreamRunnable = Runnable {
            isFlushScheduled = false
            if (!isRunning || currentToken != requestTokenGen.get()) return@Runnable
            if (pendingPartialText.isNotEmpty()) {
                lastUiUpdateMs = SystemClock.uptimeMillis()
                showTranslationMessage(pendingPartialText)
            }
        }

        translator.translateAsync(
            apiUrl = prefsManager.apiUrl,
            apiKey = prefsManager.apiKey,
            model = prefsManager.modelName,
            englishText = englishText,
            onStreamUpdate = { partialText ->
                if (isRunning && currentToken == requestTokenGen.get()) {
                    mainHandler.post {
                        if (!isRunning || currentToken != requestTokenGen.get()) return@post
                        pendingPartialText = partialText
                        val now = SystemClock.uptimeMillis()
                        val elapsed = now - lastUiUpdateMs
                        if (elapsed >= STREAM_UI_THROTTLE_MS) {
                            mainHandler.removeCallbacks(flushStreamRunnable)
                            isFlushScheduled = false
                            lastUiUpdateMs = now
                            showTranslationMessage(partialText)
                        } else if (!isFlushScheduled) {
                            isFlushScheduled = true
                            mainHandler.postDelayed(
                                flushStreamRunnable,
                                (STREAM_UI_THROTTLE_MS - elapsed).coerceAtLeast(10L)
                            )
                        }
                    }
                }
            },
            onResult = { result ->
                mainHandler.post {
                    mainHandler.removeCallbacks(flushStreamRunnable)
                    isFlushScheduled = false
                    if (!isRunning || currentToken != requestTokenGen.get()) return@post
                    result.onSuccess { translated ->
                        showTranslationMessage(translated)
                    }.onFailure { error ->
                        val errMsg = error.message ?: "未知错误"
                        showTranslationMessage("翻译失败：$errMsg")
                    }
                }
            }
        )
    }

    /**
     * 从 ImageReader 获取最新一帧并按保存的 Rect 裁剪，严格保证 image.close()
     */
    private fun captureAndCropBitmap(allowCachedFrame: Boolean): Bitmap? {
        synchronized(captureLock) {
            val reader = imageReader ?: return null
            val image = try {
                reader.acquireLatestImage()
            } catch (_: Exception) {
                null
            }

            if (image != null) {
                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * image.width
                    val paddedWidth = image.width + if (pixelStride > 0) rowPadding / pixelStride else 0

                    val rawBitmap = Bitmap.createBitmap(
                        paddedWidth.coerceAtLeast(image.width),
                        image.height,
                        Bitmap.Config.ARGB_8888
                    )
                    rawBitmap.copyPixelsFromBuffer(buffer)

                    val cleanFullBitmap = if (rawBitmap.width != image.width) {
                        Bitmap.createBitmap(rawBitmap, 0, 0, image.width, image.height).also {
                            if (it !== rawBitmap) rawBitmap.recycle()
                        }
                    } else {
                        rawBitmap
                    }

                    lastFullScreenBitmap?.recycle()
                    lastFullScreenBitmap = cleanFullBitmap
                } catch (_: Exception) {
                    return null
                } finally {
                    // 务必立即关闭 Image，避免阻塞 VirtualDisplay 或内存泄漏
                    image.close()
                }
            } else if (!allowCachedFrame) {
                // 自动模式下没有新帧说明画面完全未变化，直接跳过
                return null
            }

            val fullBitmap = lastFullScreenBitmap ?: return null
            if (fullBitmap.isRecycled) return null

            val rect = prefsManager.getCaptureRect(fullBitmap.width, fullBitmap.height)
            val cropX = rect.left.coerceIn(0, fullBitmap.width - 1)
            val cropY = rect.top.coerceIn(0, fullBitmap.height - 1)
            val cropW = (rect.right - cropX).coerceIn(1, fullBitmap.width - cropX)
            val cropH = (rect.bottom - cropY).coerceIn(1, fullBitmap.height - cropY)

            return try {
                val cropped = Bitmap.createBitmap(fullBitmap, cropX, cropY, cropW, cropH)
                if (cropped === fullBitmap) {
                    fullBitmap.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    cropped
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun normalizeForDedup(text: String): String {
        return text.lowercase().replace(NON_ALNUM_REGEX, "")
    }

    private fun showTranslationMessage(message: String) {
        val box = translationView ?: return
        val tv = tvTranslatedText ?: return
        tv.text = message
        if (box.visibility != View.VISIBLE && !isSelectionMode) {
            box.visibility = View.VISIBLE
        }
    }

    /**
     * 通用悬浮窗触摸处理器：移动超过阈值则拖动整个悬浮窗，未超过则视为点击事件
     */
    private fun attachDragOrClickTouch(
        targetView: View,
        overlayRoot: View,
        layoutParams: WindowManager.LayoutParams,
        onClick: (() -> Unit)?
    ) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var hasMoved = false

        targetView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    hasMoved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!hasMoved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        hasMoved = true
                    }
                    if (hasMoved) {
                        val maxX = (screenWidth - overlayRoot.width).coerceAtLeast(0)
                        val maxY = (screenHeight - overlayRoot.height).coerceAtLeast(0)
                        layoutParams.x = (initialX + dx).coerceIn(0, maxX)
                        layoutParams.y = (initialY + dy).coerceIn(0, maxY)
                        try {
                            windowManager.updateViewLayout(overlayRoot, layoutParams)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!hasMoved) {
                        onClick?.invoke()
                    }
                    true
                }

                else -> false
            }
        }
    }

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val NOTIFICATION_CHANNEL_ID = "vn_translator_capture_channel"
        private const val NOTIFICATION_ID = 1001
        private const val VIRTUAL_DISPLAY_NAME = "VNTranslatorCapture"
        private const val STREAM_UI_THROTTLE_MS = 50L

        private val OCR_LINE_BREAK_REGEX = Regex("\\s*\\n+\\s*")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val NON_ALNUM_REGEX = Regex("[^\\p{L}\\p{N}]")

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}

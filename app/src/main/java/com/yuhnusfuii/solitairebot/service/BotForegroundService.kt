package com.yuhnusfuii.solitairebot.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.yuhnusfuii.solitairebot.R
import com.yuhnusfuii.solitairebot.engine.AdDetector
import com.yuhnusfuii.solitairebot.engine.CardRecognizer
import com.yuhnusfuii.solitairebot.engine.SolitaireSolver
import com.yuhnusfuii.solitairebot.model.BotMove
import com.yuhnusfuii.solitairebot.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class BotForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var screenWidth = 0
    private var screenHeight = 0
    private var screenDensity = 0

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var btnToggle: Button? = null
    private var btnSpeed: TextView? = null
    private var tvStatus: TextView? = null

    private val recognizer = CardRecognizer()
    private val solver = SolitaireSolver()

    private var isBotRunning = false
    private var botLoopJob: Job? = null
    private var speedIndex = 1 // 0=Slow, 1=Normal, 2=Fast
    private var nonGameStreak = 0
    private var lastAdActionTimeMs = 0L

    private val speedLabels = arrayOf("0.5x", "1x", "2x")
    private val speedDelaysMs = longArrayOf(1100L, 680L, 400L)
    private val dragDurationsMs = longArrayOf(340L, 260L, 190L)

    override fun onCreate() {
        super.onCreate()
        isServiceActive = true
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                startForegroundWithNotification()
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    setupMediaProjection(resultCode, resultData)
                    showOverlay()
                } else {
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithNotification() {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.notif_running_title))
            .setContentText(getString(R.string.notif_running_text))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent) {
        releaseProjection()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpManager.getMediaProjection(resultCode, data) ?: return
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    updateStatus("Chụp màn hình đã dừng.")
                    stopBotLoop()
                }
            }
        }, mainHandler)

        val reader = ImageReader.newInstance(
            screenWidth, screenHeight, PixelFormat.RGBA_8888, 2
        )
        val vd = projection.createVirtualDisplay(
            "SolitaireBotCapture",
            screenWidth, screenHeight, screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )

        mediaProjection = projection
        imageReader = reader
        virtualDisplay = vd
    }

    private fun captureFrame(): Bitmap? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return null

        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * screenWidth

            val raw = Bitmap.createBitmap(
                screenWidth + rowPadding / pixelStride,
                screenHeight,
                Bitmap.Config.ARGB_8888
            )
            raw.copyPixelsFromBuffer(buffer)
            if (rowPadding == 0) {
                raw
            } else {
                val cropped = Bitmap.createBitmap(raw, 0, 0, screenWidth, screenHeight)
                raw.recycle()
                cropped
            }
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun showOverlay() {
        if (overlayView != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val view = LayoutInflater.from(this).inflate(R.layout.layout_floating_overlay, null)
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 180
        }

        btnToggle = view.findViewById(R.id.btnOverlayToggle)
        btnSpeed = view.findViewById(R.id.btnOverlaySpeed)
        tvStatus = view.findViewById(R.id.tvOverlayStatus)
        val btnStep: Button = view.findViewById(R.id.btnOverlayStep)
        val btnScan: Button = view.findViewById(R.id.btnOverlayScan)
        val btnClose: TextView = view.findViewById(R.id.btnOverlayClose)

        btnToggle?.setOnClickListener {
            if (isBotRunning) {
                stopBotLoop()
            } else {
                startBotLoop()
            }
        }

        btnStep.setOnClickListener {
            if (!isBotRunning) {
                scope.launch { executeSingleStep() }
            }
        }

        btnScan.setOnClickListener {
            scope.launch {
                val frame = captureFrame()
                if (frame == null) {
                    updateStatus("Chưa lấy được khung hình.")
                } else {
                    val board = recognizer.recognize(frame)
                    frame.recycle()
                    val msg = if (!board.isGameScreen) {
                        "Không phải màn hình game Solitaire"
                    } else {
                        board.summary()
                    }
                    updateStatus(msg)
                }
            }
        }

        btnSpeed?.setOnClickListener {
            speedIndex = (speedIndex + 1) % speedLabels.size
            btnSpeed?.text = speedLabels[speedIndex]
            updateStatus("Tốc độ: ${speedLabels[speedIndex]}")
        }

        btnClose.setOnClickListener {
            stopSelf()
        }

        // Allow dragging the overlay anywhere on screen
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    false
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (kotlin.math.abs(dx) > 4 || kotlin.math.abs(dy) > 4) {
                        params.x = initialX + dx
                        params.y = initialY + dy
                        wm.updateViewLayout(view, params)
                    }
                    true
                }

                else -> false
            }
        }

        overlayView = view
        wm.addView(view, params)
    }

    private fun startBotLoop() {
        if (!SolitaireAccessibilityService.isConnected) {
            updateStatus("Hãy bật Trợ năng (Accessibility) cho Bot!")
            return
        }
        solver.reset()
        nonGameStreak = 0
        lastAdActionTimeMs = 0L
        isBotRunning = true
        mainHandler.post {
            btnToggle?.text = "⏸ Dừng"
            btnToggle?.setBackgroundColor(0xFFEF4444.toInt())
        }
        updateStatus("Bot đang chạy...")

        botLoopJob = scope.launch {
            while (isActive && isBotRunning) {
                val keepGoing = executeSingleStep()
                if (!keepGoing) {
                    stopBotLoop()
                    break
                }
                delay(speedDelaysMs[speedIndex])
            }
        }
    }

    private fun stopBotLoop() {
        isBotRunning = false
        botLoopJob?.cancel()
        botLoopJob = null
        mainHandler.post {
            btnToggle?.text = "▶ Chạy"
            btnToggle?.setBackgroundColor(0xFF22C55E.toInt())
        }
    }

    private suspend fun executeSingleStep(): Boolean {
        val acc = SolitaireAccessibilityService.instance
        if (acc == null) {
            updateStatus("Thiếu quyền Trợ năng (Accessibility)!")
            return false
        }

        val frame = captureFrame()
        if (frame == null) {
            updateStatus("Đang chờ khung hình...")
            return true
        }

        val board = recognizer.recognize(frame)

        // Smart ad / popup handling: never spam-tap ad content
        if (!board.isGameScreen) {
            nonGameStreak++
            val now = System.currentTimeMillis()
            if (nonGameStreak >= 2 && now - lastAdActionTimeMs >= 3500L) {
                lastAdActionTimeMs = now
                // 1) Try locating a crisp top-right / top-left X close icon first
                val closeBtn = AdDetector.findCloseButton(frame)
                frame.recycle()
                if (closeBtn != null) {
                    updateStatus("📺 Thấy nút đóng QC, đang đóng...")
                    acc.performTap(closeBtn.x, closeBtn.y)
                } else {
                    // 2) Otherwise send safe BACK action (dismisses dialogs & skippable ads)
                    updateStatus("📺 Phát hiện quảng cáo/popup — thử BACK...")
                    acc.performBack()
                }
            } else {
                frame.recycle()
                updateStatus("📺 Đang chờ qua quảng cáo... (${nonGameStreak})")
            }
            delay(1100L)
            return true
        }

        // Back on the game screen
        frame.recycle()
        if (nonGameStreak > 0) {
            nonGameStreak = 0
            updateStatus("✓ Đã qua quảng cáo, tiếp tục chơi!")
        }

        return when (val move = solver.chooseNextMove(board)) {
            is BotMove.Drag -> {
                updateStatus(move.description)
                acc.performDrag(
                    move.startX, move.startY,
                    move.endX, move.endY,
                    durationMs = dragDurationsMs[speedIndex]
                )
                true
            }

            is BotMove.Tap -> {
                updateStatus(move.description)
                acc.performTap(move.x, move.y)
                true
            }

            is BotMove.Wait -> {
                updateStatus(move.reason)
                true
            }

            is BotMove.GameWon -> {
                updateStatus("🏆 Đã thắng ván bài!")
                false
            }

            is BotMove.Stuck -> {
                updateStatus("⚠ ${move.reason}")
                false
            }
        }
    }

    private fun updateStatus(text: String) {
        mainHandler.post {
            tvStatus?.text = text
        }
    }

    private fun releaseProjection() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
    }

    private fun removeOverlay() {
        overlayView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (_: Exception) {
            }
        }
        overlayView = null
    }

    override fun onDestroy() {
        isServiceActive = false
        stopBotLoop()
        removeOverlay()
        releaseProjection()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.yuhnusfuii.solitairebot.ACTION_START"
        const val ACTION_STOP = "com.yuhnusfuii.solitairebot.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val CHANNEL_ID = "solitaire_bot_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isServiceActive: Boolean = false
            private set
    }
}

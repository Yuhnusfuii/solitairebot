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
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.yuhnusfuii.solitairebot.R
import com.yuhnusfuii.solitairebot.engine.AdDetector
import com.yuhnusfuii.solitairebot.engine.CardRecognizer
import com.yuhnusfuii.solitairebot.engine.DealBook
import com.yuhnusfuii.solitairebot.engine.PixelImage
import com.yuhnusfuii.solitairebot.engine.SolitaireSolver
import com.yuhnusfuii.solitairebot.model.BoardState
import com.yuhnusfuii.solitairebot.model.BotMove
import com.yuhnusfuii.solitairebot.model.Popup
import com.yuhnusfuii.solitairebot.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.hypot

class BotForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val grabber = ScreenGrabber(mainHandler)

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var btnToggle: Button? = null
    private var btnSpeed: TextView? = null
    private var tvStatus: TextView? = null

    private val recognizer = CardRecognizer()
    /** Survives restarts: every level is dealt the same way each time. */
    private val notes by lazy { getSharedPreferences("levels", MODE_PRIVATE) }
    private val solver by lazy {
        SolitaireSolver(book = DealBook(notes.getString("deals", "").orEmpty()) { notes.edit().putString("deals", it).apply() })
    }

    /** Only one step may touch the screen at a time. */
    private val stepMutex = Mutex()

    @Volatile
    private var isBotRunning = false
    private var botLoopJob: Job? = null
    private var speedIndex = 1 // 0=Slow, 1=Normal, 2=Fast
    private var nonGameStreak = 0
    private var blindStreak = 0
    private var lostStreak = 0
    private var replayTaps = 0
    private var lastReplayMs = 0L
    /** The board without a move left, and since when; the game needs a moment to notice it as well. */
    private var stuckSig = ""
    private var stuckSinceMs = 0L
    private var dragPatienceMs = 0L
    private var lastActionMs = 0L
    private var lastWasDraw = false
    private var drawMs = 240L
    private var landingMs = LANDING_MS
    private var landingFloorMs = 300L
    private var unreadableStreak = 0
    private var lastBoardSig = ""
    private var lastAdActionTimeMs = 0L

    private val speedLabels = arrayOf("0.5x", "1x", "2x")
    private val speedDelaysMs = longArrayOf(700L, 250L, 0L)
    private val dragDurationsMs = longArrayOf(380L, 260L, 200L)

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
        // A restart without the user's capture consent could not do anything
        return START_NOT_STICKY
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
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpManager.getMediaProjection(resultCode, data) ?: return
        grabber.start(projection, metrics.widthPixels, metrics.heightPixels, metrics.densityDpi) {
            // The accessibility screenshot takes over on Android 11+
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                updateStatus(CAPTURE_LOST)
                stopBotLoop()
            }
        }
    }

    private suspend fun readBoard(preferScreenshot: Boolean = false): BoardState? {
        val frame = grabber.grab(preferScreenshot) ?: return null
        val image = PixelImage.from(frame)
        frame.recycle()
        return recognizer.recognize(image)
    }

    /**
     * Waits until two consecutive reads agree, so a card in flight is never taken for a real
     * position. One read is enough if it shows what the last move had to lead to. Returns the last
     * read after the timeout.
     */
    private suspend fun readSettledBoard(preferScreenshot: Boolean): BoardState? {
        var previous: BoardState? = null
        var usable = 0
        repeat(12) { tries ->
            // With a pile still covered, the card needs to have had the time to land
            val landed = SystemClock.uptimeMillis() - lastActionMs >= landingMs
            val seen = readBoard(preferScreenshot) ?: return previous
            val board = if (landed && seen.unreadable) solver.complete(seen, allowNew = true) ?: seen else seen
            if (!board.isGameScreen) return board
            // Exactly what the last move had to produce: no need for a second look
            if (solver.isExpected(board)) {
                // Learn how long a draw takes on this phone, so that the first look comes just in time
                if (lastWasDraw) drawMs = (if (tries == 0) drawMs - 8 else drawMs + 60).coerceIn(120L, 500L)
                else landingMs = maxOf(landingFloorMs, landingMs - 10)
                return board
            }
            val same = previous?.stateSignature() == board.stateSignature()
            usable = if (same) usable + 1 else 0
            // A stable but inconsistent read gets a few more chances
            if (usable >= 1 && !board.unreadable) return board
            previous = board
            // Everything in its place and only a new card to confirm: look again at once
            delay(if (solver.complete(board, allowNew = true) != null) 60L else if (board.unreadable) 90L else 140L)
        }
        return previous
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
                val board = readBoard()
                updateStatus(
                    when {
                        board == null -> CAPTURE_LOST
                        !board.isGameScreen -> "Không phải màn hình game Solitaire"
                        board.unreadable -> "(chưa chắc) ${board.summary()}"
                        else -> board.summary()
                    }
                )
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
        nonGameStreak = 0
        blindStreak = 0
        unreadableStreak = 0
        lostStreak = 0
        replayTaps = 0
        stuckSig = ""
        lastBoardSig = ""
        botLoopJob?.cancel()
        lastAdActionTimeMs = 0L
        isBotRunning = true
        mainHandler.post {
            btnToggle?.text = "⏸ Dừng"
            btnToggle?.backgroundTintList = ColorStateList.valueOf(0xFFEF4444.toInt())
        }
        updateStatus("Bot đang chạy...")

        botLoopJob = scope.launch {
            stepMutex.withLock { solver.reset() }
            lastActionMs = 0L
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
            btnToggle?.backgroundTintList = ColorStateList.valueOf(0xFF22C55E.toInt())
        }
    }

    private suspend fun executeSingleStep(): Boolean = stepMutex.withLock { step() }

    private suspend fun step(): Boolean {
        val acc = SolitaireAccessibilityService.instance
        if (acc == null) {
            updateStatus("Thiếu quyền Trợ năng (Accessibility)!")
            return false
        }

        var board = readSettledBoard(preferScreenshot = false)
        // Nothing changed after the last move: make sure we are not looking at an old frame
        if (board != null && board.isGameScreen && board.stateSignature() == lastBoardSig) {
            board = readSettledBoard(preferScreenshot = true)
        }
        if (board == null) {
            if (++blindStreak >= 4) {
                updateStatus(CAPTURE_LOST)
                return false
            }
            updateStatus("Đang chờ khung hình... ($blindStreak)")
            delay(500L)
            return true
        }
        blindStreak = 0

        // Smart ad / popup handling: never spam-tap ad content
        if (!board.isGameScreen) {
            nonGameStreak++
            solver.onInterrupted()
            val now = System.currentTimeMillis()
            if (board.popup == Popup.NO_MOVES) {
                val replay = board.replayButton
                lostStreak++
                if (!solver.worthReplaying) {
                    // Seen twice in a row, so it is not just something flying by
                    if (lostStreak < 2) return true.also { delay(500L) }
                    updateStatus("🃏 Thua rồi, và chơi lại màn này cũng không lật thêm được lá nào mới. Bạn đổi màn khác rồi bấm Chạy nhé!")
                    return false
                }
                if (replay != null && lostStreak >= 2 && now - lastReplayMs > 4000L) {
                    if (++replayTaps > 3) {
                        updateStatus("🃏 Thua rồi. Bạn bấm chơi lại màn này rồi bấm Chạy nhé, bot đã nhớ bài!")
                        return false
                    }
                    lastReplayMs = now
                    updateStatus("🔁 Thua lần ${solver.attemptNumber}, nhưng đã nhớ bài. Chơi lại...")
                    acc.performTap(replay.centerX, replay.centerY)
                } else {
                    updateStatus("🃏 Game báo hết nước đi...")
                }
                if (lostStreak > 25) return false
                delay(600L)
                return true
            }
            lostStreak = 0
            if (board.popup == Popup.DIALOG && nonGameStreak < 6) {
                // The game's own window (such as "Ad break: loading") mostly goes away by itself
                updateStatus("⏳ Game đang hiện bảng thông báo, chờ một chút... ($nonGameStreak)")
                delay(1100L)
                return true
            }
            if (nonGameStreak >= 2 && now - lastAdActionTimeMs >= 3500L) {
                lastAdActionTimeMs = now
                // 1) Try locating a crisp top-right / top-left X close icon first
                val frame = grabber.grab()
                val closeBtn = frame?.let { AdDetector.findCloseButton(it, overlayArea()) }
                frame?.recycle()
                if (closeBtn != null) {
                    updateStatus("📺 Thấy nút đóng QC, đang đóng...")
                    acc.performTap(closeBtn.x, closeBtn.y)
                } else {
                    // 2) Otherwise send safe BACK action (dismisses dialogs & skippable ads)
                    updateStatus("📺 Phát hiện quảng cáo/popup — thử BACK...")
                    acc.performBack()
                }
            } else {
                updateStatus("📺 Đang chờ qua quảng cáo... (${nonGameStreak})")
            }
            delay(1100L)
            return true
        }

        // Back on the game screen
        lostStreak = 0
        replayTaps = 0
        if (nonGameStreak > 0) {
            nonGameStreak = 0
            updateStatus("✓ Đã qua quảng cáo, tiếp tục chơi!")
        }

        // Never act on a board that contradicts itself
        if (board.unreadable) {
            unreadableStreak++
            updateStatus("🔍 Chưa đọc chắc bài, đọc lại... ($unreadableStreak)\n${board.summary()}")
            if (unreadableStreak >= 15) {
                updateStatus("⚠ Không đọc được bài. Kéo bảng nổi ra khỏi vùng bài rồi bấm Chạy lại.")
                return false
            }
            delay(400L)
            return true
        }
        unreadableStreak = 0
        lastBoardSig = board.stateSignature()
        if (stuckSig == lastBoardSig) {
            if (System.currentTimeMillis() - stuckSinceMs < 8000L) return true.also { delay(500L) }
            updateStatus("⚠ Ván này bí rồi. Bạn bấm chơi lại màn này rồi bấm Chạy nhé, bot đã nhớ các lá vừa lật!")
            return false
        }
        stuckSig = ""

        return when (val move = solver.chooseNextMove(board)) {
            is BotMove.Drag -> {
                if (move.attempt > 0) {
                    // Too hasty for this phone: wait longer, and never get this quick again
                    landingFloorMs = maxOf(landingFloorMs, (landingMs + 60L).coerceAtMost(900L))
                    landingMs = (landingMs + 150L).coerceAtMost(1200L)
                }
                val retry = if (move.attempt > 0) " (thử lại ${move.attempt})" else ""
                updateStatus((if (solver.solved) "🎯 " else "") + move.description + retry)
                if (move.preferTap) {
                    acc.performTap(move.startX, move.startY)
                } else {
                    // The card needs longer to catch up on long ways and on slow phones; when a
                    // drag was missed, stay more patient for the rest of the session
                    if (move.attempt > 0) dragPatienceMs = (dragPatienceMs + 150L).coerceAtMost(900L)
                    val distance = hypot(move.endX - move.startX, move.endY - move.startY)
                    acc.performDrag(
                        move.startX, move.startY,
                        move.endX, move.endY,
                        durationMs = dragDurationsMs[speedIndex] + (distance * 0.25f).toLong(),
                        holdMs = 260L + (distance * 0.25f).toLong() + dragPatienceMs
                    )
                }
                lastWasDraw = false
                lastActionMs = SystemClock.uptimeMillis()
                delay(landingMs)
                true
            }

            is BotMove.Tap -> {
                updateStatus((if (solver.solved) "🎯 " else "") + move.description)
                for (tap in 1..move.times) {
                    acc.performTap(move.x, move.y)
                    if (tap == move.times) break
                    // Slow down if the game does not keep up with quick taps
                    delay(minOf(180L + 120L * solver.missedDraws, 600L) + speedDelaysMs[speedIndex] / 2 + if (tap == move.recycleAt) 350L else 0L)
                }
                lastWasDraw = true
                lastActionMs = SystemClock.uptimeMillis()
                delay(drawMs)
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
                if (solver.worthReplaying) {
                    // Wait for the game's own window, which offers to play the level again
                    stuckSig = lastBoardSig
                    stuckSinceMs = System.currentTimeMillis()
                    true
                } else {
                    false
                }
            }
        }
    }

    private fun overlayArea(): Rect? = overlayView?.let { view ->
        val at = IntArray(2)
        view.getLocationOnScreen(at)
        Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
    }

    private fun updateStatus(text: String) {
        mainHandler.post {
            tvStatus?.text = text
        }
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
        grabber.release()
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
        private const val LANDING_MS = 430L
        private const val CAPTURE_LOST = "⚠ Mất quyền chụp màn hình. Mở app Solitaire Bot và bấm Bật Bot lại."

        @Volatile
        var isServiceActive: Boolean = false
            private set
    }
}

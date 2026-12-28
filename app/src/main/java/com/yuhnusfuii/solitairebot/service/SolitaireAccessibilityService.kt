package com.yuhnusfuii.solitairebot.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class SolitaireAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not needed; gestures are driven by BotForegroundService
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    fun performBack(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    suspend fun performTap(x: Float, y: Float, durationMs: Long = 65L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspend(gesture, durationMs)
    }

    /**
     * Press, move, then keep holding before letting go. The game's card trails behind the finger, so
     * releasing right at the end of the movement drops it half way and it springs back.
     */
    suspend fun performDrag(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 260L,
        holdMs: Long = 320L
    ): Boolean {
        val press = StrokeDescription(dot(startX, startY), 0L, 60L, true)
        if (!dispatchGestureSuspend(gestureOf(press), 60L)) return false
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val move = press.continueStroke(path, 0L, durationMs, true)
        if (!dispatchGestureSuspend(gestureOf(move), durationMs)) return false
        return dispatchGestureSuspend(gestureOf(move.continueStroke(dot(endX, endY), 0L, holdMs, false)), holdMs)
    }

    private fun dot(x: Float, y: Float) = Path().apply { moveTo(x, y) }

    private fun gestureOf(stroke: StrokeDescription) = GestureDescription.Builder().addStroke(stroke).build()

    /** Screenshot that needs no MediaProjection (Android 11+), or null when it is not available. */
    suspend fun screenshot(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        // Android refuses a screenshot within 333 ms of the previous one. Waiting for exactly that long
        // is much quicker than being refused and starting over.
        repeat(3) {
            delay((lastShotAt + SHOT_INTERVAL_MS - SystemClock.uptimeMillis()).coerceIn(0L, SHOT_INTERVAL_MS))
            lastShotAt = SystemClock.uptimeMillis()
            val (bitmap, error) = withTimeoutOrNull(2000L) { screenshotOnce() } ?: return null
            if (bitmap != null) return bitmap
            if (error != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return null
        }
        return null
    }

    private var lastShotAt = 0L

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun screenshotOnce(): Pair<Bitmap?, Int> = suspendCancellableCoroutine { cont ->
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val bitmap = result.hardwareBuffer.use { buffer ->
                        Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.let { hw ->
                            hw.copy(Bitmap.Config.ARGB_8888, false).also { hw.recycle() }
                        }
                    }
                    if (cont.isActive) cont.resume(bitmap to 0)
                }

                override fun onFailure(errorCode: Int) {
                    if (cont.isActive) cont.resume(null to errorCode)
                }
            })
        } catch (_: SecurityException) {
            // The user has not re-enabled the service since it gained the screenshot capability
            if (cont.isActive) cont.resume(null to ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS)
        }
    }

    /** Gives up waiting if Android never reports back, which would freeze the bot for good. */
    private suspend fun dispatchGestureSuspend(gesture: GestureDescription, durationMs: Long): Boolean =
        withTimeoutOrNull(durationMs + 1500L) { dispatchOnce(gesture) } ?: false

    private suspend fun dispatchOnce(gesture: GestureDescription): Boolean {
        return suspendCancellableCoroutine { cont ->
            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }
    }

    companion object {
        private const val SHOT_INTERVAL_MS = 340L

        @Volatile
        var instance: SolitaireAccessibilityService? = null
            private set

        val isConnected: Boolean
            get() = instance != null
    }
}

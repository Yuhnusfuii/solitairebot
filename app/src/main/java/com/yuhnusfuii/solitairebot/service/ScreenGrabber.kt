package com.yuhnusfuii.solitairebot.service

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler

/**
 * Supplies the current screen from MediaProjection, or from an accessibility screenshot when the
 * projection is gone. Android ends our projection as soon as another app starts one (for example the
 * built-in screen recorder), and a projection delivers no new frame while the screen is static.
 */
class ScreenGrabber(private val handler: Handler) {

    private val lock = Any()
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var newest: Image? = null

    val isProjectionAlive: Boolean get() = synchronized(lock) { projection != null }

    fun start(mp: MediaProjection, width: Int, height: Int, density: Int, onLost: () -> Unit) {
        release()
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                // Ignore the callback of a projection that was already replaced
                val lost = synchronized(lock) { projection === mp }
                if (lost) {
                    release()
                    onLost()
                }
            }
        }, handler)
        val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        // Always hold the newest frame: on a static screen it stays valid and no other will come
        r.setOnImageAvailableListener({ src ->
            synchronized(lock) {
                if (reader === src) {
                    try {
                        src.acquireLatestImage()?.let {
                            newest?.close()
                            newest = it
                        }
                    } catch (_: IllegalStateException) {
                    }
                }
            }
        }, handler)
        synchronized(lock) {
            projection = mp
            reader = r
        }
        val vd = mp.createVirtualDisplay(
            "SolitaireBotCapture", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler
        )
        synchronized(lock) { display = vd }
    }

    /** @param preferScreenshot take a real screenshot even if the projection looks healthy */
    suspend fun grab(preferScreenshot: Boolean = false): Bitmap? {
        if (!preferScreenshot) fromProjection()?.let { return it }
        return SolitaireAccessibilityService.instance?.screenshot() ?: fromProjection()
    }

    private fun fromProjection(): Bitmap? = synchronized(lock) {
        val image = newest ?: return null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.rewind()
            val raw = Bitmap.createBitmap(
                plane.rowStride / plane.pixelStride, image.height, Bitmap.Config.ARGB_8888
            )
            raw.copyPixelsFromBuffer(buffer)
            if (raw.width == image.width) {
                raw
            } else {
                Bitmap.createBitmap(raw, 0, 0, image.width, image.height).also { raw.recycle() }
            }
        } catch (_: RuntimeException) {
            null
        }
    }

    fun release() {
        val mp = synchronized(lock) {
            newest?.close()
            newest = null
            display?.release()
            display = null
            reader?.close()
            reader = null
            projection.also { projection = null }
        }
        mp?.stop()
    }
}

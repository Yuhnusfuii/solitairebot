package com.yuhnusfuii.solitairebot.engine

import android.graphics.Bitmap

/** Plain ARGB pixel buffer. One bulk copy is far faster than Bitmap.getPixel and runs in JVM tests. */
class PixelImage(val width: Int, val height: Int, val pixels: IntArray) {

    operator fun get(x: Int, y: Int): Int =
        pixels[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]

    companion object {
        fun from(bitmap: Bitmap): PixelImage {
            val px = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return PixelImage(bitmap.width, bitmap.height, px)
        }
    }
}

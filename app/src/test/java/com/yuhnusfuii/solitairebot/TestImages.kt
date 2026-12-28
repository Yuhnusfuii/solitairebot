package com.yuhnusfuii.solitairebot

import com.yuhnusfuii.solitairebot.engine.PixelImage
import java.io.InputStream

/** ImageIO is missing from android.jar but present in the JVM that runs the unit tests. */
object TestImages {
    fun load(input: InputStream): PixelImage {
        val img = Class.forName("javax.imageio.ImageIO").getMethod("read", InputStream::class.java).invoke(null, input)!!
        val c = Class.forName("java.awt.image.BufferedImage")
        val int = Int::class.javaPrimitiveType
        val w = c.getMethod("getWidth").invoke(img) as Int
        val h = c.getMethod("getHeight").invoke(img) as Int
        val px = IntArray(w * h)
        c.getMethod("getRGB", int, int, int, int, IntArray::class.java, int, int).invoke(img, 0, 0, w, h, px, 0, w)
        return PixelImage(w, h, px)
    }

    fun resource(name: String) = load(javaClass.classLoader!!.getResourceAsStream(name)!!)
}

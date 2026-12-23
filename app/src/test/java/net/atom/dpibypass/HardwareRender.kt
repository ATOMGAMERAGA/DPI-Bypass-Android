package net.atom.dpibypass

import android.graphics.Bitmap
import android.view.View

/**
 * Buzlu cam katmanları (RenderNode, RenderEffect) yazılım tuvalinde çizilmez.
 * Görünüm bir RenderNode'a kaydedilip donanımsal çiziciyle bir ImageReader'a basılır.
 */
fun renderHardware(root: View): Bitmap {
    val w = root.width
    val h = root.height
    val node = android.graphics.RenderNode("shot").apply { setPosition(0, 0, w, h) }
    val canvas = node.beginRecording()
    root.draw(canvas)
    node.endRecording()
    val reader = android.media.ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 1)
    val renderer = android.graphics.HardwareRenderer()
    try {
        renderer.setSurface(reader.surface)
        renderer.setContentRoot(node)
        renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
        val image = reader.acquireNextImage()
        val plane = image.planes[0]
        val padded = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(plane.buffer)
        image.close()
        return Bitmap.createBitmap(padded, 0, 0, w, h)
    } finally {
        renderer.destroy()
        reader.close()
    }
}

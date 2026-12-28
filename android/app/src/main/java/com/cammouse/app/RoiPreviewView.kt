package com.cammouse.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.View

/**
 * Miniature grayscale preview of the exact tracked ROI so the user can see
 * desk focus and flash blowout directly.
 */
class RoiPreviewView(context: Context) : View(context) {
    private var bitmap: Bitmap? = null
    private var pixels = IntArray(0)
    private val paint = Paint().apply {
        isFilterBitmap = false // Crisp nearest-neighbor pixels for focus inspection
    }
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val borderPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.parseColor("#448AFF")
    }

    fun updateGray(roi: ByteArray, size: Int) {
        val count = size * size
        if (pixels.size != count) {
            pixels = IntArray(count)
            bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        }
        for (i in 0 until count) {
            val g = roi[i].toInt() and 0xFF
            pixels[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        bitmap?.setPixels(pixels, 0, size, 0, 0, size, size)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val bmp = bitmap ?: return
        srcRect.set(0, 0, bmp.width, bmp.height)
        val side = minOf(width, height)
        val left = (width - side) / 2
        val top = (height - side) / 2
        dstRect.set(left, top, left + side, top + side)
        canvas.drawBitmap(bmp, srcRect, dstRect, paint)
        canvas.drawRect(dstRect, borderPaint)
    }
}

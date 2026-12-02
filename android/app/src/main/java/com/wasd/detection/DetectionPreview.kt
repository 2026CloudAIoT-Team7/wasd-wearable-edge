package com.wasd.detection

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import org.json.JSONArray
import kotlin.math.min
import kotlin.math.roundToInt

class DetectionPreview(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var bitmap: Bitmap? = null
    private var frameWidth = 1
    private var frameHeight = 1
    private var boxes = emptyList<DetectionBox>()
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val image = RectF()
    private val density = resources.displayMetrics.density
    private val overlay = DetectionBoxes(context)

    fun show(bitmap: Bitmap?, frameWidth: Int, frameHeight: Int, detections: JSONArray) {
        val previousWidth = this.frameWidth
        val previousHeight = this.frameHeight
        this.bitmap = bitmap
        this.frameWidth = frameWidth.coerceAtLeast(1)
        this.frameHeight = frameHeight.coerceAtLeast(1)
        if (previousWidth.toLong() * this.frameHeight != this.frameWidth.toLong() * previousHeight) {
            requestLayout()
        }
        boxes = readDetectionBoxes(detections, this.frameWidth, this.frameHeight)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val portrait = frameHeight > frameWidth
        val displayRatio = if (portrait) frameHeight.toFloat() / frameWidth else 0.75f
        val maxHeight = density * if (portrait) 520f else 280f
        val height = min(width * displayRatio, maxHeight).roundToInt()
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = min(width.toFloat() / frameWidth, height.toFloat() / frameHeight)
        val x = (width - frameWidth * scale) / 2f
        val y = (height - frameHeight * scale) / 2f
        image.set(x, y, width - x, height - y)
        bitmap?.let { canvas.drawBitmap(it, null, image, imagePaint) }
        overlay.draw(canvas, image, frameWidth, frameHeight, boxes)
    }
}

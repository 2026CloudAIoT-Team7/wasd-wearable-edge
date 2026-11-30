package com.wasd.detection

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import org.json.JSONArray
import kotlin.math.min
import kotlin.math.roundToInt

class DetectionPreview(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private data class Box(val rect: RectF, val label: String)

    private var bitmap: Bitmap? = null
    private var frameWidth = 1
    private var frameHeight = 1
    private var boxes = emptyList<Box>()
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val density = resources.displayMetrics.density
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(119, 229, 222)
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13 * density
    }
    private val labelBackground = Paint().apply { color = 0xDF102329.toInt() }

    fun show(bitmap: Bitmap?, frameWidth: Int, frameHeight: Int, detections: JSONArray) {
        val previousWidth = this.frameWidth
        val previousHeight = this.frameHeight
        this.bitmap = bitmap
        this.frameWidth = frameWidth.coerceAtLeast(1)
        this.frameHeight = frameHeight.coerceAtLeast(1)
        if (previousWidth.toLong() * this.frameHeight != this.frameWidth.toLong() * previousHeight) {
            requestLayout()
        }
        boxes = buildList {
            for (i in 0 until detections.length()) {
                val obj = detections.optJSONObject(i) ?: continue
                val bbox = obj.optJSONArray("bbox") ?: continue
                val rect = RectF(bbox.optDouble(0).toFloat(), bbox.optDouble(1).toFloat(),
                    bbox.optDouble(2).toFloat(), bbox.optDouble(3).toFloat())
                if (!rect.intersect(0f, 0f, this@DetectionPreview.frameWidth.toFloat(),
                        this@DetectionPreview.frameHeight.toFloat())) continue
                val name = obj.optString("class_name", "")
                val label = if (obj.isNull("track_id")) name else "$name #${obj.optInt("track_id")}"
                add(Box(rect, label))
            }
        }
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
        val image = RectF(x, y, width - x, height - y)
        bitmap?.let { canvas.drawBitmap(it, null, image, imagePaint) }
        val pad = 3 * density
        for ((rect, label) in boxes) {
            val left = x + rect.left * scale
            val top = y + rect.top * scale
            canvas.drawRect(left, top, x + rect.right * scale, y + rect.bottom * scale, outline)
            val labelWidth = labelPaint.measureText(label) + 2 * pad
            val labelHeight = labelPaint.descent() - labelPaint.ascent() + 2 * pad
            val labelX = min(left, image.right - labelWidth).coerceAtLeast(image.left)
            val labelY = (top - labelHeight).coerceAtLeast(image.top)
            canvas.drawRect(labelX, labelY, labelX + labelWidth, labelY + labelHeight, labelBackground)
            canvas.drawText(label, labelX + pad, labelY + pad - labelPaint.ascent(), labelPaint)
        }
    }
}

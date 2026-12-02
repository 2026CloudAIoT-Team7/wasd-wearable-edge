package com.wasd.detection

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import org.json.JSONArray
import kotlin.math.min

internal data class DetectionBox(val rect: RectF, val label: String)

internal fun readDetectionBoxes(
    detections: JSONArray,
    frameWidth: Int,
    frameHeight: Int,
): List<DetectionBox> = buildList {
    for (index in 0 until detections.length()) {
        val detection = detections.optJSONObject(index) ?: continue
        val bounds = detection.optJSONArray("bbox") ?: continue
        val left = bounds.optDouble(0).toFloat()
        val top = bounds.optDouble(1).toFloat()
        val right = bounds.optDouble(2).toFloat()
        val bottom = bounds.optDouble(3).toFloat()
        if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) continue
        val rect = RectF(left, top, right, bottom)
        if (rect.isEmpty || !rect.intersect(0f, 0f, frameWidth.toFloat(), frameHeight.toFloat())) continue
        val name = detection.optString("class_name", "")
        val label = if (detection.isNull("track_id")) name else "$name #${detection.optInt("track_id")}"
        add(DetectionBox(rect, label))
    }
}

internal class DetectionBoxes(context: Context) {
    private val density = context.resources.displayMetrics.density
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

    fun draw(canvas: Canvas, image: RectF, frameWidth: Int, frameHeight: Int, boxes: List<DetectionBox>) {
        if (boxes.isEmpty() || image.isEmpty) return
        val scaleX = image.width() / frameWidth
        val scaleY = image.height() / frameHeight
        val pad = 3 * density
        val labelHeight = labelPaint.descent() - labelPaint.ascent() + 2 * pad
        val saved = canvas.save()
        canvas.clipRect(image)
        for ((rect, label) in boxes) {
            val left = image.left + rect.left * scaleX
            val top = image.top + rect.top * scaleY
            canvas.drawRect(left, top, image.left + rect.right * scaleX,
                image.top + rect.bottom * scaleY, outline)
            if (label.isBlank()) continue
            val labelWidth = labelPaint.measureText(label) + 2 * pad
            val labelX = min(left, image.right - labelWidth).coerceAtLeast(image.left)
            val labelY = (top - labelHeight).coerceAtLeast(image.top)
            canvas.drawRect(labelX, labelY, labelX + labelWidth, labelY + labelHeight, labelBackground)
            canvas.drawText(label, labelX + pad, labelY + pad - labelPaint.ascent(), labelPaint)
        }
        canvas.restoreToCount(saved)
    }
}

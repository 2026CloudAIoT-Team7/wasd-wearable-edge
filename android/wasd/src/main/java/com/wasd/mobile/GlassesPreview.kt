package com.wasd.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.wasd.detection.DetectionBoxes
import com.wasd.detection.R
import kotlin.math.roundToInt

/** Draw only the most recent frame. Frame delivery never invalidates the page's measurements. */
internal class GlassesPreview(context: Context) : View(context) {
    private val character = requireNotNull(context.getDrawable(R.drawable.wasd_character))
    private val artColor = context.getColor(R.color.wasd_art_background)
    private val destination = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val detections = DetectionBoxes(context)
    var frame: WalkingPreviewFrame? = null
        set(value) {
            if (field === value) return
            val availabilityChanged = (field == null) != (value == null)
            field = value
            if (availabilityChanged) {
                contentDescription = if (value == null) null else "안경 카메라 실시간 영상"
                importantForAccessibility = if (value == null) IMPORTANT_FOR_ACCESSIBILITY_NO
                    else IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            invalidate()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val sample = frame
        canvas.drawColor(if (sample == null) artColor else 0xff102443.toInt())
        val imageWidth = sample?.bitmap?.width ?: character.intrinsicWidth
        val imageHeight = sample?.bitmap?.height ?: character.intrinsicHeight
        val scale = minOf(width.toFloat() / imageWidth, height.toFloat() / imageHeight)
        val drawnWidth = imageWidth * scale
        val drawnHeight = imageHeight * scale
        val left = (width - drawnWidth) / 2f
        val top = (height - drawnHeight) / 2f
        destination.set(left, top, left + drawnWidth, top + drawnHeight)
        if (sample != null) {
            canvas.drawBitmap(sample.bitmap, null, destination, paint)
            detections.draw(canvas, destination, imageWidth, imageHeight, sample.boxes)
        } else {
            character.setBounds(left.roundToInt(), top.roundToInt(),
                destination.right.roundToInt(), destination.bottom.roundToInt())
            character.draw(canvas)
        }
    }
}

package com.wasd.detection

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

/** YOLO26 end-to-end detector. Create, use and close it on the analysis worker. */
class YoloDetector(context: Context) : AutoCloseable {
    private val environment = OrtEnvironment.getEnvironment()
    private val session = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        val model = context.assets.open("yolo26n.onnx").use { it.readBytes() }
        environment.createSession(model, options)
    }
    private val inputName = session.inputNames.single()
    private val resized = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(resized)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pixels = IntArray(WIDTH * HEIGHT)
    private val buffer = ByteBuffer.allocateDirect(pixels.size * 3 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val tensor = OnnxTensor.createTensor(environment, buffer, longArrayOf(1, 3, HEIGHT.toLong(), WIDTH.toLong()))

    /** Returns [x1,y1,x2,y2,score,class_id] rows in original image pixels. */
    fun detect(bitmap: Bitmap): Array<FloatArray> {
        val gain = min(WIDTH.toFloat() / bitmap.width, HEIGHT.toFloat() / bitmap.height)
        val scaledWidth = (bitmap.width * gain).roundToInt().coerceIn(1, WIDTH)
        val scaledHeight = (bitmap.height * gain).roundToInt().coerceIn(1, HEIGHT)
        val left = (WIDTH - scaledWidth) / 2
        val top = (HEIGHT - scaledHeight) / 2
        canvas.drawColor(Color.rgb(114, 114, 114))
        canvas.drawBitmap(bitmap, null, Rect(left, top, left + scaledWidth, top + scaledHeight), paint)
        resized.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
        for (i in pixels.indices) {
            val argb = pixels[i]
            buffer.put(i, ((argb ushr 16) and 255) / 255f)
            buffer.put(pixels.size + i, ((argb ushr 8) and 255) / 255f)
            buffer.put(2 * pixels.size + i, (argb and 255) / 255f)
        }

        return session.run(mapOf(inputName to tensor)).use { result ->
            // End-to-end export has already selected the top detections, shape [1, N, 6].
            @Suppress("UNCHECKED_CAST")
            val rows = (result[0].value as Array<Array<FloatArray>>).single()
            val detections = ArrayList<FloatArray>()
            for (row in rows) {
                if (row[4] < 0.1f || row.any { !it.isFinite() }) continue
                val x1 = ((row[0] - left) / gain).coerceIn(0f, bitmap.width.toFloat())
                val y1 = ((row[1] - top) / gain).coerceIn(0f, bitmap.height.toFloat())
                val x2 = ((row[2] - left) / gain).coerceIn(0f, bitmap.width.toFloat())
                val y2 = ((row[3] - top) / gain).coerceIn(0f, bitmap.height.toFloat())
                if (x2 > x1 && y2 > y1) detections.add(floatArrayOf(x1, y1, x2, y2, row[4], row[5]))
            }
            detections.toTypedArray()
        }
    }

    override fun close() {
        tensor.close()
        session.close()
        resized.recycle()
    }

    private companion object {
        const val WIDTH = 320
        const val HEIGHT = 256
    }
}

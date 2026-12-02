package com.wasd.detection

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import kotlin.math.roundToInt

/** Decode in presentation order so WASD Record's variable frame intervals reach the tracker. */
internal fun readRecordedVideo(
    context: Context,
    uri: Uri,
    active: () -> Boolean,
    onFrame: (Bitmap, Long, Long) -> Unit,
) {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(context, uri, null)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: error("파일에 영상 트랙이 없습니다.")
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val rotation = format.getInteger(MediaFormat.KEY_ROTATION, 0)
        val durationUs = format.getLong(MediaFormat.KEY_DURATION, 0)
        format.setInteger(MediaFormat.KEY_ROTATION, 0)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        val decoder = createFrameDecoder(format)
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var outputFormat = format
            var inputEnded = false
            var firstPtsUs: Long? = null
            var startedAt = 0L
            var lastPositionUs = -1L
            var lastProgressAt = SystemClock.elapsedRealtime()
            var frameId = 0L
            while (active()) {
                if (!inputEnded) {
                    val input = decoder.dequeueInputBuffer(0)
                    if (input >= 0) {
                        val data = checkNotNull(decoder.getInputBuffer(input))
                        val size = extractor.readSampleData(data, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            decoder.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        lastProgressAt = SystemClock.elapsedRealtime()
                    }
                }

                val output = decoder.dequeueOutputBuffer(info, 10_000)
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) outputFormat = decoder.outputFormat
                if (output < 0) {
                    check(SystemClock.elapsedRealtime() - lastProgressAt < 5_000) { "영상 디코딩 응답이 없습니다." }
                    continue
                }

                val bitmap = try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        checkNotNull(decoder.getOutputImage(output)) { "영상 프레임을 읽을 수 없습니다." }
                            .use { it.toBitmap(outputFormat, rotation) }
                    } else null
                } finally {
                    decoder.releaseOutputBuffer(output, false)
                }
                if (bitmap != null) {
                    if (firstPtsUs == null) {
                        firstPtsUs = info.presentationTimeUs
                        startedAt = SystemClock.elapsedRealtime()
                    }
                    val positionUs = info.presentationTimeUs - firstPtsUs
                    if (positionUs > lastPositionUs && waitForVideoTime(startedAt, positionUs, active)) {
                        onFrame(bitmap, positionUs, frameId++)
                        lastPositionUs = positionUs
                    } else {
                        bitmap.recycle()
                    }
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    check(frameId > 0 || !active()) { "분석할 영상 프레임이 없습니다." }
                    // Some containers report a total duration after the last frame's timestamp.
                    if (durationUs > lastPositionUs && lastPositionUs >= 0) {
                        waitForVideoTime(startedAt, durationUs, active)
                    }
                    return
                }
                lastProgressAt = SystemClock.elapsedRealtime()
            }
        } finally {
            decoder.release()
        }
    } finally {
        extractor.release()
    }
}

private fun createFrameDecoder(format: MediaFormat): MediaCodec {
    val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
    // Prefer software decoding for CPU-readable frames. Some device decoders depend on a display Surface.
    val softwareDecoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { codec ->
        !codec.isEncoder && codec.isSoftwareOnly && mime in codec.supportedTypes &&
            codec.getCapabilitiesForType(mime).isFormatSupported(format)
    }
    return if (softwareDecoder == null) MediaCodec.createDecoderByType(mime)
        else MediaCodec.createByCodecName(softwareDecoder.name)
}

private fun waitForVideoTime(startedAt: Long, positionUs: Long, active: () -> Boolean): Boolean {
    while (active()) {
        val remainingMs = positionUs / 1000 - (SystemClock.elapsedRealtime() - startedAt)
        if (remainingMs <= 0) return true
        SystemClock.sleep(minOf(remainingMs, 50))
    }
    return false
}

private fun Image.toBitmap(format: MediaFormat, rotation: Int): Bitmap {
    val crop = cropRect
    val sourceWidth = crop.width()
    val sourceHeight = crop.height()
    val scale = minOf(1.0, 640.0 / maxOf(sourceWidth, sourceHeight))
    val width = (sourceWidth * scale).roundToInt().coerceAtLeast(1)
    val height = (sourceHeight * scale).roundToInt().coerceAtLeast(1)
    val pixels = IntArray(width * height)
    val (yPlane, uPlane, vPlane) = planes
    val yBuffer = yPlane.buffer
    val uBuffer = uPlane.buffer
    val vBuffer = vPlane.buffer
    val fullRange = format.getInteger(MediaFormat.KEY_COLOR_RANGE, 0) == MediaFormat.COLOR_RANGE_FULL
    val bt709 = format.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0) == MediaFormat.COLOR_STANDARD_BT709
    val (redV, greenU, greenV, blueU) = when {
        fullRange && bt709 -> ColorCoefficients(403, 48, 120, 475)
        fullRange -> ColorCoefficients(359, 88, 183, 454)
        bt709 -> ColorCoefficients(459, 55, 136, 541)
        else -> ColorCoefficients(409, 100, 208, 516)
    }
    val yOffset = if (fullRange) 0 else 16
    val yScale = if (fullRange) 256 else 298
    for (row in 0 until height) {
        val sourceY = crop.top + row * sourceHeight / height
        val lumaRow = yBuffer.position() + sourceY * yPlane.rowStride
        val uRow = uBuffer.position() + sourceY / 2 * uPlane.rowStride
        val vRow = vBuffer.position() + sourceY / 2 * vPlane.rowStride
        for (column in 0 until width) {
            val sourceX = crop.left + column * sourceWidth / width
            val luma = yBuffer.get(lumaRow + sourceX * yPlane.pixelStride).toInt() and 255
            val u = (uBuffer.get(uRow + sourceX / 2 * uPlane.pixelStride).toInt() and 255) - 128
            val v = (vBuffer.get(vRow + sourceX / 2 * vPlane.pixelStride).toInt() and 255) - 128
            val y = (luma - yOffset) * yScale
            val red = ((y + redV * v + 128) shr 8).coerceIn(0, 255)
            val green = ((y - greenU * u - greenV * v + 128) shr 8).coerceIn(0, 255)
            val blue = ((y + blueU * u + 128) shr 8).coerceIn(0, 255)
            pixels[row * width + column] = 0xFF000000.toInt() or (red shl 16) or (green shl 8) or blue
        }
    }
    val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    if (rotation % 360 == 0) return bitmap
    return Bitmap.createBitmap(bitmap, 0, 0, width, height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
        .also { if (it !== bitmap) bitmap.recycle() }
}

// Y'CbCr-to-RGB chroma coefficients in units of 1/256.
private data class ColorCoefficients(val redV: Int, val greenU: Int, val greenV: Int, val blueU: Int)

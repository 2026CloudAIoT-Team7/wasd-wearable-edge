package com.wasd.viewer

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Call every public method on the same dedicated recorder worker, never the UI thread. */
class VideoRecorder(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private var session: Session? = null
    val isRecording: Boolean get() = session != null

    private class Session(val width: Int, val height: Int) {
        var uri: Uri? = null
        var descriptor: ParcelFileDescriptor? = null
        var codec: MediaCodec? = null
        var codecStarted = false
        var inputSurface: Surface? = null
        var egl: EncoderEgl? = null
        var muxer: MediaMuxer? = null
        var thread: Thread? = null
        val failure = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)
        val slots = Semaphore(4)
        @Volatile var cancel = false
        @Volatile var sawEos = false
        // Read after the drain thread finishes.
        var muxerStarted = false
        var writtenFrames = 0L
        var firstCaptureUs: Long? = null
        var lastPtsUs = -1L
        var submittedFrames = 0L
    }

    fun start(width: Int, height: Int) {
        check(session == null) { "Recording is already active" }
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0)
        val s = Session(width, height)
        session = s
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "Wasd_${System.currentTimeMillis()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/WasdViewer")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            s.uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IOException("Cannot create video in MediaStore")
            s.descriptor = resolver.openFileDescriptor(checkNotNull(s.uri), "rw")
                ?: throw IOException("Cannot open video file")
            s.muxer = MediaMuxer(checkNotNull(s.descriptor).fileDescriptor,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 2_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            s.codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val codec = checkNotNull(s.codec)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            s.inputSurface = codec.createInputSurface()
            s.egl = EncoderEgl(checkNotNull(s.inputSurface), width, height)
            codec.start()
            s.codecStarted = true
            s.thread = Thread({ drain(s) }, "wasd-mp4-drain").apply { start() }
        } catch (failure: Throwable) {
            s.failure.compareAndSet(null, failure)
            runCatching { stop() }
            throw failure
        }
    }

    fun writeFrame(bitmap: Bitmap, captureUs: Long) {
        val s = checkNotNull(session) { "Recording is not active" }
        try {
            require(!bitmap.isRecycled && bitmap.width == s.width && bitmap.height == s.height) {
                "Recording frame size changed"
            }
            require(captureUs >= 0) { "Invalid capture timestamp" }
            s.failure.get()?.let { throw IOException("Video encoder failed", it) }
            val first = s.firstCaptureUs ?: captureUs
            val ptsUs = Math.subtractExact(captureUs, first)
            require(ptsUs >= 0 && ptsUs > s.lastPtsUs) { "Capture timestamp did not advance" }
            // Bound codec input pressure while a separate thread drains the output.
            check(s.slots.tryAcquire(2, TimeUnit.SECONDS)) { "Video encoder input timed out" }
            s.failure.get()?.let { throw IOException("Video encoder failed", it) }
            checkNotNull(s.egl).draw(bitmap, ptsUs)
            s.firstCaptureUs = first
            s.lastPtsUs = ptsUs
            s.submittedFrames++
        } catch (failure: Throwable) {
            s.failure.compareAndSet(null, failure)
            runCatching { stop() }
            throw failure
        }
    }

    /** Returns null for an empty recording/already stopped; failures throw after cleanup. */
    fun stop(): Uri? {
        val s = session ?: return null
        session = null
        try {
            if (s.codecStarted && s.submittedFrames > 0 && s.failure.get() == null) {
                checkNotNull(s.codec).signalEndOfInputStream()
                if (!s.done.await(3, TimeUnit.SECONDS)) {
                    throw IOException("Video encoder EOS timed out")
                }
                check(s.sawEos) { "Video encoder ended without EOS" }
            } else {
                s.cancel = true
            }
        } catch (failure: Throwable) {
            s.failure.compareAndSet(null, failure)
        } finally {
            s.cancel = true
            // dequeueOutputBuffer uses a short timeout, so cancellation can finish promptly.
            try {
                s.thread?.join(500)
                check(s.thread?.isAlive != true) { "Video output thread did not stop" }
            } catch (failure: Throwable) {
                s.failure.compareAndSet(null, failure)
            }
            cleanup(s)
        }

        if (s.submittedFrames > 0 && s.writtenFrames == 0L) {
            s.failure.compareAndSet(null, IOException("Video encoder produced no frames"))
        }
        val uri = s.uri
        if (s.failure.get() == null && s.writtenFrames > 0 && s.sawEos) {
            try {
                val updated = resolver.update(checkNotNull(uri), ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }, null, null)
                check(updated == 1) { "Cannot publish recorded video" }
                return uri
            } catch (failure: Throwable) {
                s.failure.compareAndSet(null, failure)
            }
        }
        if (uri != null) {
            try {
                resolver.delete(uri, null, null)
            } catch (failure: Throwable) {
                s.failure.compareAndSet(null, failure)
                Log.e(TAG, "Cannot delete unfinished video: $uri", failure)
            }
        }
        s.failure.get()?.let { throw IOException("Recording could not be saved: ${it.message}", it) }
        return null
    }

    private fun drain(s: Session) {
        val codec = checkNotNull(s.codec)
        val muxer = checkNotNull(s.muxer)
        val info = MediaCodec.BufferInfo()
        var track = -1
        var lastOutputUs = -1L
        try {
            while (!s.cancel) {
                when (val index = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(!s.muxerStarted) { "Encoder format changed twice" }
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        s.muxerStarted = true
                    }
                    else -> if (index >= 0) {
                        try {
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                            if (info.size > 0) {
                                check(s.muxerStarted && track >= 0) { "Missing encoder output format" }
                                check(info.presentationTimeUs > lastOutputUs) { "Encoder timestamp went backwards" }
                                val data = checkNotNull(codec.getOutputBuffer(index))
                                data.position(info.offset)
                                data.limit(info.offset + info.size)
                                muxer.writeSampleData(track, data, info)
                                lastOutputUs = info.presentationTimeUs
                                s.writtenFrames++
                                s.slots.release()
                            }
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                s.sawEos = true
                                return
                            }
                        } finally {
                            codec.releaseOutputBuffer(index, false)
                        }
                    }
                }
            }
        } catch (failure: Throwable) {
            s.failure.compareAndSet(null, failure)
        } finally {
            // The drain thread alone owns muxer writes/finalization. This also avoids a
            // release/write race if an unresponsive platform codec outlives the join timeout.
            finishFile(s)
            finishCodec(s)
            s.done.countDown()
        }
    }

    private fun finishFile(s: Session) {
        fun release(action: () -> Unit) {
            try {
                action()
            } catch (failure: Throwable) {
                s.failure.compareAndSet(null, failure)
            }
        }
        // Empty muxers have no samples to finalize; some encoders announce their
        // format before the first frame and MediaMuxer.stop() then fails normally.
        if (s.muxerStarted && s.writtenFrames > 0) release { s.muxer?.stop() }
        release { s.muxer?.release() }
        s.muxer = null
        release { s.descriptor?.close() }
        s.descriptor = null
    }

    private fun cleanup(s: Session) {
        fun release(action: () -> Unit) {
            try {
                action()
            } catch (failure: Throwable) {
                s.failure.compareAndSet(null, failure)
            }
        }
        release { s.egl?.release() }
        s.egl = null
        release { s.inputSurface?.release() }
        s.inputSurface = null
        // start() can fail before the drain thread exists.
        // Otherwise the drain thread owns codec release too, even after a join timeout.
        // The worker must never release a codec while dequeue/get/releaseOutputBuffer is active.
        if (s.thread == null) {
            finishFile(s)
            finishCodec(s)
        }
    }

    private fun finishCodec(s: Session) {
        if (s.codecStarted) {
            try {
                s.codec?.stop()
            } catch (failure: Throwable) {
                s.failure.compareAndSet(null, failure)
            }
        }
        try {
            s.codec?.release()
        } catch (failure: Throwable) {
            s.failure.compareAndSet(null, failure)
        }
        s.codec = null
    }

    private companion object {
        const val TAG = "VideoRecorder"
    }
}

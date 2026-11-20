package com.wasd.viewer

import android.content.ContentUris
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Requires a device/emulator with an AVC surface encoder; no ESP32 is needed. */
@RunWith(AndroidJUnit4::class)
class VideoRecorderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver get() = context.contentResolver

    @Test
    fun recordsVgaPreservesCaptureGapsAndImageOrientation() {
        val before = ownedVideoRows()
        val timestamps = longArrayOf(1_000_000L, 1_033_333L, 1_200_000L,
            1_700_000L, 1_733_333L, 2_000_000L)
        try {
            val uri = onWorker {
                val recorder = VideoRecorder(context)
                val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
                try {
                    recorder.start(640, 480)
                    assertTrue(recorder.isRecording)
                    timestamps.forEachIndexed { index, captureUs ->
                        val canvas = Canvas(bitmap)
                        canvas.drawColor(Color.BLUE)
                        canvas.drawRect(0f, 0f, 640f, 240f, Paint().apply { color = Color.RED })
                        // A changing corner makes the test frames distinct while retaining
                        // broad red-top / blue-bottom regions for the orientation assertion.
                        canvas.drawRect(0f, 0f, (index + 1) * 8f, 16f,
                            Paint().apply { color = Color.GREEN })
                        recorder.writeFrame(bitmap, captureUs)
                    }
                    val saved = recorder.stop()
                    assertFalse(recorder.isRecording)
                    assertNull(recorder.stop())
                    assertNotNull(saved)
                    checkNotNull(saved)
                } finally {
                    runCatching { recorder.stop() }
                    bitmap.recycle()
                }
            }

            resolver.query(uri, arrayOf(MediaStore.Video.Media.IS_PENDING), null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }

            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                assertEquals(1, extractor.trackCount)
                val format = extractor.getTrackFormat(0)
                assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, format.getString(MediaFormat.KEY_MIME))
                assertEquals(640, format.getInteger(MediaFormat.KEY_WIDTH))
                assertEquals(480, format.getInteger(MediaFormat.KEY_HEIGHT))
                extractor.selectTrack(0)
                val actualPts = mutableListOf<Long>()
                while (extractor.sampleTime >= 0) {
                    actualPts.add(extractor.sampleTime)
                    if (!extractor.advance()) break
                }
                assertEquals(timestamps.size, actualPts.size)
                timestamps.indices.forEach { index ->
                    val expectedUs = timestamps[index] - timestamps[0]
                    val actualUs = actualPts[index] - actualPts[0]
                    assertTrue("PTS[$index]: expected $expectedUs, actual $actualUs",
                        abs(expectedUs - actualUs) <= 2_000)
                }
            } finally {
                extractor.release()
            }

            val metadata = MediaMetadataRetriever()
            try {
                metadata.setDataSource(context, uri)
                assertEquals("640", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
                assertEquals("480", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
                val durationMs = checkNotNull(metadata.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
                assertTrue("Duration $durationMs ms lost the capture gaps", durationMs in 950L..1_600L)
                val decoded = checkNotNull(metadata.getFrameAtTime(100_000,
                    MediaMetadataRetriever.OPTION_CLOSEST))
                try {
                    val top = decoded.getPixel(decoded.width / 2, decoded.height / 8)
                    val bottom = decoded.getPixel(decoded.width / 2, decoded.height * 7 / 8)
                    assertTrue("Encoded image is vertically flipped", Color.red(top) > Color.blue(top) + 80)
                    assertTrue("Encoded image is vertically flipped", Color.blue(bottom) > Color.red(bottom) + 80)
                } finally {
                    decoded.recycle()
                }
            } finally {
                metadata.release()
            }
        } finally {
            deleteNewRows(before)
        }
    }

    @Test
    fun emptyRecordingDeletesPendingRowAndStopIsIdempotent() {
        val before = ownedVideoRows()
        try {
            onWorker {
                val recorder = VideoRecorder(context)
                try {
                    recorder.start(640, 480)
                    assertTrue(recorder.isRecording)
                    val newRows = ownedVideoRows() - before
                    assertEquals(1, newRows.size)
                    resolver.query(newRows.single(), arrayOf(MediaStore.Video.Media.IS_PENDING),
                        null, null, null)!!.use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertEquals(1, cursor.getInt(0))
                    }
                    assertNull(recorder.stop())
                    assertFalse(recorder.isRecording)
                    assertNull(recorder.stop())
                } finally {
                    runCatching { recorder.stop() }
                }
            }
            assertEquals(before, ownedVideoRows())
        } finally {
            deleteNewRows(before)
        }
    }

    @Test
    fun backwardsTimestampThrowsAndDeletesFailedRecording() {
        val before = ownedVideoRows()
        try {
            onWorker {
                val recorder = VideoRecorder(context)
                val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.RED)
                try {
                    recorder.start(640, 480)
                    recorder.writeFrame(bitmap, 1_000_000)
                    val failure = runCatching { recorder.writeFrame(bitmap, 999_999) }.exceptionOrNull()
                    assertTrue(failure is IllegalArgumentException)
                    assertFalse(recorder.isRecording)
                    assertNull(recorder.stop())
                } finally {
                    runCatching { recorder.stop() }
                    bitmap.recycle()
                }
            }
            assertEquals(before, ownedVideoRows())
        } finally {
            deleteNewRows(before)
        }
    }

    private fun ownedVideoRows(): Set<Uri> {
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val result = mutableSetOf<Uri>()
        val projection = arrayOf(MediaStore.Video.Media._ID)
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?"
        val selectionArgs = arrayOf("Movies/WasdViewer/", context.packageName)
        val rows = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            resolver.query(collection, projection, Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }, null)
        } else {
            @Suppress("DEPRECATION")
            val includingPending = MediaStore.setIncludePending(collection)
            resolver.query(includingPending, projection, selection, selectionArgs, null)
        }
        checkNotNull(rows).use { cursor ->
            while (cursor.moveToNext()) result.add(ContentUris.withAppendedId(collection, cursor.getLong(0)))
        }
        return result
    }

    private fun deleteNewRows(before: Set<Uri>) {
        (ownedVideoRows() - before).forEach { resolver.delete(it, null, null) }
    }

    private fun <T> onWorker(action: () -> T): T {
        val worker = Executors.newSingleThreadExecutor()
        return try {
            worker.submit(Callable { action() }).get(30, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
            worker.awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}

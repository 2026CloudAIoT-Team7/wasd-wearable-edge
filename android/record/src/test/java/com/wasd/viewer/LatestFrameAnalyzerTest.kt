package com.wasd.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LatestFrameAnalyzerTest {
    private fun frame(id: Long) = ReceivedFrame(id, id * 1_000, 1, byteArrayOf(1))

    @Test fun slowAnalysisKeepsOnlyNewestWaitingFrame() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(2)
        val ids = Collections.synchronizedList(mutableListOf<Long>())
        val worker = LatestFrameAnalyzer { frame ->
            ids.add(frame.id)
            if (frame.id == 1L) {
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
            finished.countDown()
        }
        try {
            worker.offer(frame(1))
            assertTrue(started.await(2, TimeUnit.SECONDS))
            worker.offer(frame(2))
            worker.offer(frame(3))
            release.countDown()
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(1L, 3L), ids.toList())
        } finally {
            release.countDown()
            worker.close()
        }
    }

    @Test fun closeDropsWaitingFrameAndRejectsNewWork() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val ids = Collections.synchronizedList(mutableListOf<Long>())
        val worker = LatestFrameAnalyzer { frame ->
            ids.add(frame.id)
            started.countDown()
            release.await(2, TimeUnit.SECONDS)
            returned.countDown()
        }
        try {
            worker.offer(frame(1))
            assertTrue(started.await(2, TimeUnit.SECONDS))
            worker.offer(frame(2))
            worker.close()
            worker.offer(frame(3))
            release.countDown()
            assertTrue(returned.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(1L), ids.toList())
        } finally {
            release.countDown()
            worker.close()
        }
    }
}

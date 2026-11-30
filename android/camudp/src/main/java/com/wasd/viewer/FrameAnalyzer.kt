package com.wasd.viewer

import android.util.Log

/** Future Python/Chaquopy or on-device model entry point. Treat jpeg bytes as read-only. */
fun interface FrameAnalyzer {
    fun analyze(frame: ReceivedFrame)
}

/** A slow analyzer replaces its waiting frame instead of growing a queue. */
internal class LatestFrameAnalyzer(private val analyzer: FrameAnalyzer) : AutoCloseable {
    private val lock = Object()
    private var pending: ReceivedFrame? = null
    private var closed = false
    init {
        Thread({
            while (true) {
                val frame = synchronized(lock) {
                    while (!closed && pending == null) lock.wait()
                    if (closed) return@Thread
                    pending.also { pending = null }!!
                }
                try { analyzer.analyze(frame) }
                catch (e: Exception) { Log.e("FrameAnalyzer", "Analysis failed", e) }
            }
        }, "frame-analysis").start()
    }
    fun offer(frame: ReceivedFrame) = synchronized(lock) {
        if (!closed) { pending = frame; lock.notifyAll() }
    }
    override fun close() = synchronized(lock) {
        closed = true
        pending = null
        lock.notifyAll()
    }
}

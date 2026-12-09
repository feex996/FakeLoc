package android.os

import java.util.concurrent.atomic.AtomicLong

object SystemClock {
    private val now = AtomicLong(100_000L)
    @JvmStatic fun elapsedRealtime(): Long = now.get()
    @JvmStatic fun uptimeMillis(): Long = now.get()
    fun set(value: Long) { now.set(value) }
    fun advance(delta: Long): Long = now.addAndGet(delta)
}

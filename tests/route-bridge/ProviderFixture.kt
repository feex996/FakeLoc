package io.github.cobylinweiqi.fakeloc.xposed

import android.app.ActivityThread
import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

internal fun requireTest(value: Boolean, message: String) {
    if (!value) throw AssertionError(message)
}

internal fun eventually(message: String, timeoutMs: Long = 2000, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (System.nanoTime() < deadline) {
        if (predicate()) return
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
    }
    throw AssertionError("timeout: $message; logs=${HookKit.entries}")
}

internal fun row(
    updated: Long = SystemClock.elapsedRealtime(),
    run: Long = 71L,
    latitude: Any? = 31.2304,
    longitude: Any? = 121.4737,
    running: Long = 1L,
): Map<String, Any?> = linkedMapOf(
    "protocol" to "route-lab-1", "running" to running,
    "updated_elapsed_millis" to updated, "latitude" to latitude,
    "longitude" to longitude, "speed_mps" to 3.25,
    "bearing_deg" to 123.5, "run_id" to run,
)

internal class RowCursor(private val row: Map<String, Any?>, private val closed: () -> Unit) : Cursor {
    private val columns = row.keys.toList()
    private var isClosed = false
    override fun moveToFirst() = true
    override fun getColumnIndexOrThrow(column: String): Int = columns.indexOf(column).also {
        if (it < 0) throw IllegalArgumentException("missing column $column")
    }
    private fun value(index: Int): Any? = row[columns[index]]
    override fun isNull(index: Int) = value(index) == null
    override fun getLong(index: Int): Long = (value(index) as? Number)?.toLong()
        ?: value(index).toString().toLong()
    override fun getDouble(index: Int): Double = (value(index) as? Number)?.toDouble()
        ?: value(index).toString().toDouble()
    override fun getString(index: Int): String? = value(index)?.toString()
    override fun close() { if (!isClosed) { isClosed = true; closed() } }
}

internal class Provider : ContentResolver() {
    data class Query(val threadId: Long, val name: String, val daemon: Boolean, val uri: String)
    val queries = CopyOnWriteArrayList<Query>()
    val closed = AtomicInteger()
    val active = AtomicInteger()
    val maxActive = AtomicInteger()
    @Volatile var response: Map<String, Any?>? = row()
    @Volatile var error: Throwable? = null
    @Volatile var gate: CountDownLatch? = null
    val entered = CountDownLatch(1)
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val thread = Thread.currentThread()
        queries += Query(thread.id, thread.name, thread.isDaemon, uri.toString())
        val count = active.incrementAndGet()
        maxActive.updateAndGet { maxOf(it, count) }
        val selected = response
        val failure = error
        val waitFor = gate
        entered.countDown()
        try {
            if (waitFor != null && !waitFor.await(3, TimeUnit.SECONDS)) {
                throw IllegalStateException("test provider gate timed out")
            }
            failure?.let { throw it }
            return selected?.let { RowCursor(it) { closed.incrementAndGet() } }
        } finally { active.decrementAndGet() }
    }
    fun install() {
        ActivityThread.application = Context(this)
        HookState.testPackageName = "example.target"
    }
    fun awaitQuery() { requireTest(entered.await(2, TimeUnit.SECONDS), "provider never queried (first-fetch/overflow regression)") }
    fun awaitFix(run: Long = 71): RouteBridge.Fix {
        var result: RouteBridge.Fix? = null
        eventually("expected fix run=$run") {
            result = RouteBridge.current()
            result?.runId == run
        }
        return result!!
    }
}

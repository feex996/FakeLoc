package io.github.cobylinweiqi.fakeloc.xposed

import android.app.ActivityThread
import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.system.exitProcess

private fun shortSettle() {
    // Scheduler hand-off only; all protocol/cache delays use the fake clock.
    val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(30)
    while (System.nanoTime() < end) LockSupport.parkNanos(500_000)
}

private fun firstFetch() {
    val p = Provider().apply { install() }
    requireTest(RouteBridge.current() == null, "cold current must return cache-only null")
    p.awaitQuery()
    val fix = p.awaitFix()
    requireTest(abs(fix.latitude - 31.2304) < 1e-9 && abs(fix.longitude - 121.4737) < 1e-9, "coordinates changed: $fix")
    requireTest(fix.speedMps == 3.25f && fix.bearingDeg == 123.5f && fix.runId == 71L, "kinematics/runId not propagated: $fix")
    requireTest(p.closed.get() == 1, "provider cursor must be closed")
    eventually("acquisition HookKit log recorded") { HookKit.entries.isNotEmpty() }
}

private fun cacheThrottle() {
    val p = Provider().apply { install() }
    RouteBridge.current(); p.awaitFix()
    repeat(1000) { requireTest(RouteBridge.current()?.runId == 71L, "cache disappeared") }
    SystemClock.advance(399)
    repeat(100) { RouteBridge.current() }
    requireTest(p.queries.size == 1, "valid cache must throttle to >=400ms, queries=${p.queries.size}")
    p.response = row(run = 72)
    SystemClock.advance(1)
    p.awaitFix(72)
    requireTest(p.queries.size == 2, "refresh at 400ms must issue one query")
}

private fun asyncSingleFlight() {
    val release = CountDownLatch(1)
    val p = Provider().apply { gate = release; install() }
    val caller = Thread.currentThread().id
    val start = System.nanoTime()
    try {
        requireTest(RouteBridge.current() == null, "cold current read non-cache data")
        requireTest(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(100), "current blocked on provider")
        p.awaitQuery()
        val ready = CountDownLatch(32); val go = CountDownLatch(1); val done = CountDownLatch(32)
        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        repeat(32) {
            Thread({
                ready.countDown(); go.await()
                try { repeat(100) { requireTest(RouteBridge.current() == null, "inflight cache must be null") } }
                catch (e: Throwable) { errors += e } finally { done.countDown() }
            }, "getter-$it").apply { isDaemon = true; start() }
        }
        requireTest(ready.await(1, TimeUnit.SECONDS), "callers did not start")
        go.countDown()
        requireTest(done.await(1, TimeUnit.SECONDS), "getter callers blocked on IO")
        requireTest(errors.isEmpty(), "concurrent getter failures: $errors")
        requireTest(p.queries.size == 1 && p.maxActive.get() == 1, "duplicate inflight fetch: ${p.queries.size}")
        requireTest(p.queries.single().threadId != caller && p.queries.single().daemon, "IO must use daemon worker: ${p.queries}")
        requireTest(NetworkProbe.connects.none { it.threadId == caller }, "caller attempted socket IO")
        requireTest(NetworkProbe.connects.all { it.daemon }, "socket IO used non-daemon thread")
        requireTest(p.queries.single().uri == "content://dev.dsh.routelab.route/position", "provider URI changed")
    } finally { release.countDown() }
    p.awaitFix()
}

private fun missingBackoff() {
    val p = Provider().apply { response = null; install() }
    RouteBridge.current(); p.awaitQuery()
    eventually("missing fetch completed before advancing fake clock") { HookKit.entries.isNotEmpty() }
    SystemClock.advance(999)
    repeat(1000) { requireTest(RouteBridge.current() == null, "missing provider yielded fix") }
    shortSettle()
    requireTest(p.queries.size == 1, "failed fetch must back off for 1000ms")
    SystemClock.advance(1)
    p.response = row(run = 72)
    p.awaitFix(72)
    requireTest(p.queries.size == 2, "retry at 1000ms missing or duplicate, count=${p.queries.size}")
}

private fun expiredNeverLeaks() {
    val p = Provider().apply { install() }
    RouteBridge.current(); p.awaitFix()
    val release = CountDownLatch(1)
    p.gate = release
    p.response = row(run = 72)
    SystemClock.advance(3001)
    try {
        repeat(1000) { requireTest(RouteBridge.current() == null, "expired cache returned during slow refresh") }
        requireTest(p.queries.size <= 2, "expired getter queued duplicate workers")
    } finally { release.countDown() }
}

private fun sourceAgeNotFetchAge() {
    val p = Provider().apply { response = row(updated = 97_001); install() }
    RouteBridge.current(); p.awaitFix()
    SystemClock.advance(1)
    requireTest(RouteBridge.current()?.runId == 71L, "source row aged exactly 3000ms must still be valid")
    SystemClock.advance(1)
    requireTest(RouteBridge.current() == null, "fetch must not renew a source row aged 3001ms")
}

private fun stopsOrFails(error: Boolean) {
    val p = Provider().apply { install() }
    RouteBridge.current(); p.awaitFix()
    SystemClock.advance(400)
    if (error) p.error = IllegalStateException("controlled provider error") else p.response = row(running = 0)
    eventually("second provider fetch") {
        RouteBridge.current() // refresh may still be retiring just after cache publication
        p.queries.size == 2 && p.active.get() == 0
    }
    eventually("unavailable fetch clears old cache") { RouteBridge.current() == null }
    SystemClock.advance(10_000)
    repeat(20) { requireTest(RouteBridge.current() == null, "stop/error retained old track indefinitely") }
}

private fun invalidRow(kind: String) {
    val invalid = when (kind) {
        "future" -> row(updated = 100_001)
        "stale" -> row(updated = 96_999)
        "zero-time" -> row(updated = 0)
        "protocol" -> row() + ("protocol" to "foreign-2")
        "stopped" -> row(running = 0)
        "nan-lat" -> row(latitude = Double.NaN)
        "infinite-lon" -> row(longitude = Double.POSITIVE_INFINITY)
        "nonnumeric-lat" -> row(latitude = "not-a-number")
        "null-lat" -> row(latitude = null)
        "missing-lon" -> row() - "longitude"
        else -> throw IllegalArgumentException(kind)
    }
    val p = Provider().apply { response = invalid; install() }
    requireTest(RouteBridge.current() == null, "invalid cold read returned a fix")
    p.awaitQuery()
    eventually("invalid row cursor closed for $kind") { p.closed.get() == 1 }
    eventually("invalid fetch finished for $kind") { HookKit.entries.isNotEmpty() }
    repeat(200) { requireTest(RouteBridge.current() == null, "accepted invalid row $kind") }
    requireTest(p.closed.get() == 1, "invalid row cursor leaked for $kind")
}

private fun invalidateInflight() {
    val release = CountDownLatch(1)
    val p = Provider().apply { gate = release; install() }
    RouteBridge.current(); p.awaitQuery()
    RouteBridge.invalidate()
    val newRelease = CountDownLatch(1)
    p.response = row(run = 72)
    p.gate = newRelease
    val deadline = System.nanoTime()
    repeat(100) { requireTest(RouteBridge.current() == null, "invalidated inflight cache appeared") }
    requireTest(System.nanoTime() - deadline < TimeUnit.MILLISECONDS.toNanos(100), "invalidate/new reads blocked on worker")
    release.countDown()
    try {
        eventually("old worker retired and new generation started") {
            requireTest(RouteBridge.current() == null, "old-generation worker resurrected invalidated result")
            p.queries.size == 2
        }
        repeat(1000) {
            requireTest(RouteBridge.current() == null, "old result visible while new fetch is blocked")
        }
    } finally { newRelease.countDown() }
    p.awaitFix(72)
    requireTest(p.maxActive.get() == 1, "invalidate created overlapping provider workers")
    requireTest(p.queries.map { it.threadId }.distinct().size == 1, "refreshes must share one worker")
}

private fun selfExemption() {
    val p = Provider().apply { install() }
    HookState.testPackageName = "dev.dsh.routelab"
    repeat(1000) { requireTest(RouteBridge.current() == null, "Route Lab must not consume itself") }
    shortSettle()
    requireTest(p.queries.isEmpty() && NetworkProbe.connects.isEmpty(), "Route Lab queried provider/socket")
}

private fun missingContext() {
    ActivityThread.application = null
    requireTest(RouteBridge.current() == null, "no Application must mean no fix")
    shortSettle()
    val p = Provider().apply { install() }
    RouteBridge.invalidate()
    p.awaitFix()
}

private fun providerPriority() {
    Mirror { JSONObject(row(run = 99)).toString() }.use { mirror ->
        val p = Provider().apply { install() }
        RouteBridge.current()
        val fix = p.awaitFix()
        requireTest(fix.runId == 71L && p.queries.size == 1, "provider did not win over socket")
        requireTest(mirror.accepts.get() == 0 && NetworkProbe.connects.isEmpty(), "TCP attempted despite valid provider")
    }
}

private fun tcpFallback(malformed: Boolean) {
    Mirror { if (malformed) "{not json" else JSONObject(row(run = 99)).toString() }.use { mirror ->
        val p = Provider().apply { response = null; install() }
        requireTest(RouteBridge.current() == null, "cold socket read must stay cache-only")
        if (malformed) {
            p.awaitQuery()
            eventually("TCP fallback was attempted") { mirror.accepts.get() > 0 }
            shortSettle()
            requireTest(RouteBridge.current() == null, "malformed TCP JSON became a fix")
        } else p.awaitFix(99)
        requireTest(p.queries.size == 1 && mirror.accepts.get() == 1, "provider/TCP fallback count incorrect")
        requireTest(NetworkProbe.connects.all { it.daemon }, "TCP fallback not on daemon worker")
    }
}

fun main(args: Array<String>) {
    val name = args.singleOrNull() ?: error("one case name required")
    System.setSecurityManager(NetworkProbe)
    SystemClock.set(100_000)
    try {
        when (name) {
            "first-fetch" -> firstFetch()
            "zero-clock-first-fetch" -> { SystemClock.set(0); Provider().apply { response = null; install() }.also { RouteBridge.current(); it.awaitQuery() } }
            "cache-throttle" -> cacheThrottle()
            "async-single-flight" -> asyncSingleFlight()
            "missing-backoff" -> missingBackoff()
            "expired-cache" -> expiredNeverLeaks()
            "source-age" -> sourceAgeNotFetchAge()
            "stop-clears-cache" -> stopsOrFails(false)
            "error-clears-cache" -> stopsOrFails(true)
            "invalidate-inflight" -> invalidateInflight()
            "self-exemption" -> selfExemption()
            "missing-context" -> missingContext()
            "provider-priority" -> providerPriority()
            "tcp-fallback" -> tcpFallback(false)
            "tcp-malformed" -> tcpFallback(true)
            else -> if (name.startsWith("reject-")) invalidRow(name.removePrefix("reject-")) else error("unknown case $name")
        }
        println("PASS $name logs=${HookKit.entries}")
        exitProcess(0)
    } catch (t: Throwable) {
        System.err.println("FAIL $name: ${t.message}")
        t.printStackTrace()
        System.err.println("LOGS ${HookKit.entries}")
        exitProcess(1)
    }
}

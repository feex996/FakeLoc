package io.github.cobylinweiqi.fakeloc.xposed

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.SystemClock

/**
 * Reads Route Lab's current WGS-84 output. Provider queries are preferred so
 * Route Lab 1.0.8 remains supported; 1.0.9's loopback mirror is a fallback.
 *
 * Location getters are a hot path and may run on an app's main thread. They
 * never perform IPC or network IO: one daemon worker refreshes an immutable,
 * timestamped cache, with at most one fetch in flight per process.
 */
internal object RouteBridge {
    private const val TAG = "RouteBridge"
    private const val AUTHORITY_URI = "content://dev.dsh.routelab.route/position"
    private const val MIRROR_HOST = "127.0.0.1"
    private const val MIRROR_PORT = 21819
    private const val MIRROR_TIMEOUT_MS = 300
    private const val MAX_ROW_CHARS = 4096
    private const val PROTOCOL = "route-lab-1"
    private const val MIN_REFRESH_MS = 400L
    private const val STALE_MS = 3_000L
    private const val MISSING_BACKOFF_MS = 1_000L

    data class Fix(
        val latitude: Double,
        val longitude: Double,
        val speedMps: Float,
        val bearingDeg: Float,
        val runId: Long,
    )

    private data class Sample(val fix: Fix, val updatedAt: Long, val source: String)
    private val lock = Any()
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "FakeLocRouteBridge").apply { isDaemon = true }
    }

    @Volatile private var cached: Sample? = null
    private var nextFetchAt = 0L
    private var inFlight = false
    private var generation = 0L
    private var lastStatus: String? = null

    /** Immediate cache read. Never query a provider or open a socket here. */
    fun current(): Fix? {
        if (HookState.packageName() == "dev.dsh.routelab") return null
        val now = SystemClock.elapsedRealtime()
        var token: Long? = null
        val answer = synchronized(lock) {
            val sample = cached
            val fresh = sample?.takeIf { isFresh(it.updatedAt, now) }?.fix
            if (fresh == null) cached = null
            // Use an absolute deadline, not now - Long.MIN_VALUE: that
            // subtraction overflowed and prevented EVERY first fetch in v1.
            if (!inFlight && now >= nextFetchAt) {
                inFlight = true
                token = generation
            }
            fresh
        }
        token?.let { expected -> worker.execute { refresh(expected) } }
        return answer
    }

    /** Invalidate results, including a refresh that was already in flight. */
    fun invalidate() = synchronized(lock) {
        generation++
        cached = null
        nextFetchAt = 0L
        lastStatus = null
        // The old worker retains inFlight until it exits, so no second worker
        // can queue behind a stuck provider query.
    }

    private fun refresh(expected: Long) {
        try {
            val fetched = fetch()
            val now = SystemClock.elapsedRealtime()
            var status: String? = null
            synchronized(lock) {
                if (generation == expected) {
                    val sample = fetched?.takeIf { isFresh(it.updatedAt, now) }
                    cached = sample // Failure clears the old point; no indefinite freeze.
                    nextFetchAt = now + if (sample != null) MIN_REFRESH_MS else MISSING_BACKOFF_MS
                    val nextStatus = if (sample != null) "run:${sample.fix.runId}:${sample.source}" else "unavailable"
                    if (nextStatus != lastStatus) {
                        lastStatus = nextStatus
                        status = if (sample != null) {
                            "Route Lab track acquired via ${sample.source} (run ${sample.fix.runId})"
                        } else {
                            "Route Lab track unavailable; anchor fallback active"
                        }
                    }
                }
            }
            status?.let { HookKit.info(TAG, it) }
        } finally {
            synchronized(lock) { inFlight = false }
        }
    }

    private fun isFresh(updated: Long, now: Long): Boolean =
        updated > 0L && updated <= now && now - updated <= STALE_MS

    private fun fetch(): Sample? = fetchProvider() ?: fetchSocket()

    /** Loopback is optional; network IO runs only on our worker thread. */
    private fun fetchSocket(): Sample? = runCatching {
        java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(MIRROR_HOST, MIRROR_PORT), MIRROR_TIMEOUT_MS)
            socket.soTimeout = MIRROR_TIMEOUT_MS
            val reader = java.io.InputStreamReader(socket.getInputStream(), Charsets.UTF_8)
            val line = StringBuilder()
            while (true) {
                val ch = reader.read()
                if (ch == -1 || ch == '\n'.code) break
                if (line.length >= MAX_ROW_CHARS) return null
                line.append(ch.toChar())
            }
            parseRowJson(line.toString())
        }
    }.getOrNull()

    private fun parseRowJson(line: String): Sample? = runCatching {
        val json = org.json.JSONObject(line)
        parseRow(
            protocol = json.optString("protocol"),
            running = json.optLong("running", 0L),
            updated = json.optLong("updated_elapsed_millis", 0L),
            latitude = json.optDouble("latitude", Double.NaN),
            longitude = json.optDouble("longitude", Double.NaN),
            speed = json.optDouble("speed_mps", Double.NaN),
            bearing = json.optDouble("bearing_deg", Double.NaN),
            runId = json.optLong("run_id", 0L),
            source = "tcp",
        )
    }.getOrNull()

    private fun fetchProvider(): Sample? = runCatching {
        val resolver = contentResolver() ?: return null
        resolver.query(Uri.parse(AUTHORITY_URI), null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            parseRow(
                protocol = cursor.readText("protocol") ?: "",
                running = cursor.readLong("running") ?: 0L,
                updated = cursor.readLong("updated_elapsed_millis") ?: -1L,
                latitude = cursor.readDouble("latitude") ?: Double.NaN,
                longitude = cursor.readDouble("longitude") ?: Double.NaN,
                speed = cursor.readDouble("speed_mps") ?: Double.NaN,
                bearing = cursor.readDouble("bearing_deg") ?: Double.NaN,
                runId = cursor.readLong("run_id") ?: 0L,
                source = "provider",
            )
        }
    }.getOrNull()

    private fun parseRow(
        protocol: String,
        running: Long,
        updated: Long,
        latitude: Double,
        longitude: Double,
        speed: Double,
        bearing: Double,
        runId: Long,
        source: String,
    ): Sample? {
        if (protocol != PROTOCOL || running != 1L || runId <= 0L) return null
        if (!isFresh(updated, SystemClock.elapsedRealtime())) return null
        if (!latitude.isFinite() || latitude !in -90.0..90.0) return null
        if (!longitude.isFinite() || longitude !in -180.0..180.0) return null
        return Sample(
            Fix(
                latitude, longitude,
                if (speed.isFinite() && speed >= 0 && speed <= Float.MAX_VALUE) speed.toFloat() else Float.NaN,
                if (bearing.isFinite() && bearing >= 0 && bearing < 360) bearing.toFloat() else Float.NaN,
                runId,
            ),
            updated,
            source,
        )
    }

    // The module runs inside an arbitrary target process, where the standard
    // ContextProvider path does not exist; `ActivityThread.currentApplication()`
    // is the one handle every process has once the app is created. Before that,
    // this returns null and the caller falls back to the anchor.
    private fun contentResolver(): ContentResolver? = runCatching {
        val context = Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
        context?.contentResolver
    }.getOrNull()

    private fun Cursor.readLong(column: String): Long? {
        val index = runCatching { getColumnIndexOrThrow(column) }.getOrNull() ?: return null
        if (isNull(index)) return null
        return getLong(index)
    }

    private fun Cursor.readText(column: String): String? {
        val index = runCatching { getColumnIndexOrThrow(column) }.getOrNull() ?: return null
        if (isNull(index)) return null
        return getString(index)
    }

    private fun Cursor.readDouble(column: String): Double? {
        val index = runCatching { getColumnIndexOrThrow(column) }.getOrNull() ?: return null
        if (isNull(index)) return null
        val value = getDouble(index)
        return value.takeIf { it.isFinite() }
    }
}

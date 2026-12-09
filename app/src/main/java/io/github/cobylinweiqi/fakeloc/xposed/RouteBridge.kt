package io.github.cobylinweiqi.fakeloc.xposed

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.SystemClock

/**
 * Pulls the current fix from Route Lab's read-only state provider
 * (`dev.dsh.routelab.route`, protocol `route-lab-1`).
 *
 * ## Why this exists
 *
 * Route Lab drives a running track (rounded route, pace profile, countdown)
 * through Android's standard mock providers. Plain mock output reaches every
 * app that subscribes to `gps`/`network` — but not an app whose own engine
 * ignores the platform, and not a fix `FakeLoc` should keep overwriting with
 * its own anchor. When the user enables [SpoofConfig.routeBridge], this module
 * stops answering with the anchor and forwards Route Lab's current output
 * instead: the track, its pace and its bearing, through the same hook set.
 *
 * ## Pull shape, and why the numbers are safe to trust
 *
 * A query wakes nobody and Route Lab ticks at 1 Hz, so this object refreshes at
 * most every [MIN_REFRESH_MS] and caches between reads — the getter hooks call
 * [current] far more often than that. A row is used only when:
 *
 *  * `protocol` is exactly `route-lab-1` — an unknown shape is a foreign
 *    provider, not a newer one, and is refused rather than guessed;
 *  * `running` is 1 and `updated_elapsed_millis` (monotonic clock) is younger
 *    than [STALE_MS] — a dead service must never feed the track;
 *  * latitude/longitude are non-null and finite.
 *
 * Anything else yields `null` and the caller falls back to the anchor. Failures
 * are backed off for [MISSING_BACKOFF_MS] so a device without Route Lab pays
 * one binder call every ten seconds, not one per getter read.
 *
 * ## Why there is no permission on the provider
 *
 * Route Lab publishes the same numbers the system mock provider already makes
 * device-visible while a session runs; a signature gate could not be honoured
 * by a self-built companion anyway. See Route Lab 1.0.8 `RouteStateProvider`.
 */
internal object RouteBridge {

    private const val TAG = "RouteBridge"

    private const val AUTHORITY_URI = "content://dev.dsh.routelab.route/position"
    private const val PROTOCOL = "route-lab-1"

    /** Route Lab ticks at 1 Hz; faster re-reads burn binder calls for nothing. */
    private const val MIN_REFRESH_MS = 400L

    /** A row older than this means the service died without a clean stop. */
    private const val STALE_MS = 3_000L

    /** Backoff after a failed/absent provider, so a device without Route Lab
     *  pays one probe every ten seconds instead of one per getter call. */
    private const val MISSING_BACKOFF_MS = 10_000L

    /** One delivered track point, in WGS-84 degrees. */
    data class Fix(
        val latitude: Double,
        val longitude: Double,
        val speedMps: Float,
        val bearingDeg: Float,
        val runId: Long,
    )

    @Volatile
    private var cached: Fix? = null

    @Volatile
    private var cachedAt: Long = 0L

    @Volatile
    private var lastFailureAt: Long = Long.MIN_VALUE

    /** Current track point, or `null` to fall back to the anchor. */
    fun current(): Fix? {
        // Route Lab must observe its own probe cleanly; reading our own output
        // back through this bridge would also make the module rewrite it.
        if (HookState.packageName() == "dev.dsh.routelab") return null

        val now = SystemClock.elapsedRealtime()
        val fix = cached
        if (fix != null && now - cachedAt < MIN_REFRESH_MS) return fix
        if (now - lastFailureAt < MISSING_BACKOFF_MS) return fix

        val fetched = fetch()
        if (fetched != null) {
            if (fix == null) {
                HookKit.info(TAG, "Route Lab track acquired (run ${fetched.runId})")
            } else if (fix.runId != fetched.runId) {
                HookKit.info(TAG, "Route Lab session switched to run ${fetched.runId}")
            }
            cached = fetched
            cachedAt = now
        } else {
            if (fix != null) HookKit.info(TAG, "Route Lab track unavailable; falling back to anchor")
            lastFailureAt = now
        }
        return fetched ?: fix
    }

    /** Drops the cache so the next read re-probes immediately. */
    fun invalidate() {
        cached = null
        cachedAt = 0L
        lastFailureAt = Long.MIN_VALUE
    }

    private fun fetch(): Fix? = runCatching {
        val resolver = contentResolver() ?: return null
        resolver.query(Uri.parse(AUTHORITY_URI), null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            if (cursor.readText("protocol") != PROTOCOL) return null
            if (cursor.readLong("running") != 1L) return null
            val updated = cursor.readLong("updated_elapsed_millis")
            val now = SystemClock.elapsedRealtime()
            if (updated == null || now - updated > STALE_MS || updated > now) return null
            val latitude = cursor.readDouble("latitude") ?: return null
            val longitude = cursor.readDouble("longitude") ?: return null
            Fix(
                latitude = latitude,
                longitude = longitude,
                speedMps = cursor.readDouble("speed_mps")?.toFloat() ?: Float.NaN,
                bearingDeg = cursor.readDouble("bearing_deg")?.toFloat() ?: Float.NaN,
                runId = cursor.readLong("run_id") ?: 0L,
            )
        }
    }.getOrNull()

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

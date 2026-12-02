package com.wrick.DacVolumeFix.usb

/**
 * Waits for an adapter to settle after it is plugged in.
 *
 * Returns the adapter's connection id (its /dev/bus/usb path, which changes on
 * every reconnect) once the same connection has been present and ready
 * continuously for [stableMs], or null if that doesn't happen within [maxMs].
 * Any disconnect, reconnect or loss of readiness restarts the count.
 *
 * Kept free of Android classes so it can be tested off-device.
 */
object PlugStability {
    suspend fun waitForStable(
        stableMs: Long,
        maxMs: Long,
        pollMs: Long,
        now: () -> Long,
        sleep: suspend (Long) -> Unit,
        currentConnection: () -> String?,
        isReady: () -> Boolean
    ): String? {
        val deadline = now() + maxMs
        var stableId: String? = null
        var stableSince = 0L
        while (now() < deadline) {
            val t = now()
            val id = currentConnection()
            val ready = id != null && isReady()
            if (!ready || id != stableId) {
                // Not there, not set up yet, or reconnected: start counting again.
                stableId = if (ready) id else null
                stableSince = t
            } else if (t - stableSince >= stableMs) {
                return id
            }
            sleep(pollMs)
        }
        return null
    }
}

package damien.nodeworks.script.preset

/**
 * When a preset may next try to plan a craft after planning failed.
 *
 * Planning walks the whole recipe tree and scans storage for every ingredient, so a
 * stocker whose craft can't go ahead (an ingredient ran out deep in the chain, no CPU can
 * fit it) would otherwise pay that cost again on every run while nothing changes. Each
 * failure in a row doubles the wait, starting at the preset's own interval and capped at
 * [maxDelayTicks] (or the interval, if that is longer). A successful plan resets it.
 */
class CraftRetryBackoff(private val maxDelayTicks: Long = DEFAULT_MAX_DELAY_TICKS) {

    /** Failed plans in a row. */
    var failures: Int = 0
        private set

    private var retryAt: Long = Long.MIN_VALUE
    private var lastDelay: Long = 0L

    /** Whether a plan may be tried at game tick [now]. A clock that went back by more than
     *  the last wait (another world, a reset counter) counts as ready. */
    fun ready(now: Long): Boolean = now >= retryAt || retryAt - now > lastDelay

    /** Record a failed plan at [now] for a preset that runs every [intervalTicks]. */
    fun onFailure(now: Long, intervalTicks: Int) {
        failures++
        val interval = intervalTicks.coerceAtLeast(1).toLong()
        val cap = maxOf(maxDelayTicks, interval)
        val shift = (failures - 1).coerceAtMost(30)
        // interval shl shift can't overflow: interval < 2^31 and shift <= 30.
        lastDelay = minOf(interval shl shift, cap)
        retryAt = now + lastDelay
    }

    /** Plan again on the next run, after a successful plan or a change of settings. */
    fun reset() {
        failures = 0
        retryAt = Long.MIN_VALUE
        lastDelay = 0L
    }

    companion object {
        /** 30 seconds at 20 ticks per second. */
        const val DEFAULT_MAX_DELAY_TICKS = 600L
    }
}

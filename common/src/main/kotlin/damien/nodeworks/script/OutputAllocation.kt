package damien.nodeworks.script

/**
 * How an [OutputCollector] shares one item type it found in a machine between the jobs
 * waiting on that machine. Pure arithmetic, unit-tested in OutputAllocationTest.
 *
 * Copies of an item are interchangeable, so nothing here guesses which operation made
 * which copy. Guaranteed counts are filled first, oldest job first, live jobs before
 * stale ones. What is left fills the live jobs' optional counts, and anything past that
 * is surplus for network storage. A bonus copy of a job's main output therefore counts
 * toward its guaranteed count, and the copy its last operation makes later goes to
 * storage instead, the same items either way.
 */
object OutputAllocation {

    enum class Mode {
        /** Takes its outputs into its CPU's buffer. */
        LIVE,
        /** Its craft was cancelled or replaced. Still empties the machine of what it is
         *  owed, into network storage, after the live jobs are served. */
        STALE,
        /** Its CPU is unformed and can't take anything. What it is owed stays in the
         *  machine until the CPU is back. */
        PAUSED,
    }

    /** One job's need for one item type: guaranteed copies still owed, optional copies
     *  it may still take. In the order the jobs joined. */
    data class Demand(val mode: Mode, val required: Long, val optional: Long)

    /** One job's part of a haul, by the same index as its [Demand]. */
    data class Share(val required: Long, val optional: Long)

    data class Plan(val shares: List<Share>, val surplus: Long)

    /** A paused job still owed copies of this item. Nothing past the guaranteed counts
     *  may leave the machine then, or a copy the paused job needs would go to storage. */
    private fun blocked(demands: List<Demand>): Boolean =
        demands.any { it.mode == Mode.PAUSED && it.required > 0L }

    /**
     * How many copies to take out of the machine this poll. The guaranteed counts of the
     * jobs that can take them, plus the live jobs' optional counts, plus [headroom] when a
     * live job is waiting, so bonus-multiplied machines (a SAG mill with grinding balls)
     * keep their output slots clear. The headroom caps how much one poll moves, so a
     * "machine" that is really a big storage (an ME interface) is never drained whole.
     */
    fun want(demands: List<Demand>, headroom: Long): Long {
        var total = 0L
        for (d in demands) if (d.mode != Mode.PAUSED) total = sat(total, d.required)
        if (blocked(demands)) return total
        for (d in demands) if (d.mode == Mode.LIVE) total = sat(total, d.optional)
        if (demands.any { it.mode == Mode.LIVE }) total = sat(total, headroom)
        return total
    }

    /** Share [found] copies between [demands], see the class comment for the order. */
    fun allocate(found: Long, demands: List<Demand>): Plan {
        val required = LongArray(demands.size)
        val optional = LongArray(demands.size)
        var left = found.coerceAtLeast(0L)
        for (mode in arrayOf(Mode.LIVE, Mode.STALE)) {
            for ((i, d) in demands.withIndex()) {
                if (left <= 0L) break
                if (d.mode != mode) continue
                val n = minOf(left, d.required.coerceAtLeast(0L))
                required[i] = n
                left -= n
            }
        }
        if (!blocked(demands)) {
            for ((i, d) in demands.withIndex()) {
                if (left <= 0L) break
                if (d.mode != Mode.LIVE) continue
                val n = minOf(left, d.optional.coerceAtLeast(0L))
                optional[i] = n
                left -= n
            }
        }
        return Plan(demands.indices.map { Share(required[it], optional[it]) }, left)
    }

    private fun sat(a: Long, b: Long): Long {
        val s = a + b.coerceAtLeast(0L)
        return if (s < a) Long.MAX_VALUE else s
    }
}

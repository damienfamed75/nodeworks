package damien.nodeworks.script.cpu

/**
 * Picks the CPU a new craft runs on.
 *
 * Smallest buffer first, so a craft uses the smallest CPU that can hold it and big
 * CPUs stay free for the crafts only they can run. Players can then build CPUs of
 * different sizes on purpose: 64 planks for an auto-restock should not tie up the
 * 300k-buffer CPU.
 *
 * Among CPUs with the same buffer, the fastest goes first: higher throttle (every op's
 * cost falls with it), then more threads. Position breaks any remaining tie, so the
 * same CPU wins every time.
 *
 * Kept free of block entities so it can be unit-tested without a world.
 */
object CpuSelection {

    /** What [ORDER] looks at for one CPU. [posKey] is the CPU's `BlockPos.asLong()`. */
    data class Stats(
        val bufferCapacity: Long,
        val throttle: Float,
        val threadCount: Int,
        val posKey: Long,
    )

    val ORDER: Comparator<Stats> = compareBy<Stats> { it.bufferCapacity }
        .thenByDescending { it.throttle }
        .thenByDescending { it.threadCount }
        .thenBy { it.posKey }

    /** One formed CPU as [select] sees it. */
    data class Candidate<T>(
        val cpu: T,
        val stats: Stats,
        val typesCapacity: Int,
        /** Items and types already in the buffer, e.g. leftovers waiting for the idle drain. */
        val countUsed: Long,
        val typesUsed: Int,
        /** Free to take a new craft: scheduler idle and no craft holding the buffer
         *  (a scripted craft waiting for its callback still owns its items). */
        val accepting: Boolean,
        /** In a chunk that ticks block entities. A CPU outside simulation distance would
         *  take the craft and then never run it. */
        val ticking: Boolean = true,
    )

    sealed interface Outcome<out T> {
        data class Chosen<T>(val cpu: T) : Outcome<T>
        /** [busyFitting]: the CPUs that could fit the craft but were busy, set with [ALL_BUSY]. */
        data class Rejected<T>(val reason: String, val busyFitting: List<T> = emptyList()) : Outcome<T>
    }

    const val NO_FORMED_CPU = "No formed Crafting CPU on the network. A CPU needs at least one Buffer block."
    const val ALL_BUSY = "All Crafting CPUs that can fit this craft are busy. Wait for one to finish or add more CPUs."
    const val NOT_TICKING = "The only Crafting CPUs that can fit this craft are in chunks that aren't ticking. Go near them or keep their chunks loaded."

    /**
     * The first candidate in [ORDER] that fits the craft and is accepting, judged by
     * [check] (count capacity, types capacity). A CPU that would fit when empty but is
     * busy, or whose leftovers leave too little room right now, counts as busy.
     *
     * A CPU whose chunk isn't ticking is skipped. When nothing is chosen, the reason is
     * [ALL_BUSY] if a busy CPU could fit the craft, [NOT_TICKING] if only CPUs in
     * non-ticking chunks could, otherwise the rejection of the largest CPU (count capacity, then types capacity),
     * the most useful upgrade advice for the player.
     */
    fun <T> select(
        candidates: List<Candidate<T>>,
        check: (countCapacity: Long, typesCapacity: Int) -> CpuFeasibility.Result,
    ): Outcome<T> {
        if (candidates.isEmpty()) return Outcome.Rejected(NO_FORMED_CPU)

        var largestRejected: Candidate<T>? = null
        var largestReason: String? = null
        val busyFitting = ArrayList<T>()
        var feasibleButNotTicking = false

        for (c in candidates.sortedWith(compareBy(ORDER) { it.stats })) {
            val whenEmpty = check(c.stats.bufferCapacity, c.typesCapacity)
            if (!whenEmpty.ok) {
                val l = largestRejected
                if (l == null || c.stats.bufferCapacity > l.stats.bufferCapacity ||
                    (c.stats.bufferCapacity == l.stats.bufferCapacity && c.typesCapacity > l.typesCapacity)
                ) {
                    largestRejected = c
                    largestReason = whenEmpty.reason
                }
                continue
            }
            if (!c.ticking) {
                feasibleButNotTicking = true
                continue
            }
            if (!c.accepting) {
                busyFitting.add(c.cpu)
                continue
            }
            if (c.countUsed > 0L || c.typesUsed > 0) {
                val now = check(
                    (c.stats.bufferCapacity - c.countUsed).coerceAtLeast(0L),
                    (c.typesCapacity - c.typesUsed).coerceAtLeast(0),
                )
                if (!now.ok) {
                    busyFitting.add(c.cpu)
                    continue
                }
            }
            return Outcome.Chosen(c.cpu)
        }

        if (busyFitting.isNotEmpty()) return Outcome.Rejected(ALL_BUSY, busyFitting)
        return Outcome.Rejected(
            when {
                feasibleButNotTicking -> NOT_TICKING
                largestReason != null -> largestReason
                else -> "No Crafting CPU on the network has enough buffer capacity."
            }
        )
    }
}

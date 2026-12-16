package damien.nodeworks.script.cpu

/** The split behind [BlockProcessingHandler]'s spreading of batches over a machine bank,
 *  kept free of game classes so it can be tested on its own. */
object MachineShares {
    /**
     * How many of [batches] each machine gets, given how many more each has room for
     * ([caps]), its card priority, and how many it [already] took. The highest-priority
     * machines fill before any lower one gets a batch. Within one priority the batches level
     * the machines' totals (already + share) as evenly as their room allows, the first
     * machines in order taking the extras.
     */
    fun plan(
        batches: Long,
        caps: LongArray,
        priorities: IntArray,
        already: LongArray = LongArray(caps.size),
    ): LongArray {
        val shares = LongArray(caps.size)
        var left = batches
        for (tier in priorities.distinct().sortedDescending()) {
            if (left <= 0L) break
            val members = caps.indices.filter { priorities[it] == tier && caps[it] > 0L }
            // Each pass raises the lowest machines to the next level, or until one fills or
            // the batches run out, so it ends within twice the members' count of passes.
            while (left > 0L) {
                val live = members.filter { caps[it] > shares[it] }
                if (live.isEmpty()) break
                val level = { i: Int -> already[i] + shares[i] }
                val low = live.minOf(level)
                val atLow = live.filter { level(it) == low }
                val next = live.filter { level(it) > low }.minOfOrNull(level)
                var raise = atLow.minOf { caps[it] - shares[it] }
                if (next != null) raise = minOf(raise, next - low)
                if (raise <= left / atLow.size) {
                    for (i in atLow) shares[i] += raise
                    left -= raise * atLow.size
                } else {
                    val per = left / atLow.size
                    val extra = (left % atLow.size).toInt()
                    for ((k, i) in atLow.withIndex()) shares[i] += per + if (k < extra) 1L else 0L
                    left = 0L
                }
            }
        }
        return shares
    }
}

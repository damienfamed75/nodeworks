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
     *
     * With [spread] off the batches are not shared: each machine in that same order takes
     * all it has room for before the next one gets any, so one machine runs the whole call
     * when it can.
     *
     * O(n log n) for n machines: each priority tier finds its water level by binary search.
     */
    fun plan(
        batches: Long,
        caps: LongArray,
        priorities: IntArray,
        already: LongArray = LongArray(caps.size),
        spread: Boolean = true,
    ): LongArray {
        val shares = LongArray(caps.size)
        if (batches <= 0L) return shares
        // Stable, so machines of one priority stay in their given order.
        val order = caps.indices.filter { caps[it] > 0L }.sortedByDescending { priorities[it] }
        var left = batches
        var start = 0
        while (start < order.size && left > 0L) {
            var end = start
            while (end < order.size && priorities[order[end]] == priorities[order[start]]) end++
            left -= if (spread) fillTier(order.subList(start, end), left, caps, already, shares)
            else fillInOrder(order.subList(start, end), left, caps, shares)
            start = end
        }
        return shares
    }

    /** Gives [tier] up to [left] batches, each machine taking all it can before the next. */
    private fun fillInOrder(tier: List<Int>, left: Long, caps: LongArray, shares: LongArray): Long {
        var rem = left
        for (i in tier) {
            if (rem <= 0L) break
            shares[i] = minOf(caps[i], rem)
            rem -= shares[i]
        }
        return left - rem
    }

    /** Gives [tier] (in order) up to [left] batches, leveling already + share. Returns how many. */
    private fun fillTier(tier: List<Int>, left: Long, caps: LongArray, already: LongArray, shares: LongArray): Long {
        // What machine i gets when the tier is filled to level l.
        fun given(i: Int, l: Long): Long = (l - already[i]).coerceIn(0L, caps[i])
        // Total at level l, or limit + 1 once it passes [limit], so it can't overflow.
        fun total(l: Long, limit: Long): Long {
            var t = 0L
            for (i in tier) {
                val g = given(i, l)
                if (g > limit - t) return if (limit == Long.MAX_VALUE) limit else limit + 1L
                t += g
            }
            return t
        }
        var lo = tier.minOf { already[it] }
        var hi = tier.maxOf { already[it] + caps[it] }
        if (total(hi, left) <= left) {
            var sum = 0L
            for (i in tier) { shares[i] = caps[i]; sum += caps[i] }
            return sum
        }
        // Highest level whose total still fits in left: total(lo) is 0, total(hi) > left.
        while (hi - lo > 1L) {
            val mid = lo + (hi - lo) / 2L
            if (total(mid, left) <= left) lo = mid else hi = mid
        }
        var rem = left
        for (i in tier) {
            shares[i] = given(i, lo)
            rem -= shares[i]
        }
        // The rest go one each to the first machines sitting at that level with room. There
        // are more of them than batches left, or the next level would have fit.
        for (i in tier) {
            if (rem <= 0L) break
            if (already[i] <= lo && already[i] + caps[i] > lo) {
                shares[i]++
                rem--
            }
        }
        return left
    }
}

package damien.nodeworks.script.cpu

import damien.nodeworks.platform.RoundRobinSpread

/** The split behind [BlockProcessingHandler]'s spreading of batches over a machine bank,
 *  kept free of game classes so it can be tested on its own. */
object MachineShares {
    /** How many of [batches] each machine gets, given what each has room for ([caps]) and its
     *  card priority. The highest-priority machines fill before any lower one gets a batch,
     *  and machines of equal priority share evenly, the first ones in order taking the extras. */
    fun plan(batches: Long, caps: LongArray, priorities: IntArray): LongArray {
        val shares = LongArray(caps.size)
        var unplanned = batches
        for (tier in priorities.distinct().sortedDescending()) {
            if (unplanned <= 0L) break
            val members = caps.indices.filter { priorities[it] == tier }
            val tierShares = LongArray(members.size)
            RoundRobinSpread.plan(unplanned, LongArray(members.size) { caps[members[it]] }, tierShares)
            for ((k, i) in members.withIndex()) {
                shares[i] = tierShares[k]
                unplanned -= tierShares[k]
            }
        }
        return shares
    }
}

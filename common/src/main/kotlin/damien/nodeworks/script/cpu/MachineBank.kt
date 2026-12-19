package damien.nodeworks.script.cpu

/**
 * [cap]: most whole batches, up to the asked number, the machine has room for.
 * [priority]: the highest priority among its cards that take any of the inputs, so a
 * high-priority card on a side that refuses everything doesn't promote the machine.
 * [hasStorage]: any of its cards faces a block that holds items. A machine whose items
 * sit behind some faces only (a sided machine with a face switched off) is still one, and
 * is never pooled with another, which could split a batch.
 */
internal class MachineProbe(val cap: Long, val priority: Int, val hasStorage: Boolean)

/**
 * The machines of one handler call, probed lazily in priority order. A bank of a thousand
 * furnaces asked for 40 batches probes the first 40 that have room, not all thousand,
 * and gives the same split a full probe would.
 *
 * [spread] off (a handler not in Distributed mode) gives each machine in order all it has
 * room for before the next gets any, and never waits for peers.
 */
internal class MachineBank(
    private val priorities: IntArray,
    private val spread: Boolean = true,
    private val probe: (Int) -> MachineProbe,
) {
    private val probes = arrayOfNulls<MachineProbe>(priorities.size)
    /** Machines probed so far, always a prefix of the priority-sorted bank. */
    private var probed = 0
    private val taken = LongArray(priorities.size)
    /** A machine that refused part of its share is out for the rest of the call. */
    private val refused = BooleanArray(priorities.size)

    /** Null means no candidate has item storage. Only then may the caller pool cards. */
    fun dispatch(
        batches: Long,
        waitForPeers: (() -> Int)? = null,
        send: (Int, Long) -> StepOutcome,
    ): StepOutcome? {
        var sent = 0L
        var full = true
        var reason: String? = null
        while (sent < batches) {
            val left = batches - sent
            probeEnoughFor(left)
            val shares = plan(left)
            if (shares.all { it == 0L }) break
            // Only defer before the first insert. Once a step has moved anything, finish
            // the dispatch and register its output pull in this same call.
            if (spread && sent == 0L && waitForPeers != null && shares.any { it > 1L }) {
                val blocked = mutableSetOf<Int>()
                for (i in shares.indices) {
                    val machine = probes[i]!!
                    if (machine.hasStorage && machine.cap == 0L) blocked += priorities[i]
                }
                if (shares.indices.any { shares[it] > 1L && probes[it]!!.priority in blocked }) {
                    val delay = waitForPeers()
                    if (delay > 0) return StepOutcome(0, null, false, retryAfter = delay)
                }
            }
            for ((i, share) in shares.withIndex()) {
                if (share == 0L) continue
                val result = send(i, share)
                sent += result.sent
                if (result.lost) return result.copy(sent = sent)
                taken[i] += result.sent
                if (result.sent < share) {
                    refused[i] = true
                    if (reason == null) reason = result.reason
                    full = full && result.full
                }
            }
        }
        if (sent == 0L && probes.none { it?.hasStorage == true }) return null
        return StepOutcome(sent, reason, full && sent == 0L)
    }

    private fun room(i: Int): Long = if (refused[i]) 0L else probes[i]!!.cap - taken[i]

    /**
     * Probe until planning [left] batches over the probed machines gives what planning over
     * all of them would. Unprobed machines have priority at most [ub], the next one's top
     * priority. That holds once the probed machines above [ub] have room for every batch,
     * or the rest fit one apiece on probed machines at [ub] that took nothing yet: those
     * come first in order, so the plan's extras go to them before any unprobed machine.
     * Without [spread] a probed machine at [ub] comes before every unprobed one, so all of
     * its room counts, whatever it took already.
     */
    private fun probeEnoughFor(left: Long) {
        var countedUb: Int? = null
        var above = 0L
        var fresh = 0L
        fun count(i: Int) {
            val ub = countedUb ?: return
            val r = room(i)
            if (r <= 0L) return
            val p = probes[i]!!.priority
            if (p > ub) above += r
            else if (p == ub && !spread) fresh += r
            else if (p == ub && taken[i] == 0L) fresh++
        }
        fun recount() {
            countedUb = if (probed < priorities.size) priorities[probed] else null
            above = 0L
            fresh = 0L
            for (i in 0 until probed) count(i)
        }
        recount()
        while (probed < priorities.size) {
            if (above >= left || fresh >= left - above) return
            probes[probed] = probe(probed)
            probed++
            // The next machine's priority only falls, so a recount happens once per tier.
            if (probed < priorities.size && priorities[probed] == countedUb) count(probed - 1)
            else recount()
        }
    }

    /** Shares of [left] batches over the probed machines, by bank index; the
     *  array covers only the probed prefix, every later machine gets nothing. */
    private fun plan(left: Long): LongArray {
        val room = LongArray(probed) { room(it) }
        val actualPriorities = IntArray(probed) { probes[it]!!.priority }
        // Balanced on what each machine already took this call, so a refusal's
        // leftovers even out the survivors instead of piling onto the first.
        return MachineShares.plan(left, room, actualPriorities, taken.copyOf(probed), spread)
    }
}

/** [lost]: a failed step couldn't pull every input it had placed back out. */
internal data class StepOutcome(val sent: Long, val reason: String?, val full: Boolean, val lost: Boolean = false, val retryAfter: Int = 0)

/** One wait budget per pending chunk. A 39-batch order on eight machines can leave
 * one machine idle a whole cycle early. Bound the wait because output cards can be
 * shared with unrelated jobs, and a blocked input may never accept this recipe. */
internal class BankWait {
    private var deadline: Long? = null

    fun delay(now: Long, busy: () -> Boolean): Int {
        val end = deadline
        if (end != null && now >= end) return 0
        if (!busy()) {
            if (end != null) return 0
            deadline = now + 1
            return 1
        }
        val until = end ?: (now + 200L).also { deadline = it }
        return minOf(5L, until - now).toInt()
    }
}

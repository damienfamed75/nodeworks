package damien.nodeworks.script.cpu

/** One attempted step. A channel can contain unrelated stock, so undo each delivery
 * through its original card, including partial deliveries of the failing ingredient. */
internal class StepTransfers<Card, Key> {
    private data class Delivery<Card, Key>(val card: Card, val key: Key, val count: Long)
    private val deliveries = mutableListOf<Delivery<Card, Key>>()

    fun record(card: Card, key: Key, count: Long) {
        if (count > 0) deliveries.add(Delivery(card, key, count))
    }

    /** Return the total shortfall. Keep recovering other deliveries after a refusal. */
    fun rollback(recover: (Card, Key, Long) -> Long): Long {
        var missing = 0L
        for ((card, key, count) in deliveries.asReversed()) {
            missing += count - recover(card, key, count).coerceIn(0L, count)
        }
        deliveries.clear()
        return missing
    }
}

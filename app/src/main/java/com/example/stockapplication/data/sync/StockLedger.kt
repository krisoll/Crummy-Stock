package com.example.stockapplication.data.sync

import com.example.stockapplication.data.StockEvent
import com.example.stockapplication.data.StockEventKind

data class StockLedgerResult(
    val quantity: Int,
    val applied: List<StockEvent>,
    val conflicts: List<StockEvent>,
)

/**
 * Pure stock arithmetic for the shared pool.
 *
 * The same function is used when rebuilding a quantity from a snapshot and when checking whether
 * a manual stocktake is still safe to apply. It has no database or clock dependency, which is what
 * makes the concurrent-sale cases testable without two phones.
 */
object StockLedger {

    /**
     * Applies [events] to [baseQuantity], oldest first, exactly once per event uuid.
     *
     * Deltas are additive, so two offline sales of one unit both subtract even though each device
     * only knew about its own sale when it made it. A stocktake is skipped — not clamped — when
     * anything else happened to the same product after the count began; it is returned in
     * [StockLedgerResult.conflicts] so the UI can ask for a recount.
     */
    fun materialize(baseQuantity: Int, events: Iterable<StockEvent>): StockLedgerResult {
        val ordered = events
            .distinctBy { it.uuid }
            .sortedWith(compareBy<StockEvent>({ it.seq }, { it.at }, { it.uuid }))
        var quantity = baseQuantity
        val applied = ArrayList<StockEvent>(ordered.size)
        val conflicts = ArrayList<StockEvent>()
        ordered.forEach { event ->
            /* A previously rejected stocktake is history, not a movement: applying its delta now
               would be the very overwrite the conflict check prevented. */
            if (event.conflicted != 0) return@forEach
            if (isStocktakeStale(event, ordered)) {
                conflicts += event
                return@forEach
            }
            quantity = addClamped(quantity, event.delta)
            applied += event
        }
        return StockLedgerResult(quantity = quantity, applied = applied, conflicts = conflicts)
    }

    /**
     * True when a stocktake's base revision is older than another accepted change for the same
     * product.
     *
     * Hub sequence numbers order pushed events. Events still waiting for a push all have `seq = 0`,
     * so their local timestamps decide whether they happened after the count began.
     */
    fun isStocktakeStale(event: StockEvent, allEvents: Iterable<StockEvent>): Boolean {
        if (event.kind != StockEventKind.STOCKTAKE) return false
        return allEvents.any { other ->
            if (other.uuid == event.uuid ||
                other.productUuid != event.productUuid ||
                other.conflicted != 0 ||
                /* An opening/migration event is the baseline the count already includes, not a
                   change that happened after the count began. */
                other.reason == "opening" ||
                other.reason == "migration"
            ) {
                return@any false
            }
            if (other.seq == 0L) {
                /* An unpushed local movement made after the count began still conflicts. */
                other.at > event.baseAt
            } else {
                /* Only a revision between the stocktake's base and its own position was
                   concurrent. Events pushed after the stocktake apply on top of it. */
                (event.seq == 0L || other.seq < event.seq) && other.seq > event.baseSeq
            }
        }
    }

    private fun addClamped(quantity: Int, delta: Int): Int =
        (quantity.toLong() + delta.toLong())
            .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
            .toInt()
}

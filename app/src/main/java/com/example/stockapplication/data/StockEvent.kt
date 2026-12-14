package com.example.stockapplication.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One immutable change to the shared stock pool.
 *
 * Quantity is a materialized cache; these events are the merge authority. A sale, restock,
 * stocktake correction or refund appends one event, and every device applies the same delta once.
 * The uuid is what makes a retried revision safe: applying the same event twice would be a double
 * sale, so the receiver checks the primary key before touching [Product.quantity].
 *
 * Events are never edited. A stocktake is an absolute correction expressed as a delta from the
 * count the user started with; [baseSeq] is the revision that count was based on, which is how a
 * concurrent sale is detected instead of silently overwritten.
 */
@Entity(
    tableName = "stock_events",
    indices = [
        Index("productUuid"),
        Index(value = ["poolId", "productUuid"]),
        Index("dirty"),
    ],
)
data class StockEvent(
    @PrimaryKey val uuid: String,
    /** Product whose pool quantity this event changes. */
    val productUuid: String,
    /** The shared pool this event belongs to; blank on pre-shared-stock rows. */
    val poolId: String,
    /** Signed change in whole units. Negative means stock left the pool. */
    val delta: Int,
    /** Human/audit reason: sale, restock, stocktake, refund, import, … */
    val reason: String = "",
    /** [StockEventKind.DELTA] or [StockEventKind.STOCKTAKE]. */
    val kind: String = StockEventKind.DELTA,
    /**
     * For a stocktake, the revision the physical count was based on. Zero for ordinary deltas.
     * A later event with `seq > baseSeq` means the count is stale and must be flagged.
     */
    val baseSeq: Long = 0L,
    /** For a stocktake, when the physical count began; orders unpushed local events too. */
    val baseAt: Long = 0L,
    /** Device that authored the event, for the audit trail. */
    val deviceId: String = "",
    /** Sale/order/request uuid that caused the event, when there is one. */
    val sourceUuid: String = "",
    /** When the change happened, epoch millis. */
    val at: Long = 0L,
    /** Revision that carried this event; 0 until it has been pushed. */
    val seq: Long = 0L,
    /** 1 until this event has been committed to the hub. */
    val dirty: Int = 1,
    /** 1 when a stocktake was found to be based on a stale revision and was not applied. */
    val conflicted: Int = 0,
)

object StockEventKind {
    const val DELTA = "delta"
    const val STOCKTAKE = "stocktake"
}

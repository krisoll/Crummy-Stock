package com.example.stockapplication.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** An immutable record of a single unit sold, used for the sales history screen. */
@Entity(
    tableName = "sales",
    foreignKeys = [
        ForeignKey(
            entity = Product::class,
            parentColumns = ["id"],
            childColumns = ["productId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("productId"), Index("soldAt"), Index("orderId")]
)
data class Sale(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val productId: Long,
    val productName: String,
    val barcode: String,
    val quantity: Int,
    val unitPriceCents: Long,
    val soldAt: Long,
    /** Groups the line items belonging to one checkout. Empty for legacy single-item rows. */
    val orderId: String = "",
    /**
     * Global identity for sync — needed here even though [id] is the primary key, because the id is
     * device-local and renumbered by a restore, while sales are append-only and deduped by uuid
     * across devices (docs/SYNC.md §6.6).
     */
    val uuid: String = "",
    /** Epoch millis of the last change this record admits to (§5). */
    val at: Long = 0L,
    /** 1 while an edit here has not been committed to the hub (§6.11). Local-only flag. */
    val dirty: Int = 0,
) {
    val totalCents: Long get() = unitPriceCents * quantity
}

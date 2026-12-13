package com.example.stockapplication.data

import androidx.room.Entity
import androidx.room.Index

/**
 * One product's quantity at one location, as the hub last saw it.
 *
 * Stock belongs to *each* location and flows only up (docs/SYNC.md §1). This table is the
 * consolidated view for main and the display-only copy for a sub; the device's own count stays in
 * `products.quantity` and the merge deliberately does not touch that row (§6.11). Keyed by
 * `productUuid` because the integer product id is device-local and collides between installs (§2).
 * A row survives even when its product is unknown locally — a stock event may arrive in an earlier
 * rev than the product itself, and dropping it would silently lose a delivery (§6.5).
 */
@Entity(
    tableName = "location_stock",
    primaryKeys = ["productUuid", "locationId"],
    // Main reads "all stock at this location" for the per-location columns, and the engine prunes
    // a location's rows when it is re-joined; the primary key only indexes productUuid first.
    indices = [Index("locationId")],
)
data class LocationStock(
    val productUuid: String,
    val locationId: String,
    val quantity: Int,
    /** When that count was taken, epoch millis — display and conflict reporting only. */
    val at: Long,
    /** The rev that last wrote this number; `seq` is the sole merge authority (§6.3). */
    val seq: Long,
    /** Free text for the audit trail ("sale", "restock", "transfer-from:loc-1a2b3c4d"). */
    val reason: String = "",
)

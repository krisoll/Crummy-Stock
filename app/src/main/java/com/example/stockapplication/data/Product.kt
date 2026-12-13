package com.example.stockapplication.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A sellable product tracked by the app. [barcode] is the value encoded in the product's
 * QR / barcode label and is used as the lookup key when scanning.
 */
@Entity(
    tableName = "products",
    indices = [Index(value = ["barcode"], unique = true)]
)
data class Product(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val barcode: String,
    val name: String,
    val priceCents: Long = 0L,
    val quantity: Int = 0,
    /** Id of the owning [Category], or null when the product is uncategorised. */
    val categoryId: Long? = null,
    /**
     * File **name** (not a full path) of the product photo inside the app's private
     * `files/product_images` folder — see [ProductImages]. Null when the product has no photo.
     *
     * Only the name is stored so the row survives the app's data directory moving between
     * installs/restores; the folder is resolved at load time.
     */
    val imagePath: String? = null,
    /**
     * Whether the shopkeeper starred this product.
     *
     * A favourite is surfaced at the top of the sales picker, where the time saved by not hunting
     * through an alphabetical list is the whole point. It is a **per-product** flag rather than a
     * tag because it is a single yes/no with no grouping semantics, and it has to be readable
     * without a join on every list.
     *
     * Defaults to `false` so every existing construction site keeps compiling, and so the schema
     * migration can add the column with a safe default (see `MIGRATION_9_10`).
     */
    val favourite: Boolean = false,
    /**
     * Global identity for sync — RFC 4122 v4, lowercase (docs/SYNC.md §2). Assigned lazily: the
     * schema-12 backfill gives every pre-existing row one on first launch (§3). Empty only before
     * that. [id] stays device-local; nothing crossing a sync boundary uses it.
     */
    val uuid: String = "",
    /** Epoch millis of the last change this record admits to; 0 until written (§5). */
    val at: Long = 0L,
    /**
     * 1 while an edit here has not been committed to the hub (§6.11). Local-only: never trusted
     * from the wire and never written to a backup.
     */
    val dirty: Int = 0,
    /**
     * The rev that last published this product's count for *this* location (docs/SYNC.md §6.11).
     *
     * Catalogue edits and count edits are separate facts about the same row: a count change on a
     * sub must not mint a catalogue request, and a rename must not look like a stock push. They
     * therefore carry their own flag, timestamp and sequence, exactly like the desktop model.
     */
    val stockSeq: Long = 0L,
    /** When the count was last taken, epoch millis — display and audit only (§5). */
    val stockAt: Long = 0L,
    /** 1 while a count change has not been committed to the hub. Local-only flag. */
    val stockDirty: Int = 0,
    /**
     * Content hash of [imagePath] (docs/SYNC.md §6.8). The photo travels by its sha-256, never by
     * its local file name, so two devices agree on which picture is which and the same picture is
     * stored once. Empty until the sync pass hashes the file; cleared when the image is replaced.
     */
    val imageHash: String = "",
) {
    val isOutOfStock: Boolean get() = quantity <= 0

    val isLowStock: Boolean get() = quantity in 1..LOW_STOCK_THRESHOLD

    companion object {
        const val LOW_STOCK_THRESHOLD = 5
    }
}

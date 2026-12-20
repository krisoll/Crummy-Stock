package com.example.stockapplication.data

import androidx.room.Entity
import androidx.room.Index

/**
 * The record that a synced row no longer exists — and that every other device must therefore hide
 * it.
 *
 * A deletion is the one change a merge cannot see by looking at the surviving rows, so deletes
 * travel as tombstones: a record is hidden while a tombstone exists for its `uuid` with
 * `tombstone.seq >= record.seq`, and a later re-insert of the same `uuid` resurrects it, which is
 * what the user means when they re-create something someone else deleted (docs/SYNC.md §6.4).
 * Every synced delete in [StockDao] mirrors the row here in the same transaction, with `seq = 0`
 * and `dirty = 1` like any other change that has not been pushed yet (§7.1).
 */
@Entity(
    tableName = "sync_tombstones",
    // A delete is one event per record *kind*: the same uuid could legitimately be a product here
    // and an order there, because sales and catalog never share an id space.
    primaryKeys = ["kind", "uuid"],
    indices = [Index("uuid")],
)
data class SyncTombstone(
    val kind: String,
    val uuid: String,
    /** When this device recorded the delete, epoch millis. */
    val at: Long,
    /** Hub sequence number that carried this delete; 0 until the push lands. */
    val seq: Long,
    /** Free text for the audit trail ("cancelled", "deleted"). Never affects merging. */

    val reason: String = "",
    /** 1 until the delete has been committed to the hub (§6.11). */
    val dirty: Int = 1,
)

/**
 * The `kind` strings used by tombstones, mirroring the rev vocabulary of docs/SYNC.md §4.2 so a
 * tombstone written here needs no translation on the desktop side.
 */
object SyncKinds {
    const val PRODUCT = "product"
    const val CATEGORY = "category"
    const val TAG = "tag"
    const val PROMO = "promo"
    const val EVENT = "event"
    const val EVENT_COST = "eventCost"
    const val PROVIDER = "provider"
    const val MATERIAL = "material"
    const val MATERIAL_ENTRY = "materialEntry"
    const val PRODUCT_MATERIAL = "productMaterial"
    const val SALE = "sale"
    const val ORDER = "order"
}

package com.example.stockapplication.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A catalog edit made on a sub, queued for main to apply.
 *
 * A sub never rewrites the catalog — it proposes, and main applies the proposal itself so the
 * write carries main's seq (docs/SYNC.md §1, §6.7). Nothing here is auto-applied; a request is
 * retired when a catalog record with `uuid == targetUuid` arrives with a later seq, so main's own
 * write clears the queue on its own after the edit lands.
 */
@Entity(tableName = "sync_requests")
data class SyncRequest(
    /** Globally unique id of the *proposal* — the record's uuid goes in [targetUuid]. */
    @PrimaryKey val uuid: String,
    /** Catalog kind being edited — one of [SyncKinds]. */
    val kind: String,
    /** Uuid of the record to change. */
    val targetUuid: String,
    /** The proposed values as a JSON object, verbatim from the rev. */
    val fieldsJson: String,
    val at: Long,
    /** Seq of the rev that carried this request; 0 while unpushed. */
    val seq: Long,
    val deviceId: String,
    val locationId: String,
    val note: String = "",
    /** 0 = still waiting on main. Kept as an int to match the other sync flags. */
    val resolved: Int = 0,
    /** 1 while this proposal has not been committed to the hub (docs/SYNC.md §6.11). */
    val dirty: Int = 0,
)

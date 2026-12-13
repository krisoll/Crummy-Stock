package com.example.stockapplication.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/** The two roles a location can have (docs/SYNC.md §1). Stored as text on [SyncLocation]. */
const val SyncRoleMain = "main"
const val SyncRoleSub = "sub"

/**
 * One of the shop's locations as the hub knows it, mirrored from `hub.json` (docs/SYNC.md §4.1).
 *
 * The registry is append/update-only on the hub and read-only here: main needs a per-location name
 * for its stock columns, and joining a hub must show the locations that already exist before the
 * user decides which one this device belongs to. [payloadJson] keeps the hub's own object so a
 * field newer than this build survives a round trip instead of being lost on the next pull.
 */
@Entity(tableName = "sync_locations")
data class SyncLocation(
    @PrimaryKey val locationId: String,
    val name: String,
    /** "main" or "sub" — [SyncRoleMain] / [SyncRoleSub]. */
    val role: String,
    val deviceId: String = "",
    val lastSeenAt: Long = 0L,
    val note: String = "",
    val payloadJson: String = "",
)

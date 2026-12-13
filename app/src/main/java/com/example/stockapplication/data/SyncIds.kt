package com.example.stockapplication.data

import java.util.UUID

/**
 * Identity minting for sync. The shapes are fixed by docs/SYNC.md §2 and the desktop app mints the
 * same ones, so they live here rather than being inlined wherever a new id is needed: `dev-` plus
 * 12 lowercase hex, `loc-` plus 8, `hub-` plus 8, and plain RFC 4122 v4 uuids for records.
 */
object SyncIds {

    /** Stable id of this installation. Created once, kept forever, never backed up (§10). */
    fun deviceId(): String = prefixed("dev-", 12)

    /** Stable id of the location this device belongs to. */
    fun locationId(): String = prefixed("loc-", 8)

    /** Id of the hub, written by the first device to bootstrap it. */
    fun hubId(): String = prefixed("hub-", 8)

    /**
     * Global identity of one synced record — lowercase, no braces (§2). The only id allowed to
     * cross a sync boundary; the integer primary keys stay device-local and collide by design.
     */
    fun recordUuid(): String = UUID.randomUUID().toString()

    private fun prefixed(prefix: String, hexChars: Int): String =
        prefix + buildString {
            while (length < hexChars) {
                append(UUID.randomUUID().toString().replace("-", ""))
            }
        }.take(hexChars)
}

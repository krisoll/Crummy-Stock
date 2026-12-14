package com.example.stockapplication.data.sync

/** The user-facing choice when a device with existing stock joins a shared pool. */
data class SyncPoolJoin(
    val hubPoolId: String,
    val localEventCount: Int,
)

/**
 * Raised instead of silently doubling a shared pool when a device already has a movement ledger.
 *
 * The Sync screen catches this, asks whether the local stock should be added to the hub or
 * replaced by it, then retries the same sync.
 */
class SharedPoolJoinRequiredException(
    val hubPoolId: String,
    val localEventCount: Int,
) : IllegalStateException("This device needs to choose how its local stock joins the shared pool.")

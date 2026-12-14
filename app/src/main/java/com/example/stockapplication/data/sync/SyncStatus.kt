package com.example.stockapplication.data.sync

/** How long a successful sync is treated as fresh before the UI asks for another check. */
const val SYNC_FRESH_MILLIS: Long = 24L * 60L * 60L * 1000L

/**
 * The colour-coded state shown on the Sync screen and in Config.
 *
 * This is deliberately derived only from local facts: there is no background connection, so the
 * app cannot know that the hub changed without syncing. "Up to date" therefore means "the last
 * successful sync is fresh and nothing local is waiting"; an old success becomes
 * [STALE] so the badge never claims freshness it cannot prove.
 */
enum class SyncHealth {
    UP_TO_DATE,
    PENDING,
    STALE,
    SYNCING,
    ERROR,
    NEVER_SYNCED,
    SETUP,
    OFF,
}

data class SyncStatus(
    val health: SyncHealth,
    /** Local rows and queue entries that still need a push. */
    val pendingChanges: Int,
    val lastSyncAt: Long,
)

/**
 * Resolves the badge from the same facts the Sync panel already has.
 *
 * Priority matters: an in-flight sync outranks an old error, a failure outranks pending work
 * (otherwise the reason it is pending gets hidden), and a disabled or unconfigured hub outranks
 * "never synced".
 */
fun syncStatusOf(
    enabled: Boolean,
    hasHub: Boolean,
    busy: Boolean,
    error: String,
    lastSyncAt: Long,
    pendingChanges: Int,
    now: Long = System.currentTimeMillis(),
): SyncStatus {
    val health = when {
        busy -> SyncHealth.SYNCING
        error.isNotBlank() -> SyncHealth.ERROR
        !enabled -> SyncHealth.OFF
        !hasHub -> SyncHealth.SETUP
        lastSyncAt <= 0L -> SyncHealth.NEVER_SYNCED
        pendingChanges > 0 -> SyncHealth.PENDING
        now - lastSyncAt > SYNC_FRESH_MILLIS -> SyncHealth.STALE
        else -> SyncHealth.UP_TO_DATE
    }
    return SyncStatus(health = health, pendingChanges = pendingChanges, lastSyncAt = lastSyncAt)
}

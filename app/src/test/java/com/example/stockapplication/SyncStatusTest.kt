package com.example.stockapplication

import com.example.stockapplication.data.sync.SYNC_FRESH_MILLIS
import com.example.stockapplication.data.sync.SyncHealth
import com.example.stockapplication.data.sync.syncStatusOf
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The colour badge is a promise about freshness, so its precedence is pinned here rather than
 * left to whichever condition happens to be written first in the composable.
 */
class SyncStatusTest {

    private val now = 10L * SYNC_FRESH_MILLIS

    private fun status(
        enabled: Boolean = true,
        hasHub: Boolean = true,
        busy: Boolean = false,
        error: String = "",
        lastSyncAt: Long = now - 1_000L,
        pendingChanges: Int = 0,
    ) = syncStatusOf(
        enabled = enabled,
        hasHub = hasHub,
        busy = busy,
        error = error,
        lastSyncAt = lastSyncAt,
        pendingChanges = pendingChanges,
        now = now,
    )

    @Test
    fun `a fresh successful sync is up to date`() {
        val result = status()
        assertEquals(SyncHealth.UP_TO_DATE, result.health)
        assertEquals(0, result.pendingChanges)
    }

    @Test
    fun `pending local work is shown before freshness`() {
        val result = status(pendingChanges = 3)
        assertEquals(SyncHealth.PENDING, result.health)
        assertEquals(3, result.pendingChanges)
    }

    @Test
    fun `a success older than a day asks for another check`() {
        val result = status(lastSyncAt = now - SYNC_FRESH_MILLIS - 1L)
        assertEquals(SyncHealth.STALE, result.health)
    }

    @Test
    fun `exactly one day old is still fresh`() {
        val result = status(lastSyncAt = now - SYNC_FRESH_MILLIS)
        assertEquals(SyncHealth.UP_TO_DATE, result.health)
    }

    @Test
    fun `busy outranks an old error and pending work`() {
        val result = status(busy = true, error = "offline", pendingChanges = 2)
        assertEquals(SyncHealth.SYNCING, result.health)
    }

    @Test
    fun `a failure is shown instead of pending work`() {
        val result = status(error = "offline", pendingChanges = 2)
        assertEquals(SyncHealth.ERROR, result.health)
    }

    @Test
    fun `disabled sync is off even with an old timestamp`() {
        val result = status(enabled = false, lastSyncAt = now - 3L * SYNC_FRESH_MILLIS)
        assertEquals(SyncHealth.OFF, result.health)
    }

    @Test
    fun `enabled without a hub asks for setup`() {
        val result = status(hasHub = false)
        assertEquals(SyncHealth.SETUP, result.health)
    }

    @Test
    fun `a device that has never synced is not called stale`() {
        val result = status(lastSyncAt = 0L)
        assertEquals(SyncHealth.NEVER_SYNCED, result.health)
    }
}

package com.example.stockapplication.data.sync

import android.content.Context
import com.example.stockapplication.data.StockDao
import com.example.stockapplication.data.StockPool

/** The user-facing choice when a device with existing stock joins a shared pool. */
data class SyncPoolJoin(
    val hubPoolId: String,
    val localEventCount: Int,
)

/**
 * Applies the Add or Replace choice exactly once.
 *
 * Both choices settle this device's old local counts, so the legacy baseline seeding is disabled
 * afterwards. Without that, Replace would clear the events and then the very next pull would seed
 * the still-visible product quantities as a new migration delta, doubling the hub's stock.
 */
internal object SharedPoolJoinResolver {
    suspend fun resolve(
        context: Context,
        dao: StockDao,
        join: SyncPoolJoin,
        addLocalStock: Boolean,
    ) {
        if (addLocalStock) {
            dao.addLocalStockToSharedPool(join.hubPoolId)
        } else {
            dao.clearStockEvents()
        }
        StockPool.markSeedDisabled(context)
        StockPool.adopt(context, join.hubPoolId)
        StockPool.markJoined(context, join.hubPoolId)
    }
}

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

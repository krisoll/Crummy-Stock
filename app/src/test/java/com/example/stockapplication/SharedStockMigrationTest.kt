package com.example.stockapplication

import com.example.stockapplication.data.StockEvent
import com.example.stockapplication.data.StockEventKind
import com.example.stockapplication.data.sync.SharedStockMigration
import com.example.stockapplication.data.sync.StockLedger
import com.example.stockapplication.data.sync.SyncEngine
import com.example.stockapplication.data.sync.syncObjectOf
import org.junit.Assert.assertEquals
import org.junit.Test

class SharedStockMigrationTest {

    @Test
    fun `main's live count replaces its stale hub row while branches are summed`() {
        val hub = SyncEngine.emptyState()
        SyncEngine.list(hub, "stock").add(stock("prod-1", "loc-main", 5))
        SyncEngine.list(hub, "stock").add(stock("prod-1", "loc-branch", 3))
        SyncEngine.list(hub, "stock").add(stock("prod-2", "loc-branch", 2))

        val local = SyncEngine.emptyState()
        SyncEngine.list(local, "stock").add(stock("prod-1", "loc-main", 4))

        val sums = SharedStockMigration.openingBalances(hub, local, "loc-main")
        assertEquals(7, sums["prod-1"])
        assertEquals(2, sums["prod-2"])
    }

    @Test
    fun `a missing local row leaves the hub row in place`() {
        val hub = SyncEngine.emptyState()
        SyncEngine.list(hub, "stock").add(stock("prod-1", "loc-main", 5))
        SyncEngine.list(hub, "stock").add(stock("prod-1", "loc-branch", 3))
        val sums = SharedStockMigration.openingBalances(hub, SyncEngine.emptyState(), "loc-main")
        assertEquals(8, sums["prod-1"])
    }

    @Test
    fun `pool ids are stable for a hub`() {
        assertEquals("pool-abcdef12", SharedStockMigration.poolIdFor("abcdef12-3456"))
        assertEquals("pool-shared", SharedStockMigration.poolIdFor(""))
    }

    @Test
    fun `a branch adds only its drift from the row main summed`() {
        val hub = SyncEngine.emptyState()
        SyncEngine.list(hub, "stock").add(stock("prod-1", "loc-branch", 3))
        SyncEngine.list(hub, "stock").add(stock("prod-2", "loc-branch", 2))

        val local = SyncEngine.emptyState()
        SyncEngine.list(local, "stock").add(stock("prod-1", "loc-branch", 4))
        SyncEngine.list(local, "stock").add(stock("prod-2", "loc-branch", 2))

        val deltas = SharedStockMigration.branchAdjustments(hub, local, "loc-branch")
        assertEquals(mapOf("prod-1" to 1), deltas)
    }

    @Test
    fun `a branch row the hub never saw is added in full`() {
        val local = SyncEngine.emptyState()
        SyncEngine.list(local, "stock").add(stock("prod-9", "loc-branch", 6))

        val deltas = SharedStockMigration.branchAdjustments(
            SyncEngine.emptyState(), local, "loc-branch"
        )
        assertEquals(mapOf("prod-9" to 6), deltas)
    }

    @Test
    fun `two devices migrating end with the sum of their live counts`() {
        /* v2 hub: Main last published 5, the branch last published 3. */
        val hub = SyncEngine.emptyState()
        SyncEngine.list(hub, "stock").add(stock("prod-1", "loc-main", 5))
        SyncEngine.list(hub, "stock").add(stock("prod-1", "loc-branch", 3))

        /* Main has sold one since (live 4); the branch has received one (live 4). */
        val mainLocal = SyncEngine.emptyState()
        SyncEngine.list(mainLocal, "stock").add(stock("prod-1", "loc-main", 4))
        val branchLocal = SyncEngine.emptyState()
        SyncEngine.list(branchLocal, "stock").add(stock("prod-1", "loc-branch", 4))

        val opening = SharedStockMigration.openingBalances(hub, mainLocal, "loc-main")
        val drift = SharedStockMigration.branchAdjustments(hub, branchLocal, "loc-branch")
        assertEquals(mapOf("prod-1" to 7), opening)
        assertEquals(mapOf("prod-1" to 1), drift)

        val events = opening.map { (product, quantity) ->
            event("evt-main", product, quantity, reason = "migration")
        } + drift.map { (product, quantity) ->
            event("evt-branch", product, quantity, reason = "migration")
        }
        assertEquals(8, StockLedger.materialize(0, events).quantity)
    }

    private fun event(
        uuid: String,
        product: String,
        delta: Int,
        reason: String,
    ) = StockEvent(
        uuid = uuid,
        productUuid = product,
        poolId = "pool-abcdef12",
        delta = delta,
        reason = reason,
        kind = StockEventKind.DELTA,
        at = 1L,
    )

    private fun stock(product: String, location: String, quantity: Int) = syncObjectOf(
        "productUuid" to product,
        "locationId" to location,
        "quantity" to quantity.toLong(),
        "at" to 1L,
        "seq" to 1L,
        "reason" to "",
        "dirty" to 0L,
    )
}

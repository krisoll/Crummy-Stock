package com.example.stockapplication

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.stockapplication.data.StockDao
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.StockEvent
import com.example.stockapplication.data.StockEventKind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StockEventDaoTest {

    private lateinit var db: StockDatabase
    private lateinit var dao: StockDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, StockDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.stockDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `stock events persist, dedupe by uuid and drive the pending badge`() = runBlocking {
        assertEquals(0, dao.countPendingChanges())

        val event = StockEvent(
            uuid = "evt-1",
            productUuid = "prod-1",
            poolId = "pool-1",
            delta = -2,
            reason = "sale",
            sourceUuid = "order-1",
            at = 10L,
        )
        dao.upsertStockEvent(event)
        assertEquals(1, dao.countPendingChanges())
        assertTrue(dao.getDirtyStockEvents().single().uuid == "evt-1")

        dao.clearStockEventsDirty(listOf("evt-1"), seq = 7L)
        val stored = dao.findStockEvent("evt-1")!!
        assertEquals(7L, stored.seq)
        assertEquals(0, stored.dirty)
        assertEquals(0, dao.countPendingChanges())

        // A retry of the same event must replace, not duplicate, the ledger row.
        dao.upsertStockEvent(stored.copy(delta = -3, dirty = 1))
        assertEquals(1, dao.snapshotStockEvents().size)
        assertEquals(-3, dao.snapshotStockEvents().single().delta)
    }

    @Test
    fun `a stocktake can be marked as conflicted without changing its delta`() = runBlocking {
        val count = StockEvent(
            uuid = "count-1",
            productUuid = "prod-1",
            poolId = "pool-1",
            delta = 5,
            kind = StockEventKind.STOCKTAKE,
            baseSeq = 3L,
            baseAt = 100L,
        )
        dao.upsertStockEvent(count)
        dao.setStockEventConflicted("count-1", 1)
        val stored = dao.findStockEvent("count-1")!!
        assertEquals(1, stored.conflicted)
        assertEquals(5, stored.delta)
        assertFalse(stored.dirty == 0)
    }
}

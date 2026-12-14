package com.example.stockapplication

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.stockapplication.data.AppSettings
import com.example.stockapplication.data.JsonImport
import com.example.stockapplication.data.Product
import com.example.stockapplication.data.Sale
import com.example.stockapplication.data.SaleResult
import com.example.stockapplication.data.toJson
import com.example.stockapplication.data.StockDao
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.StockEventKind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StockEventCaptureTest {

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
    fun `a new product gets an opening event and every movement appends one`() = runBlocking {
        val id = dao.insertProduct(
            Product(barcode = "B1", name = "Water", quantity = 5, uuid = "prod-1")
        )
        assertEquals(5, dao.findById(id)!!.quantity)
        assertEquals(1, dao.snapshotStockEvents().size)
        assertEquals(5, dao.snapshotStockEvents().single().delta)

        dao.restock(id, 2)
        assertEquals(7, dao.findById(id)!!.quantity)
        assertEquals(2, dao.snapshotStockEvents().size)
        assertEquals("restock", dao.snapshotStockEvents().last().reason)

        val sale = dao.completeSale(
            Sale(
                productId = id,
                productName = "Water",
                barcode = "B1",
                quantity = 3,
                unitPriceCents = 100,
                soldAt = 20L,
                uuid = "sale-1",
            )
        )
        assertEquals(4, dao.findById(id)!!.quantity)
        assertEquals(3, dao.snapshotStockEvents().size)
        assertEquals(-3, dao.snapshotStockEvents().last().delta)
        assertEquals("sale", dao.snapshotStockEvents().last().reason)
    }

    @Test
    fun `an old transfer adds one ledger event and keeps the count`() = runBlocking {
        val id = dao.insertProduct(
            Product(barcode = "B1", name = "Water", quantity = 2, uuid = "prod-1")
        )
        assertTrue(
            dao.appendSharedStockDelta(
                productUuid = "prod-1",
                delta = 3,
                reason = "transfer-in",
                sourceUuid = "req-1",
            )
        )
        assertEquals(5, dao.findById(id)!!.quantity)
        val events = dao.snapshotStockEvents()
        assertEquals(2, events.size)
        val opening = events.single { it.reason == "opening" }
        val transfer = events.single { it.reason == "transfer-in" }
        assertEquals(2, opening.delta)
        assertEquals(3, transfer.delta)
    }

    @Test
    fun `a quantity edit is a stocktake with the old revision as its base`() = runBlocking {
        val id = dao.insertProduct(
            Product(barcode = "B1", name = "Water", quantity = 5, uuid = "prod-1")
        )
        val current = dao.findById(id)!!
        dao.updateProduct(current.copy(quantity = 8))

        val count = dao.snapshotStockEvents().last()
        assertEquals(StockEventKind.STOCKTAKE, count.kind)
        assertEquals(3, count.delta)
        assertEquals(current.stockSeq, count.baseSeq)
        assertEquals(0L, count.seq)
    }

    @Test
    fun `legacy quantities get one opening event and are not duplicated`() = runBlocking {
        dao.insertProductRecord(
            Product(barcode = "B1", name = "Legacy", quantity = 9, uuid = "prod-legacy")
        )
        assertEquals(0, dao.snapshotStockEvents().size)

        dao.ensureOpeningStockEvents(now = 50L)
        dao.ensureOpeningStockEvents(now = 60L)

        val event = dao.snapshotStockEvents().single()
        assertEquals("opening", event.reason)
        assertEquals(9, event.delta)
        assertEquals(50L, event.at)
    }

    @Test
    fun `deleting a legacy product with no events still nets to zero`() = runBlocking {
        dao.insertProductRecord(
            Product(barcode = "B1", name = "Legacy", quantity = 5, uuid = "prod-legacy")
        )
        val product = dao.snapshotProducts().single()
        dao.deleteProduct(product)
        assertEquals(0, dao.snapshotStockEvents().sumOf { it.delta })
    }

    @Test
    fun `an allowed oversell goes negative and records the full sale delta`() = runBlocking {
        val id = dao.insertProduct(
            Product(barcode = "B1", name = "Water", quantity = 1, uuid = "prod-1")
        )
        val result = dao.completeSale(
            Sale(
                productId = id,
                productName = "Water",
                barcode = "B1",
                quantity = 2,
                unitPriceCents = 100,
                soldAt = 20L,
                uuid = "sale-over",
            ),
            allowNegative = true,
        )
        assertTrue(result is SaleResult.Success)
        assertEquals(-1, dao.findById(id)!!.quantity)
        assertEquals(-2, dao.snapshotStockEvents().last().delta)
    }

    @Test
    fun `the stock ledger survives a JSON backup round trip`() = runBlocking {
        dao.insertProduct(
            Product(barcode = "B1", name = "Water", quantity = 5, uuid = "prod-1")
        )
        val json = dao.snapshot(AppSettings(), appVersionName = "test").toJson()
        val back = JsonImport.readBackup(json)
        assertEquals(1, back.stockEvents.size)
        assertEquals(5, back.stockEvents.single().delta)
        assertEquals("prod-1", back.stockEvents.single().productUuid)
    }

    @Test
    fun `migration replaces old events with one opening balance per product`() = runBlocking {
        dao.insertProductRecord(Product(barcode = "B1", name = "One", quantity = 5, uuid = "prod-1"))
        dao.insertProductRecord(Product(barcode = "B2", name = "Two", quantity = 3, uuid = "prod-2"))
        dao.ensureOpeningStockEvents(now = 1L)
        assertEquals(2, dao.snapshotStockEvents().size)

        dao.replaceStockEventsWithOpeningBalances(
            quantities = mapOf("prod-1" to 7, "prod-2" to 0, "prod-3" to -2),
            poolId = "pool-1",
            now = 10L,
        )

        val events = dao.snapshotStockEvents()
        assertEquals(2, events.size)
        assertEquals(setOf(7, -2), events.map { it.delta }.toSet())
        assertTrue(events.all { it.poolId == "pool-1" && it.reason == "migration" && it.dirty == 1 })
    }

    @Test
    fun `deleting a product clears its count in the ledger`() = runBlocking {
        val id = dao.insertProduct(
            Product(barcode = "B1", name = "Water", quantity = 5, uuid = "prod-1")
        )
        dao.deleteProduct(dao.findById(id)!!)
        assertEquals(-5, dao.snapshotStockEvents().last().delta)
        assertEquals("delete", dao.snapshotStockEvents().last().reason)
    }
}

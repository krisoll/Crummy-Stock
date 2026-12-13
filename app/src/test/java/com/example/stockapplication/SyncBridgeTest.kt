package com.example.stockapplication

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.example.stockapplication.data.Category
import com.example.stockapplication.data.Product
import com.example.stockapplication.data.ProductTag
import com.example.stockapplication.data.StockDao
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.Tag
import com.example.stockapplication.data.sync.SyncBridge
import com.example.stockapplication.data.sync.SyncConfig
import com.example.stockapplication.data.sync.SyncEngine
import com.example.stockapplication.data.sync.SyncObject
import com.example.stockapplication.data.sync.syncArray
import com.example.stockapplication.data.sync.syncNum
import com.example.stockapplication.data.sync.syncObjectOf
import com.example.stockapplication.data.sync.syncStr
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Room bridge, exercised against a real (in-memory) database.
 *
 * [SyncVectorTest] proves both engines agree on the wire format; this proves Android's projection
 * onto that format does not quietly drop the things the engine cannot see: the integer ids behind
 * uuids, the stock/catalogue split, and the fact that applying a merge must never look like a
 * local edit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncBridgeTest {

    private lateinit var db: StockDatabase
    private lateinit var dao: StockDao
    private lateinit var bridge: SyncBridge
    private val config = SyncConfig(
        enabled = true,
        deviceId = "dev-aaaaaaaaaaaa",
        locationId = "loc-11111111",
        locationName = "Test",
        deviceName = "Test phone",
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, StockDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.stockDao()
        bridge = SyncBridge(context, dao)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `localState projects links, stock split and a never-published count`() = runBlocking {
        val categoryId = dao.insertCategoryRecord(Category(name = "Drinks", uuid = "cat-1"))
        val tagId = dao.insertTagRecord(Tag(name = "cold", uuid = "tag-1"))
        val productId = dao.insertProductRecord(
            Product(
                barcode = "B1",
                name = "Water",
                priceCents = 100,
                quantity = 7,
                categoryId = categoryId,
                uuid = "prod-1",
                at = 1000, dirty = 1,
                stockSeq = 0, stockAt = 0, stockDirty = 0,
            )
        )
        dao.insertProductTag(ProductTag(productId, tagId))

        val state = bridge.localState(config)

        val product = state.catalogRow("products", "prod-1")
        assertNotNull(product)
        assertEquals("cat-1", product!!["categoryUuid"].syncStr())
        assertEquals(100L, product["priceCents"].syncNum())
        // The integer id must never leak onto the wire.
        assertFalse(product.containsKey("id"))
        assertFalse(product.containsKey("categoryId"))

        val link = state.catalogRow("productTags", "prod-1|tag-1")
        assertNotNull(link)
        assertEquals("prod-1", link!!["productUuid"].syncStr())

        val stock = SyncEngine.list(state, "stock")
            .map { it as SyncObject }
            .single { it["productUuid"].syncStr() == "prod-1" }
        assertEquals(config.locationId, stock["locationId"].syncStr())
        assertEquals(7L, stock["quantity"].syncNum())
        // Never published: stockSeq is 0, so the count has to travel even without an edit flag.
        assertEquals(1L, stock["dirty"].syncNum())
    }

    @Test
    fun `applyState maps uuid links back to local ids without dirtying the row`() = runBlocking {
        val categoryId = dao.insertCategoryRecord(Category(name = "Water", uuid = "cat-hub"))
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "categories").add(
            syncObjectOf("uuid" to "cat-hub", "at" to 5L, "dirty" to 0L, "name" to "Water")
        )
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-hub", "at" to 6L, "dirty" to 0L,
                "name" to "Still water", "barcode" to "W-1", "priceCents" to 250L,
                "categoryUuid" to "cat-hub", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "stock").add(
            syncObjectOf(
                "productUuid" to "prod-hub", "locationId" to config.locationId,
                "quantity" to 4L, "at" to 6L, "seq" to 9L, "reason" to "", "dirty" to 0L,
            )
        )

        db.withTransaction { bridge.applyState(state, config) }

        val product = dao.snapshotProducts().single { it.uuid == "prod-hub" }
        assertEquals("Still water", product.name)
        assertEquals(categoryId, product.categoryId)
        assertEquals(4, product.quantity)
        assertEquals(9L, product.stockSeq)
        // A merge is not an edit: the row must not go back out on the next push.
        assertEquals(0, product.dirty)
        assertEquals(0, product.stockDirty)

        // A second apply changes nothing (idempotent), which is what makes a retried sync safe.
        val before = dao.snapshotProducts().single { it.uuid == "prod-hub" }
        db.withTransaction { bridge.applyState(state, config) }
        assertEquals(before, dao.snapshotProducts().single { it.uuid == "prod-hub" })
    }

    @Test
    fun `stock can be queued as a transfer without touching the catalogue flag`() = runBlocking {
        val productId = dao.insertProductRecord(
            Product(
                barcode = "B2", name = "Cola", priceCents = 150, quantity = 10,
                uuid = "prod-cola", at = 1, dirty = 0, stockSeq = 4, stockAt = 1, stockDirty = 0,
            )
        )
        val product = dao.findById(productId)!!
        dao.updateProductRecord(product.copy(quantity = 8, stockAt = 2, stockDirty = 1))

        val after = dao.findById(productId)!!
        assertEquals(8, after.quantity)
        assertEquals(1, after.stockDirty)
        assertEquals(0, after.dirty)
        assertTrue(after.uuid.isNotBlank())
    }
}

private fun SyncObject.catalogRow(key: String, uuid: String): SyncObject? =
    (this["catalog"] as? SyncObject)
        ?.let { it[key] as? com.example.stockapplication.data.sync.SyncArray }
        ?.mapNotNull { it as? SyncObject }
        ?.firstOrNull { it["uuid"].syncStr() == uuid }

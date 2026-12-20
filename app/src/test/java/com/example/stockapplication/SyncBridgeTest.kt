package com.example.stockapplication

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.example.stockapplication.data.Category
import com.example.stockapplication.data.PaymentMethod
import com.example.stockapplication.data.Product
import com.example.stockapplication.data.ProductTag
import com.example.stockapplication.data.Promo
import com.example.stockapplication.data.PromoKind
import com.example.stockapplication.data.Sale
import com.example.stockapplication.data.SaleOrder
import com.example.stockapplication.data.StockDao
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.StockEvent
import com.example.stockapplication.data.SyncRequest
import com.example.stockapplication.data.SyncTombstone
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
    fun `applyState rebuilds quantity from stock events exactly once`() = runBlocking {
        val productId = dao.insertProductRecord(
            Product(
                barcode = "B1", name = "Pool product", quantity = 0,
                uuid = "prod-pool", dirty = 0, stockDirty = 0,
            )
        )
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-pool", "at" to 10L, "dirty" to 0L,
                "name" to "Pool product", "barcode" to "B1", "priceCents" to 100L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )
        state["stockEvents"] = syncArray()
        val events = SyncEngine.list(state, "stockEvents")
        events.add(
            syncObjectOf(
                "uuid" to "evt-opening", "productUuid" to "prod-pool", "poolId" to "pool-1",
                "delta" to 5L, "kind" to "delta", "at" to 1L, "seq" to 1L,
                "dirty" to 0L, "conflicted" to 0L,
            )
        )
        events.add(
            syncObjectOf(
                "uuid" to "evt-sale", "productUuid" to "prod-pool", "poolId" to "pool-1",
                "delta" to -1L, "kind" to "delta", "at" to 2L, "seq" to 2L,
                "dirty" to 0L, "conflicted" to 0L,
            )
        )

        db.withTransaction { bridge.applyState(state, config) }

        assertEquals(4, dao.findById(productId)!!.quantity)
        assertEquals(2, dao.snapshotStockEvents().size)

        db.withTransaction { bridge.applyState(state, config) }

        assertEquals(4, dao.findById(productId)!!.quantity)
        assertEquals(2, dao.snapshotStockEvents().size)
    }

    @Test
    fun `a new device starts with the shared quantity from events`() = runBlocking {
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-hub", "at" to 10L, "dirty" to 0L,
                "name" to "Hub product", "barcode" to "B1", "priceCents" to 100L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )
        state["stockEvents"] = syncArray()
        val events = SyncEngine.list(state, "stockEvents")
        events.add(
            syncObjectOf(
                "uuid" to "evt-opening", "productUuid" to "prod-hub", "poolId" to "pool-1",
                "delta" to 5L, "kind" to "delta", "at" to 1L, "seq" to 1L,
                "dirty" to 0L, "conflicted" to 0L,
            )
        )
        events.add(
            syncObjectOf(
                "uuid" to "evt-sale", "productUuid" to "prod-hub", "poolId" to "pool-1",
                "delta" to -1L, "kind" to "delta", "at" to 2L, "seq" to 2L,
                "dirty" to 0L, "conflicted" to 0L,
            )
        )

        db.withTransaction { bridge.applyState(state, config) }

        assertEquals(4, dao.snapshotProducts().single { it.uuid == "prod-hub" }.quantity)
        assertEquals(2, dao.snapshotStockEvents().size)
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

    @Test
    fun `applyState adopts a local category with the same name instead of failing`() = runBlocking {
        val localCategoryId = dao.insertCategoryRecord(Category(name = "Drinks", uuid = "cat-local"))
        val productId = dao.insertProductRecord(
            Product(
                barcode = "B1", name = "Water", quantity = 3,
                categoryId = localCategoryId, uuid = "prod-1",
            )
        )
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "categories").add(
            syncObjectOf("uuid" to "cat-local", "at" to 1L, "dirty" to 0L, "name" to "Drinks")
        )
        SyncEngine.list(state, "categories").add(
            syncObjectOf("uuid" to "cat-hub", "at" to 10L, "dirty" to 0L, "name" to "Drinks")
        )
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-1", "at" to 10L, "dirty" to 0L,
                "name" to "Water", "barcode" to "B1", "priceCents" to 100L,
                "categoryUuid" to "cat-hub", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "stock").add(
            syncObjectOf(
                "productUuid" to "prod-1", "locationId" to config.locationId,
                "quantity" to 7L, "at" to 10L, "seq" to 1L, "reason" to "", "dirty" to 0L,
            )
        )
        val hubState = SyncEngine.emptyState()
        SyncEngine.list(hubState, "categories").add(
            syncObjectOf("uuid" to "cat-hub", "at" to 10L, "dirty" to 0L, "name" to "Drinks")
        )
        SyncEngine.list(hubState, "products").add(
            syncObjectOf(
                "uuid" to "prod-1", "at" to 10L, "dirty" to 0L,
                "name" to "Water", "barcode" to "B1", "priceCents" to 100L,
                "categoryUuid" to "cat-hub", "imageHash" to "",
            )
        )

        db.withTransaction { bridge.applyState(state, config, hubState) }

        val category = dao.snapshotCategories().single()
        assertEquals("cat-hub", category.uuid)
        val product = dao.findById(productId)!!
        assertEquals(category.id, product.categoryId)
        assertEquals(7, product.quantity)
    }

    @Test
    fun `applyState merges duplicate hub names and barcodes into aliases`() = runBlocking {
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "categories").add(
            syncObjectOf("uuid" to "cat-a", "at" to 10L, "dirty" to 0L, "name" to "Drinks")
        )
        SyncEngine.list(state, "categories").add(
            syncObjectOf("uuid" to "cat-b", "at" to 11L, "dirty" to 0L, "name" to "Drinks")
        )
        SyncEngine.list(state, "tags").add(
            syncObjectOf("uuid" to "tag-a", "at" to 10L, "dirty" to 0L, "name" to "cold")
        )
        SyncEngine.list(state, "tags").add(
            syncObjectOf("uuid" to "tag-b", "at" to 11L, "dirty" to 0L, "name" to "cold")
        )
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-a", "at" to 10L, "dirty" to 0L,
                "name" to "Water A", "barcode" to "B1", "priceCents" to 100L,
                "categoryUuid" to "cat-a", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-b", "at" to 11L, "dirty" to 0L,
                "name" to "Water B", "barcode" to "B2", "priceCents" to 200L,
                "categoryUuid" to "cat-b", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "productTags").add(
            syncObjectOf("uuid" to "prod-a|tag-a", "at" to 0L, "dirty" to 0L, "productUuid" to "prod-a", "tagUuid" to "tag-a")
        )
        SyncEngine.list(state, "productTags").add(
            syncObjectOf("uuid" to "prod-b|tag-b", "at" to 0L, "dirty" to 0L, "productUuid" to "prod-b", "tagUuid" to "tag-b")
        )

        db.withTransaction { bridge.applyState(state, config) }

        val category = dao.snapshotCategories().single()
        val tag = dao.snapshotTags().single()
        val products = dao.snapshotProducts()
        assertEquals(2, products.size)
        assertTrue(products.all { it.categoryId == category.id })
        assertEquals(2, dao.snapshotProductTags().size)
        assertTrue(dao.snapshotProductTags().all { it.tagId == tag.id })
    }

    @Test
    fun `applyState gives a blank hub barcode one stable local value`() = runBlocking {
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-no-code", "at" to 10L, "dirty" to 0L,
                "name" to "Unlabelled", "barcode" to "", "priceCents" to 100L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )

        db.withTransaction { bridge.applyState(state, config) }
        val first = dao.snapshotProducts().single().barcode
        db.withTransaction { bridge.applyState(state, config) }
        val second = dao.snapshotProducts().single().barcode

        assertTrue(first.isNotBlank())
        assertEquals(first, second)
    }

    @Test
    fun `applyState keeps a local row when one hub duplicate already has its uuid`() = runBlocking {
        val localId = dao.insertCategoryRecord(Category(name = "Drinks", uuid = "cat-a"))
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "categories").add(
            syncObjectOf("uuid" to "cat-a", "at" to 10L, "dirty" to 0L, "name" to "Drinks")
        )
        SyncEngine.list(state, "categories").add(
            syncObjectOf("uuid" to "cat-b", "at" to 11L, "dirty" to 0L, "name" to "Drinks")
        )
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-a", "at" to 10L, "dirty" to 0L,
                "name" to "Water A", "barcode" to "B1", "priceCents" to 100L,
                "categoryUuid" to "cat-a", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-b", "at" to 11L, "dirty" to 0L,
                "name" to "Water B", "barcode" to "B2", "priceCents" to 200L,
                "categoryUuid" to "cat-b", "imageHash" to "",
            )
        )

        db.withTransaction { bridge.applyState(state, config, state) }

        val category = dao.snapshotCategories().single()
        assertEquals(localId, category.id)
        assertEquals("cat-a", category.uuid)
        assertTrue(dao.snapshotProducts().all { it.categoryId == localId })
    }

    @Test
    fun `applyState adopts a local product whose barcode the hub also uses`() = runBlocking {
        val localId = dao.insertProductRecord(
            Product(barcode = "B1", name = "Local water", quantity = 5, uuid = "prod-local")
        )
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-local", "at" to 1L, "dirty" to 0L,
                "name" to "Local water", "barcode" to "B1", "priceCents" to 100L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-hub", "at" to 10L, "dirty" to 0L,
                "name" to "Hub water", "barcode" to "B1", "priceCents" to 300L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "stock").add(
            syncObjectOf(
                "productUuid" to "prod-hub", "locationId" to config.locationId,
                "quantity" to 9L, "at" to 10L, "seq" to 1L, "reason" to "", "dirty" to 0L,
            )
        )
        val hubState = SyncEngine.emptyState()
        SyncEngine.list(hubState, "products").add(
            syncObjectOf(
                "uuid" to "prod-hub", "at" to 10L, "dirty" to 0L,
                "name" to "Hub water", "barcode" to "B1", "priceCents" to 300L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )

        db.withTransaction { bridge.applyState(state, config, hubState) }

        val product = dao.snapshotProducts().single()
        assertEquals(localId, product.id)
        assertEquals("prod-hub", product.uuid)
        assertEquals("Hub water", product.name)
        assertEquals(9, product.quantity)
    }

    @Test
    fun `applyState swaps two category names without tripping the unique index`() = runBlocking {
        dao.insertCategoryRecord(Category(name = "Drinks", uuid = "cat-1"))
        dao.insertCategoryRecord(Category(name = "Food", uuid = "cat-2"))
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "categories").add(
            syncObjectOf("uuid" to "cat-1", "at" to 20L, "dirty" to 0L, "name" to "Food")
        )
        SyncEngine.list(state, "categories").add(
            syncObjectOf("uuid" to "cat-2", "at" to 21L, "dirty" to 0L, "name" to "Drinks")
        )

        db.withTransaction { bridge.applyState(state, config) }

        val byUuid = dao.snapshotCategories().associateBy { it.uuid }
        assertEquals("Food", byUuid.getValue("cat-1").name)
        assertEquals("Drinks", byUuid.getValue("cat-2").name)
    }

    @Test
    fun `applyState collapses duplicate hub barcodes and still applies their stock`() = runBlocking {
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-a", "at" to 10L, "dirty" to 0L,
                "name" to "Water", "barcode" to "B1", "priceCents" to 100L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-b", "at" to 11L, "dirty" to 0L,
                "name" to "Water duplicate", "barcode" to "B1", "priceCents" to 120L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "stock").add(
            syncObjectOf(
                "productUuid" to "prod-b", "locationId" to config.locationId,
                "quantity" to 4L, "at" to 11L, "seq" to 1L, "reason" to "", "dirty" to 0L,
            )
        )

        db.withTransaction { bridge.applyState(state, config) }

        val product = dao.snapshotProducts().single()
        assertEquals("prod-a", product.uuid)
        assertEquals("B1", product.barcode)
        assertEquals(4, product.quantity)
    }

    @Test
    fun `applyState collapses duplicate hub barcodes and combines their stock events`() = runBlocking {
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-a", "at" to 10L, "dirty" to 0L,
                "name" to "Water", "barcode" to "B1", "priceCents" to 100L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-b", "at" to 11L, "dirty" to 0L,
                "name" to "Water duplicate", "barcode" to "B1", "priceCents" to 120L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )
        listOf("prod-a" to 7L, "prod-b" to 3L).forEachIndexed { index, (product, delta) ->
            SyncEngine.list(state, "stockEvents").add(
                syncObjectOf(
                    "uuid" to "evt-$index", "productUuid" to product, "poolId" to "pool-1",
                    "delta" to delta, "reason" to "opening", "kind" to "delta",
                    "baseSeq" to 0L, "baseAt" to 0L, "deviceId" to "dev-a", "sourceUuid" to "",
                    "at" to 1L, "seq" to 1L, "dirty" to 0L, "conflicted" to 0L,
                )
            )
        }

        db.withTransaction { bridge.applyState(state, config) }

        val product = dao.snapshotProducts().single()
        assertEquals("prod-a", product.uuid)
        assertEquals("B1", product.barcode)
        assertEquals(10, product.quantity)
        assertTrue(dao.snapshotStockEvents().all { it.productUuid == "prod-a" })
    }

    @Test
    fun `applyState merges duplicate supplier material and recipe rows by their local keys`() = runBlocking {
        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "providers").add(
            syncObjectOf("uuid" to "prov-a", "at" to 10L, "dirty" to 0L, "name" to "Paper Co", "phone" to "", "address" to "", "notes" to "")
        )
        SyncEngine.list(state, "providers").add(
            syncObjectOf("uuid" to "prov-b", "at" to 11L, "dirty" to 0L, "name" to "Paper Co", "phone" to "", "address" to "", "notes" to "")
        )
        SyncEngine.list(state, "materials").add(
            syncObjectOf(
                "uuid" to "mat-a", "at" to 10L, "dirty" to 0L, "name" to "Ink",
                "unit" to "LITRE", "customUnit" to "", "stock" to 5L, "lowStockThreshold" to 1L, "notes" to "",
            )
        )
        SyncEngine.list(state, "materials").add(
            syncObjectOf(
                "uuid" to "mat-b", "at" to 11L, "dirty" to 0L, "name" to "Ink",
                "unit" to "LITRE", "customUnit" to "", "stock" to 7L, "lowStockThreshold" to 1L, "notes" to "",
            )
        )
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-1", "at" to 10L, "dirty" to 0L,
                "name" to "Standee", "barcode" to "B1", "priceCents" to 500L,
                "categoryUuid" to "", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "materialEntries").add(
            syncObjectOf(
                "uuid" to "entry-1", "at" to 10L, "dirty" to 0L, "entryId" to "E1",
                "providerUuid" to "prov-b", "providerName" to "Paper Co", "purchasedAt" to 10L,
                "reference" to "", "note" to "", "totalCents" to 100L, "lineCount" to 2L,
            )
        )
        SyncEngine.list(state, "materialEntryLines").add(
            syncObjectOf(
                "uuid" to "line-a", "at" to 10L, "dirty" to 0L, "entryUuid" to "entry-1",
                "materialUuid" to "mat-a", "materialName" to "Ink", "unit" to "LITRE",
                "customUnit" to "", "quantity" to 2L, "unitCostCents" to 50L,
            )
        )
        SyncEngine.list(state, "materialEntryLines").add(
            syncObjectOf(
                "uuid" to "line-b", "at" to 11L, "dirty" to 0L, "entryUuid" to "entry-1",
                "materialUuid" to "mat-b", "materialName" to "Ink", "unit" to "LITRE",
                "customUnit" to "", "quantity" to 3L, "unitCostCents" to 60L,
            )
        )
        SyncEngine.list(state, "productMaterials").add(
            syncObjectOf(
                "uuid" to "recipe-a", "at" to 10L, "dirty" to 0L, "productUuid" to "prod-1",
                "materialUuid" to "mat-a", "materialName" to "Ink", "unit" to "LITRE",
                "customUnit" to "", "quantityMilli" to 10L,
            )
        )
        SyncEngine.list(state, "productMaterials").add(
            syncObjectOf(
                "uuid" to "recipe-b", "at" to 11L, "dirty" to 0L, "productUuid" to "prod-1",
                "materialUuid" to "mat-b", "materialName" to "Ink", "unit" to "LITRE",
                "customUnit" to "", "quantityMilli" to 20L,
            )
        )

        db.withTransaction { bridge.applyState(state, config) }

        val provider = dao.snapshotProviders().single()
        val material = dao.snapshotMaterials().single()
        val entry = dao.snapshotMaterialEntries().single()
        assertEquals(provider.id, entry.providerId)
        assertEquals(1, dao.snapshotMaterialEntryLines().size)
        assertEquals(material.id, dao.snapshotMaterialEntryLines().single().materialId)
        assertEquals(1, dao.snapshotProductMaterials().size)
        assertEquals(material.id, dao.snapshotProductMaterials().single().materialId)
    }

    @Test
    fun `applyState prunes duplicate orders lines and promos hidden by the cleaned hub state`() = runBlocking {
        val productId = dao.insertProductRecord(
            Product(
                barcode = "B1", name = "Water", priceCents = 100, quantity = 3,
                uuid = "prod-1", at = 1L, dirty = 0, stockSeq = 1, stockAt = 1, stockDirty = 0,
            )
        )
        fun order(orderId: String, uuid: String) = SaleOrder(
            orderId = orderId, soldAt = 10L, paymentMethod = PaymentMethod.CASH,
            itemsSubtotalCents = 100, taxRateBasisPoints = 0, taxCents = 0,
            cardFeeRateBasisPoints = 0, cardFeeCents = 0, totalCents = 100, itemCount = 1,
            uuid = uuid, at = 1L, dirty = 0, locationId = config.locationId,
        )
        fun line(orderId: String, uuid: String) = Sale(
            productId = productId, productName = "Water", barcode = "B1", quantity = 1,
            unitPriceCents = 100, soldAt = 10L, orderId = orderId, uuid = uuid, at = 1L, dirty = 0,
        )
        dao.insertOrderRecord(order("ORD-1-2", "order-old"))
        dao.insertOrderRecord(order("ORD-1", "order-keep"))
        dao.insertSaleRecord(line("ORD-1-2", "line-old"))
        dao.insertSaleRecord(line("ORD-1", "line-keep"))
        dao.insertPromoRecord(Promo(name = "Promo", kind = PromoKind.CATEGORY, uuid = "promo-old", dirty = 0))
        dao.insertPromoRecord(Promo(name = "Promo", kind = PromoKind.CATEGORY, uuid = "promo-keep", dirty = 0))

        val state = SyncEngine.emptyState()
        SyncEngine.list(state, "products").add(
            syncObjectOf(
                "uuid" to "prod-1", "at" to 1L, "dirty" to 0L, "name" to "Water", "barcode" to "B1",
                "priceCents" to 100L, "categoryUuid" to "", "imageHash" to "",
            )
        )
        SyncEngine.list(state, "stock").add(
            syncObjectOf(
                "productUuid" to "prod-1", "locationId" to config.locationId, "quantity" to 3L,
                "at" to 1L, "seq" to 1L, "reason" to "", "dirty" to 0L,
            )
        )
        SyncEngine.list(state, "promos").add(
            syncObjectOf(
                "uuid" to "promo-keep", "at" to 1L, "seq" to 1L, "dirty" to 0L, "name" to "Promo",
                "kind" to "CATEGORY", "categoryUuid" to "", "productUuids" to syncArray(),
                "thresholdQuantity" to 1L, "discountType" to "FIXED", "discountPercentBasisPoints" to 0L,
                "discountFixedCents" to 100L, "enabled" to 1L, "startsAt" to null, "endsAt" to null,
            )
        )
        SyncEngine.list(state, "orders").add(
            syncObjectOf(
                "uuid" to "order-keep", "at" to 1L, "seq" to 1L, "dirty" to 0L, "orderId" to "ORD-1",
                "soldAt" to 10L, "paymentMethod" to "CASH", "itemsSubtotalCents" to 100L,
                "promoDiscountCents" to 0L, "promoName" to "", "taxRateBasisPoints" to 0L,
                "taxCents" to 0L, "cardFeeRateBasisPoints" to 0L, "cardFeeFixedCents" to 0L,
                "cardFeeCents" to 0L, "totalCents" to 100L, "itemCount" to 1L, "note" to "",
                "locationId" to config.locationId,
            )
        )
        SyncEngine.list(state, "lines").add(
            syncObjectOf(
                "uuid" to "line-keep", "at" to 1L, "seq" to 1L, "dirty" to 0L,
                "productUuid" to "prod-1", "orderUuid" to "order-keep", "productName" to "Water",
                "barcode" to "B1", "quantity" to 1L, "unitPriceCents" to 100L, "totalCents" to 100L,
                "soldAt" to 10L, "soldAtIso" to "",
            )
        )

        db.withTransaction { bridge.applyState(state, config) }

        assertEquals(listOf("order-keep"), dao.snapshotOrders().map { it.uuid })
        assertEquals(listOf("line-keep"), dao.snapshotSales().map { it.uuid })
        assertEquals(listOf("promo-keep"), dao.snapshotPromos().map { it.uuid })
    }

    @Test
    fun `reset clears synced shop tables and stock ledger`() = runBlocking {
        val productId = dao.insertProductRecord(
            Product(
                barcode = "B1", name = "Water", priceCents = 100, quantity = 3,
                uuid = "prod-1", at = 1L, dirty = 0, stockSeq = 1, stockAt = 1, stockDirty = 0,
            )
        )
        dao.insertOrderRecord(
            SaleOrder(
                orderId = "ORD-1", soldAt = 10L, paymentMethod = PaymentMethod.CASH,
                itemsSubtotalCents = 100, taxRateBasisPoints = 0, taxCents = 0,
                cardFeeRateBasisPoints = 0, cardFeeCents = 0, totalCents = 100, itemCount = 1,
                uuid = "order-1", at = 1L, dirty = 0, locationId = config.locationId,
            )
        )
        dao.insertSaleRecord(
            Sale(
                productId = productId, productName = "Water", barcode = "B1", quantity = 1,
                unitPriceCents = 100, soldAt = 10L, orderId = "ORD-1", uuid = "line-1", at = 1L, dirty = 0,
            )
        )
        dao.insertPromoRecord(Promo(name = "Promo", uuid = "promo-1", dirty = 0))
        dao.upsertStockEvents(
            listOf(
                StockEvent(
                    uuid = "evt-1", productUuid = "prod-1", poolId = "pool-1", delta = 3,
                    reason = "opening", deviceId = config.deviceId, at = 1L, dirty = 0,
                )
            )
        )
        dao.insertTombstone(SyncTombstone("product", "gone-1", 1L, 1L, "deleted", 0))
        dao.upsertRequests(
            listOf(
                SyncRequest(
                    uuid = "req-1", kind = "product", targetUuid = "prod-1", fieldsJson = "{}",
                    at = 1L, seq = 1L, deviceId = config.deviceId, locationId = config.locationId,
                )
            )
        )

        db.withTransaction { dao.clearLocalDataForHubReset() }

        assertTrue(dao.snapshotProducts().isEmpty())
        assertTrue(dao.snapshotOrders().isEmpty())
        assertTrue(dao.snapshotSales().isEmpty())
        assertTrue(dao.snapshotPromos().isEmpty())
        assertTrue(dao.snapshotStockEvents().isEmpty())
        assertTrue(dao.getTombstones().isEmpty())
        assertTrue(dao.getRequests().isEmpty())
    }
}

private fun SyncObject.catalogRow(key: String, uuid: String): SyncObject? =
    (this["catalog"] as? SyncObject)
        ?.let { it[key] as? com.example.stockapplication.data.sync.SyncArray }
        ?.mapNotNull { it as? SyncObject }
        ?.firstOrNull { it["uuid"].syncStr() == uuid }

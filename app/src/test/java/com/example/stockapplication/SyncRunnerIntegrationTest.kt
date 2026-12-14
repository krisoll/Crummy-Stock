package com.example.stockapplication

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.stockapplication.data.Product
import com.example.stockapplication.data.Sale
import com.example.stockapplication.data.StockDao
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.StockPool
import com.example.stockapplication.data.sync.SharedPoolJoinRequiredException
import com.example.stockapplication.data.sync.SharedPoolJoinResolver
import com.example.stockapplication.data.sync.SyncBridge
import com.example.stockapplication.data.sync.SyncConfig
import com.example.stockapplication.data.sync.SyncConfigStore
import com.example.stockapplication.data.sync.SyncFile
import com.example.stockapplication.data.sync.SyncMode
import com.example.stockapplication.data.sync.SyncPoolJoin
import com.example.stockapplication.data.sync.SyncRunner
import com.example.stockapplication.data.sync.SyncSession
import com.example.stockapplication.data.sync.SyncTransport
import com.example.stockapplication.data.sync.syncNum
import com.example.stockapplication.data.sync.syncObjectOf
import com.example.stockapplication.data.sync.syncParseJson
import com.example.stockapplication.data.sync.syncPrettyJson
import com.example.stockapplication.data.sync.syncStr
import com.example.stockapplication.data.sync.syncArray
import com.example.stockapplication.data.sync.SyncObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * Two real [SyncRunner] instances, each with its own Room database, preferences, base cache and
 * stock pool, sharing only an in-memory hub. This is the layer the single-client tests cannot
 * reach: pull-merge-push on device A followed by pull-merge-push on device B.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncRunnerIntegrationTest {

    private lateinit var rootDir: File
    private val devices = ArrayList<TestDevice>()

    @Before
    fun setUp() {
        rootDir = File(System.getProperty("java.io.tmpdir"), "sync-it-" + UUID.randomUUID()).apply { mkdirs() }
    }

    @After
    fun tearDown() {
        devices.forEach { it.db.close() }
        rootDir.deleteRecursively()
        StockPool.adopt(ApplicationProvider.getApplicationContext(), "local")
    }

    @Test
    fun `repeated syncs between two devices do not change shared stock`() = runBlocking {
        val hub = InMemoryHub()
        val main = device("main", "loc-aaaaaaaa", "pool-a", main = true, quantity = 10)
        main.sync(hub)

        val branch = joinBranch(hub, "pool-a", quantity = 10, addLocalStock = false)
        assertEquals(10, branch.quantity())
        assertEquals(1, branch.dao.snapshotStockEvents().size)

        repeat(5) {
            main.sync(hub)
            branch.sync(hub)
            assertEquals("main after cycle $it", 10, main.quantity())
            assertEquals("branch after cycle $it", 10, branch.quantity())
            assertEquals("main ledger after cycle $it", 1, main.dao.snapshotStockEvents().size)
            assertEquals("branch ledger after cycle $it", 1, branch.dao.snapshotStockEvents().size)
        }
    }

    @Test
    fun `add local stock sums once and then stays stable`() = runBlocking {
        val hub = InMemoryHub()
        val main = device("main", "loc-aaaaaaaa", "pool-a", main = true, quantity = 10)
        main.sync(hub)

        val branch = joinBranch(hub, "pool-a", quantity = 5, addLocalStock = true)
        assertEquals(15, branch.quantity())
        main.sync(hub)
        assertEquals(15, main.quantity())

        repeat(4) {
            main.sync(hub)
            branch.sync(hub)
            assertEquals(15, main.quantity())
            assertEquals(15, branch.quantity())
        }
    }

    @Test
    fun `an empty device adopts the shared quantity and adds nothing`() = runBlocking {
        val hub = InMemoryHub()
        val main = device("main", "loc-aaaaaaaa", "pool-a", main = true, quantity = 10)
        main.sync(hub)

        val fresh = device("fresh", "loc-cccccccc", "pool-c", main = false, quantity = null)
        fresh.sync(hub)
        assertEquals(10, fresh.quantity())
        assertEquals(10, fresh.dao.snapshotStockEvents().sumOf { it.delta })

        repeat(4) {
            fresh.sync(hub)
            main.sync(hub)
            assertEquals(10, fresh.quantity())
            assertEquals(10, main.quantity())
        }
    }

    @Test
    fun `offline sales on two devices subtract once each`() = runBlocking {
        val hub = InMemoryHub()
        val main = device("main", "loc-aaaaaaaa", "pool-a", main = true, quantity = 10)
        main.sync(hub)
        val branch = joinBranch(hub, "pool-a", quantity = 10, addLocalStock = false)

        main.sell(3)
        branch.sell(2)
        assertEquals(7, main.quantity())
        assertEquals(8, branch.quantity())

        main.sync(hub)
        branch.sync(hub)
        main.sync(hub)
        branch.sync(hub)
        assertEquals(5, main.quantity())
        assertEquals(5, branch.quantity())

        repeat(3) {
            main.sync(hub)
            branch.sync(hub)
            assertEquals(5, main.quantity())
            assertEquals(5, branch.quantity())
        }
    }

    @Test
    fun `a stale stocktake is flagged and does not overwrite a newer sale`() = runBlocking {
        val hub = InMemoryHub()
        val main = device("main", "loc-aaaaaaaa", "pool-a", main = true, quantity = 10)
        main.sync(hub)
        val branch = joinBranch(hub, "pool-a", quantity = 10, addLocalStock = false)

        // Branch counts 6 (delta -4) while offline; Main sells 2 and reaches the hub first.
        branch.setQuantity(6)
        main.sell(2)
        main.sync(hub)
        branch.sync(hub)
        main.sync(hub)

        assertEquals(8, branch.quantity())
        assertEquals(8, main.quantity())
        val flagged = branch.dao.snapshotStockEvents().filter { it.conflicted != 0 }
        assertEquals(1, flagged.size)
        assertEquals("stocktake", flagged.single().reason)
        assertEquals(1, main.dao.snapshotStockEvents().count { it.conflicted != 0 })

        // A fresh count after the conflict is accepted and converges both devices.
        branch.setQuantity(4)
        branch.sync(hub)
        main.sync(hub)
        assertEquals(4, branch.quantity())
        assertEquals(4, main.quantity())

        // A brand-new device pulling the hub must agree: the stale count is excluded everywhere,
        // and its conflict marker travels so the fresh count is not mistaken for another stale one.
        val fresh = device("fresh", "loc-cccccccc", "pool-c", main = false, quantity = null)
        fresh.sync(hub)
        assertEquals(4, fresh.quantity())
        assertTrue(fresh.dao.snapshotStockEvents().any { it.conflicted != 0 })
        repeat(3) {
            fresh.sync(hub)
            branch.sync(hub)
            assertEquals(4, fresh.quantity())
            assertEquals(4, branch.quantity())
        }
    }

    @Test
    fun `a version 2 hub migrates to one pool and a legacy branch seeds only its drift`() = runBlocking {
        val hub = InMemoryHub()
        val legacyProduct = "22222222-2222-4222-8222-222222222222"
        hub.files["stock-sync/hub.json"] = syncPrettyJson(
            syncObjectOf(
                "format" to "crummystock.hub",
                "version" to 2L,
                "hubId" to "hub-abcd1234",
                "createdAt" to 1L,
                "updatedAt" to 1L,
                "updatedBy" to "dev-aaaaaaaaaaaa",
                "seq" to 1L,
                "head" to "r000001-dev-aaaaaaaaaaaa",
                "snapshotSeq" to 0L,
                "snapshotPath" to "",
                "catalogOwner" to "dev-aaaaaaaaaaaa",
                "mainLocation" to "loc-11111111",
                "locations" to syncArray(),
                "devices" to syncArray(),
                "revs" to syncArray().apply {
                    add(
                        syncObjectOf(
                            "seq" to 1L,
                            "revId" to "r000001-dev-aaaaaaaaaaaa",
                            "path" to "revs/r000001-dev-aaaaaaaaaaaa.json",
                            "deviceId" to "dev-aaaaaaaaaaaa",
                            "locationId" to "loc-11111111",
                            "kind" to "main",
                            "at" to 1L,
                        )
                    )
                },
            )
        )
        hub.files["stock-sync/revs/r000001-dev-aaaaaaaaaaaa.json"] = syncPrettyJson(
            syncObjectOf(
                "format" to "crummystock.rev",
                "version" to 2L,
                "revId" to "r000001-dev-aaaaaaaaaaaa",
                "seq" to 1L,
                "prevSeq" to 0L,
                "at" to 1L,
                "deviceId" to "dev-aaaaaaaaaaaa",
                "locationId" to "loc-11111111",
                "kind" to "main",
                "ops" to syncArray().apply {
                    add(
                        syncObjectOf(
                            "op" to "set",
                            "kind" to "product",
                            "uuid" to legacyProduct,
                            "at" to 1L,
                            "fields" to syncObjectOf(
                                "name" to "Bread",
                                "barcode" to "BR1",
                                "priceCents" to 200L,
                                "categoryUuid" to "",
                                "imageHash" to "",
                            ),
                        )
                    )
                    add(
                        syncObjectOf(
                            "op" to "stock", "uuid" to legacyProduct, "locationId" to "loc-11111111",
                            "value" to 4L, "at" to 1L, "reason" to "",
                        )
                    )
                    add(
                        syncObjectOf(
                            "op" to "stock", "uuid" to legacyProduct, "locationId" to "loc-22222222",
                            "value" to 3L, "at" to 1L, "reason" to "",
                        )
                    )
                },
            )
        )

        val main = device(
            id = "legacy-main",
            locationId = "loc-11111111",
            pool = "pool-m",
            main = true,
            quantity = 4,
            productUuid = legacyProduct,
            barcode = "BR1",
            deviceId = "dev-aaaaaaaaaaaa",
        )
        main.sync(hub)

        val migrated = syncParseJson(hub.files.getValue("stock-sync/hub.json")) as SyncObject
        assertEquals(3L, migrated["version"].syncNum())
        assertEquals("pool-hub-abcd", migrated["stockPoolId"].syncStr())
        assertEquals(7, main.quantity())

        val branch = device(
            id = "legacy-branch",
            locationId = "loc-22222222",
            pool = "pool-n",
            main = false,
            quantity = 4,
            productUuid = legacyProduct,
            barcode = "BR1",
            deviceId = "dev-bbbbbbbbbbbb",
        )
        // A pre-ledger branch has no events; its local count is 4 while the row Main summed was 3.
        branch.dao.clearStockEvents()
        branch.sync(hub)
        assertEquals(8, branch.quantity())
        assertTrue(StockPool.isSeedDisabled(branch.context))

        main.sync(hub)
        assertEquals(8, main.quantity())
        repeat(3) {
            main.sync(hub)
            branch.sync(hub)
            assertEquals(8, main.quantity())
            assertEquals(8, branch.quantity())
        }
    }

    @Test
    fun `two devices selling into negative stock converge on the same oversold count`() = runBlocking {
        val hub = InMemoryHub()
        val main = device("main", "loc-aaaaaaaa", "pool-a", main = true, quantity = 1)
        main.sync(hub)
        val branch = joinBranch(hub, "pool-a", quantity = 1, addLocalStock = false)

        main.sell(1)
        branch.sell(1)
        main.sync(hub)
        branch.sync(hub)
        main.sync(hub)

        assertEquals(-1, main.quantity())
        assertEquals(-1, branch.quantity())
    }

    @Test
    fun `replace does not loop when the hub's ledger carries an older pool id`() = runBlocking {
        val hub = InMemoryHub()
        val productUuid = "33333333-3333-4333-8333-333333333333"
        hub.files["stock-sync/hub.json"] = syncPrettyJson(
            syncObjectOf(
                "format" to "crummystock.hub",
                "version" to 3L,
                "hubId" to "hub-12345678",
                "createdAt" to 1L,
                "updatedAt" to 1L,
                "updatedBy" to "dev-aaaaaaaaaaaa",
                "seq" to 1L,
                "head" to "r000001-dev-aaaaaaaaaaaa",
                "snapshotSeq" to 0L,
                "snapshotPath" to "",
                "catalogOwner" to "dev-aaaaaaaaaaaa",
                "mainLocation" to "loc-11111111",
                "stockPoolId" to "pool-hub-abcd",
                "locations" to syncArray(),
                "devices" to syncArray(),
                "revs" to syncArray().apply {
                    add(
                        syncObjectOf(
                            "seq" to 1L,
                            "revId" to "r000001-dev-aaaaaaaaaaaa",
                            "path" to "revs/r000001-dev-aaaaaaaaaaaa.json",
                            "deviceId" to "dev-aaaaaaaaaaaa",
                            "locationId" to "loc-11111111",
                            "kind" to "main",
                            "at" to 1L,
                        )
                    )
                },
            )
        )
        hub.files["stock-sync/revs/r000001-dev-aaaaaaaaaaaa.json"] = syncPrettyJson(
            syncObjectOf(
                "format" to "crummystock.rev",
                "version" to 2L,
                "revId" to "r000001-dev-aaaaaaaaaaaa",
                "seq" to 1L,
                "prevSeq" to 0L,
                "at" to 1L,
                "deviceId" to "dev-aaaaaaaaaaaa",
                "locationId" to "loc-11111111",
                "kind" to "main",
                "ops" to syncArray().apply {
                    add(
                        syncObjectOf(
                            "op" to "set", "kind" to "product", "uuid" to productUuid, "at" to 1L,
                            "fields" to syncObjectOf(
                                "name" to "Tea", "barcode" to "T1", "priceCents" to 300L,
                                "categoryUuid" to "", "imageHash" to "",
                            ),
                        )
                    )
                    add(
                        syncObjectOf(
                            "op" to "stock", "uuid" to productUuid, "locationId" to "loc-11111111",
                            "value" to 10L, "at" to 1L, "reason" to "",
                        )
                    )
                    add(
                        syncObjectOf(
                            "op" to "add", "kind" to "stockEvent", "uuid" to "evt-old-pool", "at" to 1L,
                            "fields" to syncObjectOf(
                                "productUuid" to productUuid, "poolId" to "pool-old", "delta" to 10L,
                                "reason" to "opening", "kind" to "delta", "baseSeq" to 0L, "baseAt" to 0L,
                                "deviceId" to "dev-aaaaaaaaaaaa", "sourceUuid" to "", "at" to 1L,
                                "conflicted" to 0L,
                            ),
                        )
                    )
                },
            )
        )

        val branch = device(
            id = "mismatch-branch",
            locationId = "loc-bbbbbbbb",
            pool = "pool-b",
            main = false,
            quantity = 10,
            productUuid = productUuid,
            barcode = "T1",
        )
        val joinError = runCatching { branch.sync(hub) }.exceptionOrNull()
        assertTrue(joinError is SharedPoolJoinRequiredException)
        val join = joinError as SharedPoolJoinRequiredException
        SharedPoolJoinResolver.resolve(
            context = branch.context,
            dao = branch.dao,
            join = SyncPoolJoin(join.hubPoolId, join.localEventCount),
            addLocalStock = false,
        )
        branch.pool = "pool-hub-abcd"
        branch.sync(hub)
        assertEquals(10, branch.quantity())
        assertEquals("pool-hub-abcd", StockPool.joinedPoolId(branch.context))
        repeat(3) {
            branch.sync(hub)
            assertEquals(10, branch.quantity())
        }

        // A brand-new device sees the same older event id on the hub and must not loop either.
        val fresh = device("mismatch-fresh", "loc-cccccccc", "pool-c", main = false, quantity = null)
        fresh.sync(hub)
        assertEquals(10, fresh.quantity())
        repeat(2) {
            fresh.sync(hub)
            assertEquals(10, fresh.quantity())
        }
    }

    private suspend fun joinBranch(
        hub: InMemoryHub,
        hubPool: String,
        quantity: Int,
        addLocalStock: Boolean,
    ): TestDevice {
        val branch = device("branch", "loc-bbbbbbbb", "pool-b", main = false, quantity = quantity)
        val joinError = runCatching { branch.sync(hub) }.exceptionOrNull()
        assertTrue("expected a join choice, got $joinError", joinError is SharedPoolJoinRequiredException)
        val join = joinError as SharedPoolJoinRequiredException
        SharedPoolJoinResolver.resolve(
            context = branch.context,
            dao = branch.dao,
            join = SyncPoolJoin(join.hubPoolId, join.localEventCount),
            addLocalStock = addLocalStock,
        )
        branch.pool = hubPool
        branch.sync(hub)
        return branch
    }

    private suspend fun TestDevice.sync(hub: InMemoryHub) {
        StockPool.adopt(context, pool)
        val runner = SyncRunner(
            context = context,
            db = db,
            dao = dao,
            bridge = bridge,
            store = store,
            initial = config,
            transportFactory = { hub },
        )
        runner.run(SyncMode.SYNC)
        config = store.load()
    }

    private suspend fun TestDevice.quantity(): Int {
        StockPool.adopt(context, pool)
        return dao.snapshotProducts().single().quantity
    }

    private suspend fun TestDevice.sell(units: Int) {
        StockPool.adopt(context, pool)
        val product = dao.snapshotProducts().single()
        val result = dao.completeSale(
            Sale(
                productId = product.id,
                productName = product.name,
                barcode = product.barcode,
                quantity = units,
                unitPriceCents = product.priceCents,
                soldAt = System.currentTimeMillis(),
                uuid = UUID.randomUUID().toString(),
            )
        )
        assertTrue("sale should complete", result is com.example.stockapplication.data.SaleResult.Success)
    }

    private suspend fun TestDevice.setQuantity(value: Int) {
        StockPool.adopt(context, pool)
        val product = dao.snapshotProducts().single()
        dao.updateProduct(product.copy(quantity = value))
    }

    private fun device(
        id: String,
        locationId: String,
        pool: String,
        main: Boolean,
        quantity: Int?,
        productUuid: String = "11111111-1111-4111-8111-111111111111",
        barcode: String = "B1",
        deviceId: String? = null,
    ): TestDevice {
        val context = DeviceContext(
            ApplicationProvider.getApplicationContext(),
            id,
            File(rootDir, id).apply { mkdirs() },
        )
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StockDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dao = db.stockDao()
        val config = SyncConfig(
            enabled = true,
            transport = "github",
            repo = "test/hub",
            branch = "main",
            prefix = "stock-sync",
            deviceId = deviceId ?: ("dev-" + id.hashCode().toString(16).padStart(8, '0').take(8)),
            locationId = locationId,
            role = if (main) "main" else "sub",
            locationName = id,
            deviceName = id,
            photos = false,
        )
        val device = TestDevice(
            id = id,
            context = context,
            db = db,
            dao = dao,
            bridge = SyncBridge(context, dao),
            store = SyncConfigStore(context),
            config = config,
            pool = pool,
        )
        devices += device
        StockPool.adopt(context, pool)
        if (quantity != null) {
            runBlocking {
                dao.insertProduct(
                    Product(
                        barcode = barcode,
                        name = "Water",
                        priceCents = 100,
                        quantity = quantity,
                        uuid = productUuid,
                    )
                )
            }
        }
        return device
    }

    private class TestDevice(
        val id: String,
        val context: DeviceContext,
        val db: StockDatabase,
        val dao: StockDao,
        val bridge: SyncBridge,
        val store: SyncConfigStore,
        var config: SyncConfig,
        var pool: String,
    )

    private class DeviceContext(base: Context, private val tag: String, private val dir: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = dir
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            super.getSharedPreferences("${tag}__$name", mode)
    }

    private class InMemoryHub : SyncTransport {
        val files = LinkedHashMap<String, String>()

        override suspend fun open(): SyncSession = object : SyncSession {
            override val platform: String = "test"

            override suspend fun list(): Map<String, Long> =
                files.mapValues { it.value.toByteArray().size.toLong() }

            override suspend fun readText(path: String): String? = files[path]

            override suspend fun readBytes(path: String): ByteArray? = files[path]?.toByteArray()

            override suspend fun commit(files: List<SyncFile>, hubText: String, message: String) {
                files.forEach { file ->
                    file.text?.let { this@InMemoryHub.files[file.path] = it }
                    file.bytes?.let { this@InMemoryHub.files[file.path] = String(it) }
                }
                this@InMemoryHub.files["stock-sync/hub.json"] = hubText
            }
        }
    }
}

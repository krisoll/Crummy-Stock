package com.example.stockapplication

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.stockapplication.data.Category
import com.example.stockapplication.data.Product
import com.example.stockapplication.data.StockDao
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.SyncImage
import com.example.stockapplication.data.SyncRequest
import com.example.stockapplication.data.SyncTombstone
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncPendingChangesTest {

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
    fun `counts every kind of local work exactly once`() = runBlocking {
        assertEquals(0, dao.countPendingChanges())

        dao.insertCategoryRecord(Category(name = "Drinks", uuid = "cat-1", dirty = 1))
        dao.insertCategoryRecord(Category(name = "Clean", uuid = "cat-2", dirty = 0))
        dao.insertProductRecord(Product(barcode = "B1", name = "Catalogue", uuid = "prod-1", dirty = 1))
        dao.insertProductRecord(Product(barcode = "B2", name = "Stock", uuid = "prod-2", stockDirty = 1))
        dao.insertTombstone(SyncTombstone("product", "gone", at = 1L, seq = 0L, dirty = 1))
        dao.upsertRequest(
            SyncRequest(
                uuid = "req-1",
                kind = "product",
                targetUuid = "prod-1",
                fieldsJson = "{}",
                at = 1L,
                seq = 0L,
                deviceId = "dev",
                locationId = "loc",
                dirty = 1,
            )
        )
        dao.upsertSyncImages(listOf(SyncImage(hash = "hash-1", dirty = 1)))

        // The product with both flags is still one row of work, and the clean category is not
        // counted just because the table is non-empty.
        assertEquals(6, dao.countPendingChanges())
    }
}

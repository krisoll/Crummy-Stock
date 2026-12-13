package com.example.stockapplication

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.stockapplication.data.AppSettings
import com.example.stockapplication.data.DatabaseSnapshot
import com.example.stockapplication.data.JsonImport
import com.example.stockapplication.data.Material
import com.example.stockapplication.data.MaterialUnit
import com.example.stockapplication.data.Product
import com.example.stockapplication.data.ProductMaterial
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.toJson
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Recipes in the backup file, and what a restore does to them.
 *
 * The rule being protected is the same one tags follow: an exporting device writes recipes
 * unconditionally, and an old file that has none must not be read as "delete the target's". Get
 * that wrong and restoring a stale backup silently destroys the shop's costing data.
 */
@RunWith(RobolectricTestRunner::class)
class ProductMaterialBackupTest {

    private lateinit var database: StockDatabase

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun openDatabase() {
        database = Room.inMemoryDatabaseBuilder(context, StockDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun closeDatabase() {
        database.close()
    }

    private fun snapshot(
        products: List<Product> = listOf(Product(id = 1, barcode = "A", name = "Standee")),
        materials: List<Material> = emptyList(),
        productMaterials: List<ProductMaterial> = emptyList(),
    ) = DatabaseSnapshot(
        schemaVersion = 11,
        appVersionName = "1.0.0",
        categories = emptyList(),
        products = products,
        orders = emptyList(),
        saleLines = emptyList(),
        legacySales = emptyList(),
        settings = AppSettings(),
        materials = materials,
        productMaterials = productMaterials,
        exportedAt = 1_700_000_000_000,
    )

    private fun recipeLine(
        productId: Long = 1L,
        materialId: Long? = 7L,
        name: String = "Filament",
        quantityMilli: Long = 50L,
    ) = ProductMaterial(
        id = 0L,
        productId = productId,
        materialId = materialId,
        materialName = name,
        unit = MaterialUnit.KG,
        quantityMilli = quantityMilli,
    )

    // ---- JSON round trip ---------------------------------------------------

    @Test
    fun `a recipe survives the round trip`() {
        val text = snapshot(productMaterials = listOf(recipeLine())).toJson()

        val contents = JsonImport.readBackup(text)

        val line = contents.productMaterials.single()
        assertEquals(1L, line.productId)
        assertEquals(7L, line.materialId)
        assertEquals("Filament", line.materialName)
        assertEquals(MaterialUnit.KG, line.unit)
        assertEquals(50L, line.quantityMilli)
    }

    @Test
    fun `a fractional quantity is preserved exactly`() {
        // 0.05 kg must come back as 50 thousandths, not as 0 or 1 — a recipe rounded to whole
        // units would make every fractional ingredient cost the wrong amount.
        val text = snapshot(productMaterials = listOf(recipeLine(quantityMilli = 50L))).toJson()

        assertEquals(50L, JsonImport.readBackup(text).productMaterials.single().quantityMilli)
    }

    @Test
    fun `a line whose material was deleted keeps its snapshot`() {
        val text = snapshot(
            productMaterials = listOf(recipeLine(materialId = null, name = "Retired filament"))
        ).toJson()

        val line = JsonImport.readBackup(text).productMaterials.single()
        assertNull(line.materialId)
        assertEquals("Retired filament", line.materialName)
    }

    @Test
    fun `a file without recipes imports with an empty list rather than failing`() {
        val text = """
            {
              "format": "stockapplication.backup",
              "version": 1,
              "schemaVersion": 10,
              "categories": [],
              "products": [],
              "orders": []
            }
        """.trimIndent()

        val contents = JsonImport.readBackup(text)

        assertTrue(contents.productMaterials.isEmpty())
        assertNull(contents.settings)
    }

    @Test
    fun `a negative quantity in the file is clamped to zero`() {
        // A hand-edited or corrupt file must not produce a recipe that subtracts from the cost.
        val text = """
            {
              "format": "stockapplication.backup",
              "version": 1,
              "schemaVersion": 11,
              "categories": [],
              "products": [],
              "orders": [],
              "productMaterials": [
                {
                  "id": 1,
                  "productId": 1,
                  "materialId": 7,
                  "materialName": "Filament",
                  "unit": "KG",
                  "customUnit": "",
                  "quantityMilli": -500
                }
              ]
            }
        """.trimIndent()

        assertEquals(0L, JsonImport.readBackup(text).productMaterials.single().quantityMilli)
    }

    @Test
    fun `an unknown unit is kept as the custom label`() {
        val text = """
            {
              "format": "stockapplication.backup",
              "version": 1,
              "schemaVersion": 11,
              "categories": [],
              "products": [],
              "orders": [],
              "productMaterials": [
                {
                  "id": 1,
                  "productId": 1,
                  "materialId": 7,
                  "materialName": "Filament",
                  "unit": "SPOOL",
                  "customUnit": "",
                  "quantityMilli": 1000
                }
              ]
            }
        """.trimIndent()

        val line = JsonImport.readBackup(text).productMaterials.single()
        assertEquals(MaterialUnit.OTHER, line.unit)
        assertEquals("SPOOL", line.customUnit)
    }

    // ---- Restore -----------------------------------------------------------

    @Test
    fun `a replacing restore writes the recipe against remapped ids`() = runTest {
        val dao = database.stockDao()
        val contents = JsonImport.readBackup(
            snapshot(
                products = listOf(Product(id = 99, barcode = "A", name = "Standee")),
                materials = listOf(Material(id = 42, name = "Filament", unit = MaterialUnit.KG)),
                productMaterials = listOf(recipeLine(productId = 99L, materialId = 42L)),
            ).toJson()
        )

        dao.restore(contents, replace = true)

        // The ids in the file are meaningless on this device; the recipe must point at the rows
        // that were actually created, or the cost would silently read as unknown.
        val product = dao.findByBarcode("A")!!
        val material = dao.findMaterialByName("Filament")!!
        val lines = dao.observeRecipe(product.id).first()

        assertEquals(1, lines.size)
        assertEquals(material.id, lines.single().line.materialId)
        assertEquals(50L, lines.single().line.quantityMilli)
    }

    @Test
    fun `merging a file without recipes leaves existing ones alone`() = runTest {
        val dao = database.stockDao()
        val productId = dao.insertProduct(Product(barcode = "A", name = "Standee"))
        val materialId = dao.insertMaterial(Material(name = "Filament", unit = MaterialUnit.KG))
        dao.setRecipeForProduct(productId, listOf(recipeLine(productId = productId, materialId = materialId)))

        // An old backup: same product, no `productMaterials` array at all.
        val oldFile = JsonImport.readBackup(
            snapshot(products = listOf(Product(id = 1, barcode = "A", name = "Standee"))).toJson()
        )
        dao.restore(oldFile, replace = false)

        // "Absent" must not mean "empty". A merge that wiped costing data on the strength of an
        // ambiguous field would be the worst possible outcome of a backup.
        assertEquals(1, dao.observeRecipe(productId).first().size)
    }

    @Test
    fun `a replacing restore clears recipes the file does not carry`() = runTest {
        val dao = database.stockDao()
        val productId = dao.insertProduct(Product(barcode = "A", name = "Standee"))
        val materialId = dao.insertMaterial(Material(name = "Filament", unit = MaterialUnit.KG))
        dao.setRecipeForProduct(productId, listOf(recipeLine(productId = productId, materialId = materialId)))

        val oldFile = JsonImport.readBackup(
            snapshot(products = listOf(Product(id = 1, barcode = "A", name = "Standee"))).toJson()
        )
        dao.restore(oldFile, replace = true)

        // Replace is an explicit "make this device look like the file", so a recipe the file does
        // not mention is correctly gone — the opposite of the merge case above.
        assertTrue(dao.snapshotProductMaterials().isEmpty())
    }

    @Test
    fun `deleting a product removes its recipe`() = runTest {
        val dao = database.stockDao()
        val productId = dao.insertProduct(Product(barcode = "A", name = "Standee"))
        val materialId = dao.insertMaterial(Material(name = "Filament", unit = MaterialUnit.KG))
        dao.setRecipeForProduct(productId, listOf(recipeLine(productId = productId, materialId = materialId)))

        dao.deleteProduct(dao.findById(productId)!!)

        // The cascade keeps the table honest without the DAO having to remember.
        assertTrue(dao.snapshotProductMaterials().isEmpty())
    }

    @Test
    fun `deleting a material unlinks the recipe but keeps its name`() = runTest {
        val dao = database.stockDao()
        val productId = dao.insertProduct(Product(barcode = "A", name = "Standee"))
        val materialId = dao.insertMaterial(Material(name = "Filament", unit = MaterialUnit.KG))
        dao.setRecipeForProduct(
            productId,
            listOf(recipeLine(productId = productId, materialId = materialId, name = "Filament"))
        )

        dao.deleteMaterial(materialId)

        val line = dao.observeRecipe(productId).first().single()
        // The line survives so the recipe still reads, but it can no longer be priced.
        assertEquals("Filament", line.line.materialName)
        assertNull(line.line.materialId)
        assertNull(line.lastUnitCostCents)
    }
}

package com.example.stockapplication

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.stockapplication.data.MaterialUnit
import com.example.stockapplication.data.ProductMaterial
import com.example.stockapplication.data.StockDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Opens a real schema-10 database with the production 10→11 migration.
 *
 * This is the upgrade every existing install performs when recipes ship. It builds the old tables
 * exactly as Room did in 1.3.0, seeds a product, a material and a purchase, then opens version 11
 * through Room's own schema validation — which is what catches a migration whose SQL does not match
 * the [ProductMaterial] entity.
 *
 * A fresh install cannot catch that: it creates the new schema from scratch and never runs the
 * `CREATE TABLE`. The only way to exercise the upgrade path is to hand-build the old database, so
 * the DDL below is deliberately duplicated from the production migrations rather than generated
 * from the current entities — it has to be independent of them or it cannot detect drift.
 */
@RunWith(RobolectricTestRunner::class)
class RecipeMigrationTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun removeOldFile() {
        context.deleteDatabase(DATABASE_NAME)
    }

    @After
    fun cleanUp() {
        context.deleteDatabase(DATABASE_NAME)
    }

    @Test
    fun `upgrading from schema 10 preserves inventory and supplies`() = runTest {
        createVersion10Database()

        val upgraded = openUpgraded()

        try {
            val dao = upgraded.stockDao()

            // The product that existed before the upgrade must still be there, unchanged.
            val product = dao.snapshotProducts().single()
            assertEquals("Coffee", product.name)
            assertEquals("ABC", product.barcode)
            assertEquals(12, product.quantity)
            assertEquals(350L, product.priceCents)

            // The v10 column is untouched by a recipe migration.
            assertTrue(product.favourite)

            // Supplies history survives: a recipe is additive and must not disturb purchases.
            assertEquals(1, dao.snapshotMaterials().size)
            assertEquals(1, dao.snapshotMaterialEntries().size)
            assertEquals(800L, dao.lastUnitCost(materialId = 1L))

            // Nothing is invented: an existing shop has no recipes until it writes one.
            assertTrue(dao.snapshotProductMaterials().isEmpty())
        } finally {
            upgraded.close()
        }
    }

    @Test
    fun `the recipe table is writable after the migration`() = runTest {
        createVersion10Database()

        val upgraded = openUpgraded()

        try {
            val dao = upgraded.stockDao()

            dao.setRecipeForProduct(
                productId = 1L,
                lines = listOf(
                    ProductMaterial(
                        productId = 0L,
                        materialId = 1L,
                        materialName = "Filament",
                        unit = MaterialUnit.KG,
                        quantityMilli = 50L,
                    )
                )
            )

            // The DAO exposes a Flow for the UI; take the first emission for the assertion.
            val lines = dao.observeRecipe(1L).first()

            assertEquals(1, lines.size)
            assertEquals("Filament", lines.single().line.materialName)
            assertEquals(50L, lines.single().line.quantityMilli)
            // The joined cost comes from the purchase seeded in the v10 fixture.
            assertEquals(800L, lines.single().lastUnitCostCents)
        } finally {
            upgraded.close()
        }
    }

    @Test
    fun `replacing a recipe leaves the product alone`() = runTest {
        createVersion10Database()

        val upgraded = openUpgraded()

        try {
            val dao = upgraded.stockDao()

            dao.setRecipeForProduct(
                productId = 1L,
                lines = listOf(
                    ProductMaterial(
                        productId = 0L,
                        materialId = 1L,
                        materialName = "Filament",
                        unit = MaterialUnit.KG,
                        quantityMilli = 50L,
                    )
                )
            )
            dao.setRecipeForProduct(productId = 1L, lines = emptyList())

            assertTrue(dao.snapshotProductMaterials().isEmpty())
            // Writing a recipe must never touch what the product is worth or how many are in stock.
            val product = dao.findById(1L)!!
            assertEquals(12, product.quantity)
            assertEquals(350L, product.priceCents)
        } finally {
            upgraded.close()
        }
    }

    private fun openUpgraded(): StockDatabase = Room.databaseBuilder(
        context,
        StockDatabase::class.java,
        DATABASE_NAME,
    )
        .addMigrations(StockDatabase.MIGRATION_10_11, StockDatabase.MIGRATION_11_12, StockDatabase.MIGRATION_12_13, StockDatabase.MIGRATION_13_14, StockDatabase.MIGRATION_14_15)
        .allowMainThreadQueries()
        .build()

    /**
     * The complete v10 schema, copied from what Room generated for 1.3.0.
     *
     * Differs from the v9 fixture only by `products.favourite`, which is exactly the delta that
     * migration added — so if the two ever disagree, one of the migrations is wrong.
     */
    private fun createVersion10Database() {
        val file = context.getDatabasePath(DATABASE_NAME)
        file.parentFile?.mkdirs()
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `categories` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL)"
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_categories_name` " +
                    "ON `categories` (`name`)"
            )
            // Note the presence of `favourite` and the absence of `product_materials` — this is the
            // whole point of the fixture.
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `products` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`barcode` TEXT NOT NULL, `name` TEXT NOT NULL, " +
                    "`priceCents` INTEGER NOT NULL, `quantity` INTEGER NOT NULL, " +
                    "`categoryId` INTEGER, `imagePath` TEXT, " +
                    "`favourite` INTEGER NOT NULL DEFAULT 0)"
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_products_barcode` " +
                    "ON `products` (`barcode`)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sale_orders` (" +
                    "`orderId` TEXT NOT NULL, `soldAt` INTEGER NOT NULL, " +
                    "`paymentMethod` TEXT NOT NULL, `itemsSubtotalCents` INTEGER NOT NULL, " +
                    "`promoDiscountCents` INTEGER NOT NULL, `promoName` TEXT NOT NULL, " +
                    "`taxRateBasisPoints` INTEGER NOT NULL, `taxCents` INTEGER NOT NULL, " +
                    "`cardFeeRateBasisPoints` INTEGER NOT NULL, " +
                    "`cardFeeFixedCents` INTEGER NOT NULL, " +
                    "`cardFeeCents` INTEGER NOT NULL, `totalCents` INTEGER NOT NULL, " +
                    "`itemCount` INTEGER NOT NULL, `note` TEXT NOT NULL, " +
                    "PRIMARY KEY(`orderId`))"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `sales` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`productId` INTEGER NOT NULL, `productName` TEXT NOT NULL, " +
                    "`barcode` TEXT NOT NULL, `quantity` INTEGER NOT NULL, " +
                    "`unitPriceCents` INTEGER NOT NULL, `soldAt` INTEGER NOT NULL, " +
                    "`orderId` TEXT NOT NULL, " +
                    "FOREIGN KEY(`productId`) REFERENCES `products`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_sales_productId` ON `sales` (`productId`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_sales_soldAt` ON `sales` (`soldAt`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_sales_orderId` ON `sales` (`orderId`)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `promos` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, `kind` TEXT NOT NULL, `categoryId` INTEGER, " +
                    "`productIdsCsv` TEXT NOT NULL, `thresholdQuantity` INTEGER NOT NULL, " +
                    "`discountType` TEXT NOT NULL, " +
                    "`discountPercentBasisPoints` INTEGER NOT NULL, " +
                    "`discountFixedCents` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, " +
                    "`startsAt` INTEGER, `endsAt` INTEGER)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `tags` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL)"
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_tags_name` ON `tags` (`name`)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `product_tags` (" +
                    "`productId` INTEGER NOT NULL, `tagId` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`productId`, `tagId`), " +
                    "FOREIGN KEY(`productId`) REFERENCES `products`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE, " +
                    "FOREIGN KEY(`tagId`) REFERENCES `tags`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_product_tags_tagId` " +
                    "ON `product_tags` (`tagId`)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `providers` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, " +
                    "`phone` TEXT NOT NULL, " +
                    "`address` TEXT NOT NULL, " +
                    "`notes` TEXT NOT NULL)"
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_providers_name` " +
                    "ON `providers` (`name`)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `materials` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, " +
                    "`unit` TEXT NOT NULL, " +
                    "`customUnit` TEXT NOT NULL, " +
                    "`stock` INTEGER NOT NULL, " +
                    "`lowStockThreshold` INTEGER NOT NULL, " +
                    "`notes` TEXT NOT NULL)"
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_materials_name` " +
                    "ON `materials` (`name`)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `material_entries` (" +
                    "`entryId` TEXT NOT NULL, " +
                    "`providerId` INTEGER, " +
                    "`providerName` TEXT NOT NULL, " +
                    "`purchasedAt` INTEGER NOT NULL, " +
                    "`reference` TEXT NOT NULL, " +
                    "`note` TEXT NOT NULL, " +
                    "`totalCents` INTEGER NOT NULL, " +
                    "`lineCount` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`entryId`), " +
                    "FOREIGN KEY(`providerId`) REFERENCES `providers`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE SET NULL)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_material_entries_providerId` " +
                    "ON `material_entries` (`providerId`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_material_entries_purchasedAt` " +
                    "ON `material_entries` (`purchasedAt`)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `material_entry_lines` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`entryId` TEXT NOT NULL, " +
                    "`materialId` INTEGER, " +
                    "`materialName` TEXT NOT NULL, " +
                    "`unit` TEXT NOT NULL, " +
                    "`customUnit` TEXT NOT NULL, " +
                    "`quantity` INTEGER NOT NULL, " +
                    "`unitCostCents` INTEGER NOT NULL, " +
                    "FOREIGN KEY(`entryId`) REFERENCES `material_entries`(`entryId`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE, " +
                    "FOREIGN KEY(`materialId`) REFERENCES `materials`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE SET NULL)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_material_entry_lines_entryId` " +
                    "ON `material_entry_lines` (`entryId`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_material_entry_lines_materialId` " +
                    "ON `material_entry_lines` (`materialId`)"
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS " +
                    "`index_material_entry_lines_entryId_materialId` " +
                    "ON `material_entry_lines` (`entryId`, `materialId`)"
            )

            db.execSQL("INSERT INTO categories (id, name) VALUES (1, 'Crafts')")
            db.execSQL(
                "INSERT INTO products " +
                    "(id, barcode, name, priceCents, quantity, categoryId, imagePath, favourite) " +
                    "VALUES (1, 'ABC', 'Coffee', 350, 12, 1, NULL, 1)"
            )
            db.execSQL(
                "INSERT INTO materials " +
                    "(id, name, unit, customUnit, stock, lowStockThreshold, notes) " +
                    "VALUES (1, 'Filament', 'KG', '', 4, 2, '')"
            )
            db.execSQL(
                "INSERT INTO material_entries " +
                    "(entryId, providerId, providerName, purchasedAt, reference, note, " +
                    "totalCents, lineCount) " +
                    "VALUES ('ENT-OLD', NULL, 'Acme', 1700000000000, '', '', 800, 1)"
            )
            db.execSQL(
                "INSERT INTO material_entry_lines " +
                    "(id, entryId, materialId, materialName, unit, customUnit, quantity, " +
                    "unitCostCents) " +
                    "VALUES (1, 'ENT-OLD', 1, 'Filament', 'KG', '', 1, 800)"
            )

            db.version = 10
        } finally {
            db.close()
        }
    }

    private companion object {
        const val DATABASE_NAME = "recipe-migration-test.db"
    }
}

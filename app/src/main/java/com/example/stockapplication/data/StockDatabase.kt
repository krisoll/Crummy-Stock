package com.example.stockapplication.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        Product::class,
        Sale::class,
        SaleOrder::class,
        Category::class,
        Promo::class,
        Tag::class,
        ProductTag::class,
        Provider::class,
        Material::class,
        MaterialEntry::class,
        MaterialEntryLine::class,
        ProductMaterial::class,
        SyncTombstone::class,
        LocationStock::class,
        SyncRequest::class,
        SyncLocation::class,
        SyncImage::class,
        StockEvent::class,
        Event::class,
        EventCost::class,
    ],
    version = StockDatabase.SCHEMA_VERSION,
    exportSchema = false
)
abstract class StockDatabase : RoomDatabase() {

    abstract fun stockDao(): StockDao

    companion object {
        /**
         * Room schema version, recorded in JSON backups so an importer can tell which columns to
         * expect. Must match the `version` above; kept as a constant so the exporter and the
         * `@Database` annotation cannot drift apart.
         */
        const val SCHEMA_VERSION = 15

        /**
         * The app's version name, read from the manifest so `build.gradle.kts` stays the single
         * source of truth.
         *
         * Falls back to "unknown" rather than throwing: a backup missing one informational field
         * is still worth writing, and this runs inside the export path.
         */
        fun appVersionName(context: Context): String = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "unknown"

        @Volatile
        private var instance: StockDatabase? = null

        /**
         * v5 added [SaleOrder.cardFeeFixedCents] for the flat card fee.
         *
         * `NOT NULL DEFAULT 0` keeps every historical order valid: before this version there was
         * no flat fee, and 0 is exactly right for orders that never paid one.
         */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `sale_orders` ADD COLUMN `cardFeeFixedCents` INTEGER NOT NULL " +
                        "DEFAULT 0"
                )
            }
        }

        /**
         * v6 added the `note` column on `sale_orders` for an optional per-order memo.
         *
         * `NOT NULL DEFAULT ''` keeps every historical order valid: they simply have no note.
         */
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `sale_orders` ADD COLUMN `note` TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        /**
         * v7 added the `promos` table and the two promo columns on `sale_orders`.
         *
         * Additive throughout, with defaults that describe history correctly: a sale that
         * predates promos genuinely had no promo discount and no promo name.
         */
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `promos` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`categoryId` INTEGER, " +
                        "`productIdsCsv` TEXT NOT NULL, " +
                        "`thresholdQuantity` INTEGER NOT NULL, " +
                        "`discountType` TEXT NOT NULL, " +
                        "`discountPercentBasisPoints` INTEGER NOT NULL, " +
                        "`discountFixedCents` INTEGER NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, " +
                        "`startsAt` INTEGER, " +
                        "`endsAt` INTEGER)"
                )
                db.execSQL(
                    "ALTER TABLE `sale_orders` ADD COLUMN `promoDiscountCents` INTEGER NOT NULL " +
                        "DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `sale_orders` ADD COLUMN `promoName` TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        /**
         * v8 added the `tags` and `product_tags` tables for the optional tagging feature.
         *
         * Purely additive: no existing row is touched, and a user who never turns the feature on
         * ends up with two empty tables and an app that behaves exactly as before. There is
         * deliberately no data migration into them — pre-existing products simply have no tags,
         * which is the correct description of them.
         */
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tags` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL)"
                )
                // Matches the UNIQUE index Room derives from Tag's `indices` declaration; without
                // it the schema check on open fails with a mismatch rather than a missing column.
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_tags_name` ON `tags` (`name`)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `product_tags` (" +
                        "`productId` INTEGER NOT NULL, " +
                        "`tagId` INTEGER NOT NULL, " +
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
            }
        }

        /**
         * v9 added the supplies inventory: providers, materials, and the purchase entries whose
         * lines increase material stock.
         *
         * Purely additive. Existing products, sales and settings are untouched, and a user who
         * never opens the new section simply gets four empty tables. The foreign keys are
         * `SET NULL` so deleting a provider or material keeps old invoices readable through the
         * names snapshotted on each row.
         */
        internal val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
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
            }
        }

        /**
         * Adds [Product.favourite].
         *
         * A single `ALTER TABLE` with a non-null default, which is the safest shape SQLite offers:
         * every existing product becomes "not a favourite", so an upgrade never has a catalogue
         * that is suddenly all-starred, and no row is rewritten.
         *
         * SQLite stores a boolean as an INTEGER, hence the 0 rather than `false`.
         */
        internal val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `products` ADD COLUMN `favourite` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        /**
         * v11 added product recipes: which materials a product is made from, and how much of each.
         *
         * Purely additive, like the supplies migration before it. No existing table or column
         * changes, so an upgrade cannot lose a product, a sale or a purchase; a shop that never
         * opens the cost section simply has an empty table.
         *
         * The foreign keys mirror [ProductMaterial]: deleting a product drops its recipe (the
         * recipe is *of* that product and means nothing without it), while deleting a material
         * only nulls the reference, because the line snapshots the name and unit and must stay
         * readable as "this used a material that no longer exists".
         */
        internal val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `product_materials` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`productId` INTEGER NOT NULL, " +
                        "`materialId` INTEGER, " +
                        "`materialName` TEXT NOT NULL, " +
                        "`unit` TEXT NOT NULL, " +
                        "`customUnit` TEXT NOT NULL, " +
                        "`quantityMilli` INTEGER NOT NULL, " +
                        "FOREIGN KEY(`productId`) REFERENCES `products`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE, " +
                        "FOREIGN KEY(`materialId`) REFERENCES `materials`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE SET NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "`index_product_materials_productId_materialId` " +
                        "ON `product_materials` (`productId`, `materialId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_product_materials_materialId` " +
                        "ON `product_materials` (`materialId`)"
                )
            }
        }

        /**
         * v12 adds the multi-device sync envelope to every synced row, plus the four sync tables.
         *
         * Purely additive, exactly like every migration before it, and deliberately split in two:
         *
         *  - three columns on the ten synced tables — `uuid` (global identity, docs/SYNC.md §2),
         *    `at` (last change the record admits to, §5) and `dirty` (an unpushed local edit,
         *    §6.11). Each is `NOT NULL` with a default that describes history correctly: a row that
         *    predates sync has no uuid yet (backfilled on first launch by
         *    [com.example.stockapplication.data.StockRepository.assignMissingUuids], because SQLite
         *    cannot call a UUID generator from DDL — §3), never-admitted timestamp 0, and clean.
         *  - the sync tables: [SyncTombstone], [LocationStock], [SyncRequest], [SyncLocation].
         *
         * It deliberately creates no index on the new uuid columns: Room cannot express a partial
         * unique index (`WHERE uuid <> ''`), and its schema validation compares the index set
         * exactly, so such an index would make every upgraded database fail to open. A non-empty
         * uuid is unique because [SyncIds] mints it, and a duplicate would be a bug rather than
         * something a database constraint could repair.
         */
        internal val MIGRATION_11_12 = object : Migration(11, 12) {            override fun migrate(db: SupportSQLiteDatabase) {
                // Every table that holds a synced record. product_tags and material_entry_lines are
                // absent on purpose: they travel inside their parent record, not as their own rows.
                val syncedTables = arrayOf(
                    "products",
                    "categories",
                    "tags",
                    "promos",
                    "providers",
                    "materials",
                    "material_entries",
                    "product_materials",
                    "sales",
                    "sale_orders",
                )
                syncedTables.forEach { table ->
                    db.execSQL("ALTER TABLE `$table` ADD COLUMN `uuid` TEXT NOT NULL DEFAULT ''")
                    db.execSQL("ALTER TABLE `$table` ADD COLUMN `at` INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE `$table` ADD COLUMN `dirty` INTEGER NOT NULL DEFAULT 0")
                    // No index on uuid. A *partial* unique index cannot be expressed in Room's
                    // entity metadata, and Room validates the set of indices exactly, so creating
                    // one here would make every upgraded database fail its first open. Identity is
                    // minted by code (SyncIds) and duplicate uuids are a bug that a unique index
                    // could only turn into a failed insert, not prevent.
                }

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sync_tombstones` (" +
                        "`kind` TEXT NOT NULL, " +
                        "`uuid` TEXT NOT NULL, " +
                        "`at` INTEGER NOT NULL, " +
                        "`seq` INTEGER NOT NULL, " +
                        "`reason` TEXT NOT NULL DEFAULT '', " +
                        "`dirty` INTEGER NOT NULL DEFAULT 1, " +
                        "PRIMARY KEY(`kind`, `uuid`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_sync_tombstones_uuid` " +
                        "ON `sync_tombstones` (`uuid`)"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `location_stock` (" +
                        "`productUuid` TEXT NOT NULL, " +
                        "`locationId` TEXT NOT NULL, " +
                        "`quantity` INTEGER NOT NULL, " +
                        "`at` INTEGER NOT NULL, " +
                        "`seq` INTEGER NOT NULL, " +
                        "`reason` TEXT NOT NULL DEFAULT '', " +
                        "PRIMARY KEY(`productUuid`, `locationId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_location_stock_locationId` " +
                        "ON `location_stock` (`locationId`)"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sync_requests` (" +
                        "`uuid` TEXT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`targetUuid` TEXT NOT NULL, " +
                        "`fieldsJson` TEXT NOT NULL, " +
                        "`at` INTEGER NOT NULL, " +
                        "`seq` INTEGER NOT NULL, " +
                        "`deviceId` TEXT NOT NULL, " +
                        "`locationId` TEXT NOT NULL, " +
                        "`note` TEXT NOT NULL DEFAULT '', " +
                        "`resolved` INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(`uuid`))"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sync_locations` (" +
                        "`locationId` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`role` TEXT NOT NULL, " +
                        "`deviceId` TEXT NOT NULL DEFAULT '', " +
                        "`lastSeenAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`note` TEXT NOT NULL DEFAULT '', " +
                        "`payloadJson` TEXT NOT NULL DEFAULT '', " +
                        "PRIMARY KEY(`locationId`))"
                )
            }
        }

        /**
         * v13 separates catalogue dirtiness from stock dirtiness and finishes the sync envelope.
         *
         * The split is the whole point: on a sub a count change must travel as stock, not as a
         * proposal to rewrite the catalogue, and a rename must not look like a stock push
         * (docs/SYNC.md §6.11). Adding the three flags to `products` (rather than keeping them in
         * preferences) keeps them in the same transaction as the count itself, so a crash cannot
         * leave the two disagreeing.
         *
         * It also fills the two gaps v12 deliberately left: a purchase line needs its own identity
         * to cross the hub (it is a catalogue row in the rev vocabulary), and an order needs to
         * remember which location rang it up. Both are additive with defaults.
         */
        internal val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `products` ADD COLUMN `stockSeq` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `products` ADD COLUMN `stockAt` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `products` ADD COLUMN `stockDirty` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `products` ADD COLUMN `imageHash` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `sale_orders` ADD COLUMN `locationId` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `material_entry_lines` ADD COLUMN `uuid` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `material_entry_lines` ADD COLUMN `at` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `material_entry_lines` ADD COLUMN `dirty` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `sync_requests` ADD COLUMN `dirty` INTEGER NOT NULL DEFAULT 0")
                // Drop the partial unique indices an earlier v12 build created; Room's schema
                // validation cannot describe a partial index, so their presence would stop the
                // upgraded database from opening. Nothing depends on them for correctness.
                listOf(
                    "products", "categories", "tags", "promos", "providers", "materials",
                    "material_entries", "product_materials", "sales", "sale_orders",
                ).forEach { table ->
                    db.execSQL("DROP INDEX IF EXISTS `idx_${table}_uuid`")
                }
                db.execSQL("DROP INDEX IF EXISTS `idx_material_entry_lines_uuid`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sync_images` (" +
                        "`hash` TEXT NOT NULL, " +
                        "`ext` TEXT NOT NULL DEFAULT 'jpg', " +
                        "`bytes` INTEGER NOT NULL DEFAULT 0, " +
                        "`at` INTEGER NOT NULL DEFAULT 0, " +
                        "`seq` INTEGER NOT NULL DEFAULT 0, " +
                        "`dirty` INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(`hash`))"
                )
            }
        }

        /**
         * v14 adds the shared-stock event ledger.
         *
         * The table is additive: existing products keep their quantity and v13 databases open
         * unchanged. The first sync after upgrade migrates the old per-location rows into one
         * pool; this migration only creates the storage.
         */
        internal val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `stock_events` (" +
                        "`uuid` TEXT NOT NULL, " +
                        "`productUuid` TEXT NOT NULL, " +
                        "`poolId` TEXT NOT NULL, " +
                        "`delta` INTEGER NOT NULL, " +
                        "`reason` TEXT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`baseSeq` INTEGER NOT NULL, " +
                        "`baseAt` INTEGER NOT NULL, " +
                        "`deviceId` TEXT NOT NULL, " +
                        "`sourceUuid` TEXT NOT NULL, " +
                        "`at` INTEGER NOT NULL, " +
                        "`seq` INTEGER NOT NULL, " +
                        "`dirty` INTEGER NOT NULL, " +
                        "`conflicted` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`uuid`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_stock_events_productUuid` ON `stock_events` (`productUuid`)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_stock_events_poolId_productUuid` " +
                        "ON `stock_events` (`poolId`, `productUuid`)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_stock_events_dirty` ON `stock_events` (`dirty`)")
            }
        }

        /** v15 adds trade-show events, their costs and the optional event tag on orders. */
        internal val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `events` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`startAt` INTEGER NOT NULL, " +
                        "`endAt` INTEGER NOT NULL, " +
                        "`place` TEXT NOT NULL, " +
                        "`notes` TEXT NOT NULL, " +
                        "`archived` INTEGER NOT NULL, " +
                        "`uuid` TEXT NOT NULL, " +
                        "`at` INTEGER NOT NULL, " +
                        "`dirty` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `event_costs` (" +
                        "`uuid` TEXT NOT NULL, " +
                        "`eventUuid` TEXT NOT NULL, " +
                        "`label` TEXT NOT NULL, " +
                        "`amountCents` INTEGER NOT NULL, " +
                        "`spentAt` INTEGER NOT NULL, " +
                        "`note` TEXT NOT NULL, " +
                        "`deviceId` TEXT NOT NULL, " +
                        "`at` INTEGER NOT NULL, " +
                        "`seq` INTEGER NOT NULL, " +
                        "`dirty` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`uuid`))"
                )
                db.execSQL("ALTER TABLE `sale_orders` ADD COLUMN `eventUuid` TEXT NOT NULL DEFAULT ''")
            }
        }

        fun get(context: Context): StockDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    StockDatabase::class.java,
                    "stock.db"
                )
                    // v2 added the sale_orders table and Sale.orderId; v4 added Product.imagePath;
                    // v5 added SaleOrder.cardFeeFixedCents; v6 added SaleOrder.note; v7 added the
                    // promos table and the promo columns on sale_orders; v8 added the tags and
                    // product_tags tables; v9 added providers, materials and purchase entries;
                    // v10 added Product.favourite; v11 added the product_materials recipe table;
                    // v12 added the sync envelope (uuid/at/dirty) and the sync tables; v13 split
                    // stock dirtiness from catalogue dirtiness and added the image index.
                    // All changes are additive with defaults, so dropping and rebuilding would
                    // lose history; fall back to destructive migration only if an older,
                    // incompatible schema is found.
                    .addMigrations(
                        MIGRATION_4_5,
                        MIGRATION_5_6,
                        MIGRATION_6_7,
                        MIGRATION_7_8,
                        MIGRATION_8_9,
                        MIGRATION_9_10,
                        MIGRATION_10_11,
                        MIGRATION_11_12,
                        MIGRATION_12_13,
                        MIGRATION_13_14,
                        MIGRATION_14_15,
                    )
                    .fallbackToDestructiveMigration(dropAllTables = false)
                    .build().also { instance = it }
            }
    }
}

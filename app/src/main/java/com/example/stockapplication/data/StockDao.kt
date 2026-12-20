package com.example.stockapplication.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface StockDao {

    @Query("SELECT * FROM products ORDER BY name COLLATE NOCASE ASC")
    fun observeProducts(): Flow<List<Product>>

    // ---- Promos ------------------------------------------------------------

    /**
     * Every promo, newest id last.
     *
     * Not filtered by date or `enabled` here: the list screen needs to show expired and switched
     * off promos too, and the cart filters through [PromoEngine] which owns that policy. Filtering
     * in SQL would put the rule in two places.
     */
    @Query("SELECT * FROM promos ORDER BY id ASC")
    fun observePromos(): Flow<List<Promo>>

    @Query("SELECT * FROM promos")
    suspend fun snapshotPromos(): List<Promo>

    @Query("SELECT * FROM promos WHERE id = :id")
    suspend fun findPromo(id: Long): Promo?

    @Insert
    suspend fun insertPromoRecord(promo: Promo): Long

    /** Creates a promo, stamping its sync envelope (docs/SYNC.md §6.11). */
    suspend fun insertPromo(promo: Promo): Long =
        insertPromoRecord(
            promo.copy(
                uuid = promo.uuid.ifBlank { SyncIds.recordUuid() },
                at = System.currentTimeMillis(),
                dirty = 1,
            )
        )

    @Update
    suspend fun updatePromoRecord(promo: Promo)

    /** Writes a promo, keeping its uuid and re-stamping `at`/`dirty`. */
    suspend fun updatePromo(promo: Promo) = updatePromoRecord(
        promo.copy(at = System.currentTimeMillis(), dirty = 1)
    )

    @Delete
    suspend fun deletePromoRecord(promo: Promo)

    /** Deletes a promo and mirrors the delete into a tombstone in the same transaction (§7.1). */
    @Transaction
    suspend fun deletePromo(promo: Promo) {
        writeTombstone(SyncKinds.PROMO, promo.uuid)
        deletePromoRecord(promo)
    }

    /**
     * Removes every reference to a category from the promos that target it.
     *
     * Called when a category is deleted. The promo is **disabled rather than deleted**: the
     * cashier wrote it, and silently vanishing a discount is worse than a promo that is visibly
     * off and can be repointed at another category. The touched rows are re-stamped dirty.
     */
    @Query(
        "UPDATE promos SET enabled = 0, at = :now, dirty = 1 WHERE categoryId = :categoryId"
    )
    suspend fun disablePromosForCategory(categoryId: Long, now: Long = System.currentTimeMillis())


    // ---- Categories --------------------------------------------------------

    @Query("SELECT * FROM categories ORDER BY name COLLATE NOCASE ASC")
    fun observeCategories(): Flow<List<Category>>

    @Query("SELECT * FROM categories WHERE name = :name COLLATE NOCASE LIMIT 1")
    suspend fun findCategoryByName(name: String): Category?

    @Insert
    suspend fun insertCategoryRecord(category: Category): Long

    /** Creates a category, stamping its sync envelope (§6.11). */
    suspend fun insertCategory(category: Category): Long = insertCategoryRecord(
        category.copy(
            uuid = category.uuid.ifBlank { SyncIds.recordUuid() },
            at = System.currentTimeMillis(),
            dirty = 1,
        )
    )

    /**
     * Renames a category in place.
     *
     * `name` is UNIQUE, so renaming onto a name another category already holds throws rather than
     * merging the two buckets. Callers check for the clash first — see
     * `StockRepository.renameCategory` — so the constraint is a backstop, not the error path.
     *
     * The id is left alone, which is the whole point: products reference the category by id, so
     * they follow the rename without being touched. The rename re-stamps the row dirty.
     */
    @Query("UPDATE categories SET name = :name, at = :now, dirty = 1 WHERE id = :categoryId")
    suspend fun renameCategoryRow(
        categoryId: Long,
        name: String,
        now: Long = System.currentTimeMillis(),
    )

    /** Nulls the category on its products; those rows are real edits and are re-stamped. */
    @Query("UPDATE products SET categoryId = NULL, at = :now, dirty = 1 WHERE categoryId = :categoryId")
    suspend fun clearCategoryFromProducts(categoryId: Long, now: Long = System.currentTimeMillis())

    @Query("SELECT uuid FROM categories WHERE id = :categoryId")
    suspend fun findCategoryUuid(categoryId: Long): String?

    @Query("DELETE FROM categories WHERE id = :categoryId")
    suspend fun deleteCategoryRow(categoryId: Long)

    /**
     * Deletes a category, leaving its products in inventory as uncategorised.
     *
     * Deleting the products themselves would silently destroy stock records, so the references are
     * nulled first and both steps run in one transaction. The category itself is a synced row, so
     * its uuid is mirrored into a tombstone before the row goes.
     */
    @Transaction
    suspend fun deleteCategory(categoryId: Long) {
        val now = System.currentTimeMillis()
        clearCategoryFromProducts(categoryId, now)
        disablePromosForCategory(categoryId, now)
        writeTombstone(SyncKinds.CATEGORY, findCategoryUuid(categoryId) ?: "", now)
        deleteCategoryRow(categoryId)
    }

    // ---- Tags --------------------------------------------------------------
    //
    // The optional second classification. All of it works whether or not the feature is switched
    // on: `tagsEnabled` is a view setting, so the rows must exist and round-trip through a backup
    // even on a device that is not currently showing them.

    @Query("SELECT * FROM tags ORDER BY name COLLATE NOCASE ASC")
    fun observeTags(): Flow<List<Tag>>

    @Query("SELECT * FROM tags")
    suspend fun snapshotTags(): List<Tag>

    @Query("SELECT * FROM tags WHERE name = :name COLLATE NOCASE LIMIT 1")
    suspend fun findTagByName(name: String): Tag?

    @Insert
    suspend fun insertTagRecord(tag: Tag): Long

    /** Creates a tag, stamping its sync envelope (§6.11). */
    suspend fun insertTag(tag: Tag): Long = insertTagRecord(
        tag.copy(
            uuid = tag.uuid.ifBlank { SyncIds.recordUuid() },
            at = System.currentTimeMillis(),
            dirty = 1,
        )
    )

    /**
     * Renames a tag in place, leaving its assignments alone.
     *
     * Same contract as [renameCategoryRow]: `name` is UNIQUE, so a clash throws and the caller is
     * expected to have checked first. The rename re-stamps the tag dirty.
     */
    @Query("UPDATE tags SET name = :name, at = :now, dirty = 1 WHERE id = :tagId")
    suspend fun renameTagRow(tagId: Long, name: String, now: Long = System.currentTimeMillis())

    @Query("SELECT uuid FROM tags WHERE id = :tagId")
    suspend fun findTagUuid(tagId: Long): String?

    @Query("DELETE FROM tags WHERE id = :tagId")
    suspend fun deleteTagRow(tagId: Long)

    @Query("DELETE FROM product_tags WHERE tagId = :tagId")
    suspend fun clearTagAssignments(tagId: Long)

    /**
     * Deletes a tag and every assignment of it.
     *
     * The products themselves are untouched — a tag is a label, not a container, so removing it
     * must never remove stock. The explicit `clearTagAssignments` is belt-and-braces: the foreign
     * key cascades, but relying on it would make the delete behave differently on a database built
     * before the cascade existed. The tag is a synced row, so it gets a tombstone first.
     */
    @Transaction
    suspend fun deleteTag(tagId: Long) {
        val now = System.currentTimeMillis()
        writeTombstone(SyncKinds.TAG, findTagUuid(tagId) ?: "", now)
        clearTagAssignments(tagId)
        deleteTagRow(tagId)
    }

    /** Every assignment, for building the product→tags map the UI needs. */
    @Query("SELECT * FROM product_tags")
    fun observeProductTags(): Flow<List<ProductTag>>

    @Query("SELECT * FROM product_tags")
    suspend fun snapshotProductTags(): List<ProductTag>

    @Query("SELECT * FROM product_tags WHERE productId = :productId")
    suspend fun tagsForProduct(productId: Long): List<ProductTag>

    @Insert
    suspend fun insertProductTag(productTag: ProductTag)

    @Query("DELETE FROM product_tags WHERE productId = :productId")
    suspend fun clearTagsForProduct(productId: Long)

    /**
     * Replaces a product's whole tag set in one transaction.
     *
     * Replace rather than diff: the editor submits the complete selection, and computing the delta
     * would mean reading the old set inside the transaction for no benefit. Both statements run
     * together so no reader can observe a product that briefly has no tags at all. The owning
     * product is a synced record whose `tagUuids` just changed, so it is re-stamped dirty.
     */
    @Transaction
    suspend fun setTagsForProduct(productId: Long, tagIds: Collection<Long>) {
        val productUuid = findById(productId)?.uuid.orEmpty()
        val removed = if (productUuid.isBlank()) emptyList() else tagsForProduct(productId)
            .filter { it.tagId !in tagIds }
            .mapNotNull { link -> findTagUuid(link.tagId)?.takeIf { it.isNotBlank() }?.let { "$productUuid|$it" } }
        clearTagsForProduct(productId)
        // `distinct` guards the composite primary key: submitting the same id twice would abort
        // the transaction rather than silently de-duplicating.
        tagIds.distinct().forEach { tagId ->
            insertProductTag(ProductTag(productId = productId, tagId = tagId))
        }
        /* A link has no row to update, so its removal is the one change a merge cannot infer from
           the surviving set. Mirror it into a tombstone (the pair is the link's identity), which
           hides it locally and becomes a delete request on a sub (docs/SYNC.md §6.14). */
        removed.forEach { writeTombstone("productTag", it) }
        stampProductEdited(productId)
    }

    @Query("SELECT * FROM products WHERE id = :id")
    fun observeProduct(id: Long): Flow<Product?>

    @Query("SELECT * FROM products WHERE barcode = :barcode LIMIT 1")
    suspend fun findByBarcode(barcode: String): Product?

    @Query("SELECT * FROM products WHERE id = :id")
    suspend fun findById(id: Long): Product?

    @Insert
    suspend fun insertProductRecord(product: Product): Long

    /**
     * Creates a product, assigning a uuid if it has none and marking it dirty and now (§6.11).
     * The uuid is generated here rather than in DDL because SQLite cannot call a UUID generator
     * from a migration (docs/SYNC.md §3).
     */
    @Transaction
    suspend fun insertProduct(product: Product): Long {
        val now = System.currentTimeMillis()
        val prepared = product.copy(
            uuid = product.uuid.ifBlank { SyncIds.recordUuid() },
            at = now,
            dirty = 1,
        )
        val id = insertProductRecord(prepared)
        /* Opening balance: a new shelf starts its own event history, so every later delta has a
           zero point to sum from. A zero quantity needs no event. */
        recordStockEvent(
            product = prepared.copy(id = id),
            delta = prepared.quantity,
            reason = "opening",
            now = now,
        )
        return id
    }

    @Update
    suspend fun updateProductRecord(product: Product)

    /**
     * Writes a product, re-stamping only the side that actually changed.
     *
     * Catalogue and stock are separate facts about one row (docs/SYNC.md §6.11). Comparing the
     * incoming row with the stored one here — inside the same transaction — means every existing
     * caller keeps working unchanged while a quantity change sets `stockDirty` (and never mints a
     * catalogue request on a sub), and a rename sets `dirty` (and never looks like a stock push).
     */
    @Transaction
    suspend fun updateProduct(product: Product) {
        val existing = findById(product.id)
        val now = System.currentTimeMillis()
        val catalogChanged = existing == null || existing.catalogPart() != product.catalogPart()
        val stockChanged = existing == null || existing.quantity != product.quantity
        val next = product.copy(
            at = if (catalogChanged) now else product.at,
            dirty = if (catalogChanged) 1 else product.dirty,
            stockAt = if (stockChanged) now else product.stockAt,
            stockDirty = if (stockChanged) 1 else product.stockDirty,
            // A replaced photo has a new content hash; clear it so the sync pass re-hashes
            // rather than publishing the old picture under the new file's name.
            imageHash = if (existing != null && existing.imagePath != product.imagePath) "" else product.imageHash,
        )
        updateProductRecord(next)
        /* A quantity edit in the product form is a manual stocktake. Its base is the revision the
           row currently reflects, so a sale that landed since then is flagged instead of being
           silently overwritten. */
        if (existing != null && stockChanged) {
            recordStockEvent(
                product = next,
                delta = next.quantity - existing.quantity,
                reason = "stocktake",
                kind = StockEventKind.STOCKTAKE,
                baseSeq = existing.stockSeq,
                baseAt = existing.stockAt.takeIf { it > 0L } ?: existing.at,
                now = now,
            )
        }
    }

    /** A stock movement that must not re-stamp the catalogue side (sale, refund, restock). */
    private suspend fun updateProductStock(
        product: Product,
        reason: String,
        sourceUuid: String = "",
        now: Long = System.currentTimeMillis(),
    ) {
        val existing = findById(product.id) ?: return
        updateProductRecord(
            product.copy(
                stockAt = now,
                stockDirty = 1,
            )
        )
        recordStockEvent(
            product = product,
            delta = product.quantity - existing.quantity,
            reason = reason,
            sourceUuid = sourceUuid,
            now = now,
        )
    }

    /** The row minus the fields that belong to the other side of the stock/catalogue split. */
    private fun Product.catalogPart(): Product =
        copy(quantity = 0, at = 0L, dirty = 0, stockSeq = 0L, stockAt = 0L, stockDirty = 0)

    /** Marks a count change without touching the catalogue side (transfers, imports, tests). */
    @Query("UPDATE products SET stockAt = :now, stockDirty = 1 WHERE id = :productId")
    suspend fun stampProductStock(productId: Long, now: Long = System.currentTimeMillis())

    /** Clears the stock flag for the uuids one successful push committed. */
    @Query("UPDATE products SET stockDirty = 0, stockSeq = :seq WHERE uuid IN (:uuids)")
    suspend fun clearProductsStockDirty(uuids: List<String>, seq: Long)

    /** Marks the owning product dirty after a related write (tags, recipe) changed its record. */
    @Query("UPDATE products SET at = :now, dirty = 1 WHERE id = :productId")
    suspend fun stampProductEdited(productId: Long, now: Long = System.currentTimeMillis())

    @Delete
    suspend fun deleteProductRecord(product: Product)

    /**
     * Deletes a product and mirrors the delete into a tombstone in the same transaction.
     *
     * The product is a synced row; a delete is the one change a merge cannot infer from the
     * surviving rows, so its uuid is recorded in [SyncTombstone] before the row goes (§7.1). A row
     * that never acquired a uuid has nothing to record.
     */
    @Transaction
    suspend fun deleteProduct(product: Product) {
        recordStockEvent(product.copy(quantity = 0), -product.quantity, "delete")
        writeTombstone(SyncKinds.PRODUCT, product.uuid)
        deleteProductRecord(product)
    }

    /**
     * Stars or unstars a product.
     *
     * A targeted `UPDATE` rather than the `@Update`-of-a-copied-row pattern used elsewhere, because
     * those are read-modify-write and this is a single column: restocking from one screen while
     * starring from another would otherwise silently revert whichever write landed second. The
     * row is a synced record, so the query stamps `at`/`dirty` too.
     */
    @Query("UPDATE products SET favourite = :favourite, at = :now, dirty = 1 WHERE id = :id")
    suspend fun setFavouriteRow(id: Long, favourite: Boolean, now: Long)

    suspend fun setFavourite(id: Long, favourite: Boolean) =
        setFavouriteRow(id, favourite, System.currentTimeMillis())

    @Query("SELECT * FROM sales ORDER BY soldAt DESC")
    fun observeSales(): Flow<List<Sale>>

    @Query("SELECT * FROM sale_orders ORDER BY soldAt DESC")
    fun observeOrders(): Flow<List<SaleOrder>>

    /**
     * Every line item that belongs to a cart checkout, newest first.
     *
     * Legacy single-item sales (written before carts existed) carry an empty `orderId` and are
     * excluded — they have no order header to group under.
     */
    @Query("SELECT * FROM sales WHERE orderId != '' ORDER BY soldAt DESC")
    fun observeOrderLines(): Flow<List<Sale>>

    @Insert
    suspend fun insertOrderRecord(order: SaleOrder)

    /** Creates an order, stamping its sync envelope. Orders are append-only (§6.6). */
    suspend fun insertOrder(order: SaleOrder) = insertOrderRecord(
        order.copy(
            uuid = order.uuid.ifBlank { SyncIds.recordUuid() },
            at = System.currentTimeMillis(),
            dirty = 1,
        )
    )

    @Query("SELECT * FROM sale_orders WHERE orderId = :orderId")
    suspend fun findOrder(orderId: String): SaleOrder?

    @Query("SELECT * FROM sales ORDER BY soldAt DESC LIMIT :limit")
    fun observeRecentSales(limit: Int): Flow<List<Sale>>

    @Insert
    suspend fun insertSaleRecord(sale: Sale): Long

    /** Creates a sale line, stamping its sync envelope. Sale lines are append-only (§6.6). */
    suspend fun insertSale(sale: Sale): Long = insertSaleRecord(
        sale.copy(
            uuid = sale.uuid.ifBlank { SyncIds.recordUuid() },
            at = System.currentTimeMillis(),
            dirty = 1,
        )
    )

    @Query("SELECT * FROM sales WHERE id = :id")
    suspend fun findSale(id: Long): Sale?

    @Query("SELECT * FROM sales WHERE orderId = :orderId")
    suspend fun findSalesForOrder(orderId: String): List<Sale>

    @Delete
    suspend fun deleteSaleRecord(sale: Sale)

    /**
     * Drops a sale line.
     *
     * Deleting a synced row is mirrored into a tombstone in the same transaction (§7.1). Cancelling
     * a whole order additionally tombstones the [SaleOrder], which is what hides the ledger entry
     * everywhere (§6.6: a cancelled order is hidden by an order tombstone).
     */
    @Transaction
    suspend fun deleteSale(sale: Sale) {
        writeTombstone(SyncKinds.SALE, sale.uuid)
        deleteSaleRecord(sale)
    }

    /** Deletes an order header and mirrors the cancellation into an `order` tombstone. */
    @Transaction
    suspend fun deleteOrder(order: SaleOrder) {
        writeTombstone(SyncKinds.ORDER, order.uuid)
        deleteOrderRecord(order)
    }

    /**
     * Decrements the product's stock and records the sale atomically, so inventory and the
     * sales log can never drift apart.
     */
    @Transaction
    suspend fun completeSale(sale: Sale, allowNegative: Boolean = false): SaleResult {
        val product = findById(sale.productId) ?: return SaleResult.ProductNotFound
        if (!allowNegative && product.quantity < sale.quantity) {
            return SaleResult.InsufficientStock(product)
        }
        val updated = product.copy(quantity = product.quantity - sale.quantity)
        updateProductStock(updated, "sale", sale.uuid)
        insertSale(sale)
        return SaleResult.Success(updated)
    }

    /**
     * Records a whole cart as one order: every line's stock is decremented and its [Sale] row
     * written, plus the [SaleOrder] summary. All-or-nothing, so a partially-filled cart can never
     * leave inventory and the ledger disagreeing.
     */
    @Transaction
    suspend fun completeOrder(
        order: SaleOrder,
        lines: List<Sale>,
        allowNegative: Boolean = false,
    ): OrderResult {
        // Validate everything first — a failure halfway through must not consume stock.
        val products = mutableListOf<Product>()
        for (line in lines) {
            val product = findById(line.productId)
                ?: return OrderResult.ProductNotFound(line.productName)
            if (!allowNegative && product.quantity < line.quantity) {
                return OrderResult.InsufficientStock(product, line.quantity)
            }
            products += product
        }

        products.forEachIndexed { index, product ->
            val line = lines[index]
            updateProductStock(
                product.copy(quantity = product.quantity - line.quantity),
                "sale",
                line.uuid,
            )
            insertSale(line)
        }
        insertOrder(order)
        return OrderResult.Success(order)
    }

    /**
     * Reverses a sale: deletes it from the ledger and returns the units to inventory.
     * If the product itself was deleted in the meantime the stock cannot be restored, which is
     * reported through [CancelResult.ProductMissing] while the sale row is still removed.
     */
    @Transaction
    suspend fun cancelSale(saleId: Long): CancelResult {
        val sale = findSale(saleId) ?: return CancelResult.NotFound
        deleteSale(sale)
        val product = findById(sale.productId)
            ?: return CancelResult.ProductMissing(sale)
        val updated = product.copy(quantity = product.quantity + sale.quantity)
        updateProductStock(updated, "refund", sale.uuid)
        return CancelResult.Success(sale, updated)
    }

    /**
     * Voids every line of a cart sale at once and restores all its stock, so a refunded order
     * doesn't leave orphaned lines or half-restored inventory.
     *
     * The cancellation is a deletion of a synced [SaleOrder], so the order's uuid is mirrored into
     * a tombstone before its rows go (§1, §6.4: an `order` delete is any device's to make).
     */
    @Transaction
    suspend fun cancelOrder(orderId: String): Int {
        val lines = findSalesForOrder(orderId)
        lines.forEach { line ->
            deleteSale(line)
            findById(line.productId)?.let { product ->
                updateProductStock(
                    product.copy(quantity = product.quantity + line.quantity),
                    "refund",
                    line.uuid,
                )
            }
        }
        findOrder(orderId)?.let { order ->
            writeTombstone(SyncKinds.ORDER, order.uuid)
            deleteOrderRecord(order)
        }
        return lines.size
    }

    @Delete
    suspend fun deleteOrderRecord(order: SaleOrder)

    // ---- Providers ---------------------------------------------------------

    @Query(
        """
        SELECT p.id AS id, p.name AS name, p.phone AS phone,
               p.address AS address, p.notes AS notes,
               COUNT(e.entryId) AS entryCount,
               COALESCE(SUM(e.totalCents), 0) AS totalSpentCents
        FROM providers p
        LEFT JOIN material_entries e ON e.providerId = p.id
        GROUP BY p.id
        ORDER BY p.name COLLATE NOCASE ASC
        """
    )
    fun observeProviders(): Flow<List<ProviderSummary>>

    @Query("SELECT * FROM providers ORDER BY name COLLATE NOCASE ASC")
    suspend fun snapshotProviders(): List<Provider>

    @Query("SELECT * FROM providers WHERE id = :providerId")
    suspend fun findProvider(providerId: Long): Provider?

    @Query("SELECT * FROM providers WHERE name = :name COLLATE NOCASE LIMIT 1")
    suspend fun findProviderByName(name: String): Provider?

    @Insert
    suspend fun insertProviderRecord(provider: Provider): Long

    /** Creates a provider, stamping its sync envelope (§6.11). */
    suspend fun insertProvider(provider: Provider): Long = insertProviderRecord(
        provider.copy(
            uuid = provider.uuid.ifBlank { SyncIds.recordUuid() },
            at = System.currentTimeMillis(),
            dirty = 1,
        )
    )

    @Update
    suspend fun updateProviderRecord(provider: Provider)

    /** Writes a provider, keeping its uuid and re-stamping `at`/`dirty`. */
    suspend fun updateProvider(provider: Provider) = updateProviderRecord(
        provider.copy(at = System.currentTimeMillis(), dirty = 1)
    )

    /** Nulls the provider on its purchases; those rows are real edits and are re-stamped. */
    @Query(
        "UPDATE material_entries SET providerId = NULL, at = :now, dirty = 1 " +
            "WHERE providerId = :providerId"
    )
    suspend fun clearProviderFromEntries(
        providerId: Long,
        now: Long = System.currentTimeMillis(),
    )

    @Query("SELECT uuid FROM providers WHERE id = :providerId")
    suspend fun findProviderUuid(providerId: Long): String?

    @Query("DELETE FROM providers WHERE id = :providerId")
    suspend fun deleteProviderRow(providerId: Long)

    /**
     * Deletes a provider while leaving every purchase readable.
     *
     * The explicit `providerId = NULL` is belt-and-braces on top of the foreign key: it keeps the
     * behaviour identical on a database created before the cascade existed, and the name
     * snapshotted on each entry is what the UI actually shows. The provider is a synced row and
     * gets a tombstone before it goes.
     */
    @Transaction
    suspend fun deleteProvider(providerId: Long) {
        val now = System.currentTimeMillis()
        clearProviderFromEntries(providerId, now)
        writeTombstone(SyncKinds.PROVIDER, findProviderUuid(providerId) ?: "", now)
        deleteProviderRow(providerId)
    }

    // ---- Materials ---------------------------------------------------------

    /**
     * Materials with their derived last paid unit cost.
     *
     * The subquery orders by purchase date rather than line id, so backdating an entry correctly
     * becomes "the latest purchase" even though its row was inserted last.
     */
    @Query(
        """
        SELECT m.*,
               (SELECT l.unitCostCents
                FROM material_entry_lines l
                INNER JOIN material_entries e ON e.entryId = l.entryId
                WHERE l.materialId = m.id
                ORDER BY e.purchasedAt DESC, l.id DESC
                LIMIT 1) AS lastUnitCostCents
        FROM materials m
        ORDER BY m.name COLLATE NOCASE ASC
        """
    )
    fun observeMaterials(): Flow<List<MaterialRow>>

    @Query("SELECT * FROM materials ORDER BY name COLLATE NOCASE ASC")
    suspend fun snapshotMaterials(): List<Material>

    @Query("SELECT * FROM materials WHERE id = :materialId")
    suspend fun findMaterial(materialId: Long): Material?

    @Query("SELECT * FROM materials WHERE name = :name COLLATE NOCASE LIMIT 1")
    suspend fun findMaterialByName(name: String): Material?

    @Insert
    suspend fun insertMaterialRecord(material: Material): Long

    /** Creates a material, stamping its sync envelope (§6.11). */
    suspend fun insertMaterial(material: Material): Long = insertMaterialRecord(
        material.copy(
            uuid = material.uuid.ifBlank { SyncIds.recordUuid() },
            at = System.currentTimeMillis(),
            dirty = 1,
        )
    )

    @Update
    suspend fun updateMaterialRecord(material: Material)

    /** Writes a material, keeping its uuid and re-stamping `at`/`dirty`. */
    suspend fun updateMaterial(material: Material) = updateMaterialRecord(
        material.copy(at = System.currentTimeMillis(), dirty = 1)
    )

    /**
     * Sets a material's stock directly. A stock correction is a real edit to a synced record, so
     * the query stamps `at`/`dirty`.
     */
    @Query("UPDATE materials SET stock = :stock, at = :now, dirty = 1 WHERE id = :materialId")
    suspend fun setMaterialStockRow(materialId: Long, stock: Int, now: Long)

    suspend fun setMaterialStock(materialId: Long, stock: Int) =
        setMaterialStockRow(materialId, stock, System.currentTimeMillis())

    @Query("UPDATE material_entry_lines SET materialId = NULL WHERE materialId = :materialId")
    suspend fun clearMaterialFromEntryLines(materialId: Long)

    @Query("SELECT uuid FROM materials WHERE id = :materialId")
    suspend fun findMaterialUuid(materialId: Long): String?

    @Query("DELETE FROM materials WHERE id = :materialId")
    suspend fun deleteMaterialRow(materialId: Long)

    /** Deletes a material but keeps the name and unit snapshotted on past purchase lines. */
    @Transaction
    suspend fun deleteMaterial(materialId: Long) {
        val now = System.currentTimeMillis()
        clearMaterialFromEntryLines(materialId)
        writeTombstone(SyncKinds.MATERIAL, findMaterialUuid(materialId) ?: "", now)
        deleteMaterialRow(materialId)
    }

    @Query(
        """
        SELECT l.unitCostCents
        FROM material_entry_lines l
        INNER JOIN material_entries e ON e.entryId = l.entryId
        WHERE l.materialId = :materialId
        ORDER BY e.purchasedAt DESC, l.id DESC
        LIMIT 1
        """
    )
    suspend fun lastUnitCost(materialId: Long): Long?

    // ---- Product recipes ---------------------------------------------------
    //
    // Which materials a product is made from. Purely a costing model: nothing here changes stock
    // when a product is sold, and the cost of each line is derived at read time from the material's
    // most recent purchase rather than stored, so deleting or backdating an entry can never leave a
    // stale cost behind on a product.

    /**
     * A product's recipe with each line's current derived unit cost.
     *
     * The subquery repeats the ordering used by [observeMaterials] — newest `purchasedAt` first,
     * then newest line — so a backdated purchase does not silently become "the latest price".
     */
    @Query(
        """
        SELECT pm.*,
               (SELECT l.unitCostCents
                FROM material_entry_lines l
                INNER JOIN material_entries e ON e.entryId = l.entryId
                WHERE l.materialId = pm.materialId
                ORDER BY e.purchasedAt DESC, l.id DESC
                LIMIT 1) AS lastUnitCostCents
        FROM product_materials pm
        WHERE pm.productId = :productId
        ORDER BY pm.id ASC
        """
    )
    fun observeRecipe(productId: Long): Flow<List<ProductRecipeLine>>

    /**
     * Every recipe line in the shop, with its derived unit cost.
     *
     * One flow rather than one per product: the editor needs a single product's recipe while the
     * inventory list may want the cost of many, and a shop has tens of recipes, not thousands. The
     * caller groups by [ProductMaterial.productId].
     */
    @Query(
        """
        SELECT pm.*,
               (SELECT l.unitCostCents
                FROM material_entry_lines l
                INNER JOIN material_entries e ON e.entryId = l.entryId
                WHERE l.materialId = pm.materialId
                ORDER BY e.purchasedAt DESC, l.id DESC
                LIMIT 1) AS lastUnitCostCents
        FROM product_materials pm
        ORDER BY pm.productId ASC, pm.id ASC
        """
    )
    fun observeAllRecipes(): Flow<List<ProductRecipeLine>>

    @Query("SELECT * FROM product_materials ORDER BY productId ASC, id ASC")
    suspend fun snapshotProductMaterials(): List<ProductMaterial>

    @Query("DELETE FROM product_materials WHERE productId = :productId")
    suspend fun clearRecipeForProduct(productId: Long)

    @Insert
    suspend fun insertProductMaterialRecord(line: ProductMaterial): Long

    /** Creates a recipe line, stamping its sync envelope (§6.11). */
    suspend fun insertProductMaterial(line: ProductMaterial): Long = insertProductMaterialRecord(
        line.copy(
            uuid = line.uuid.ifBlank { SyncIds.recordUuid() },
            at = System.currentTimeMillis(),
            dirty = 1,
        )
    )

    /**
     * Replaces a product's whole recipe in one transaction.
     *
     * Replace rather than diff, matching [setTagsForProduct]: the editor submits the complete
     * recipe, so there is no stale row to reconcile. Running both statements together means no
     * reader can observe a product that briefly has no recipe and therefore no cost. Recipes travel
     * inside the product record (§5), so the owning product is re-stamped dirty with its new lines.
     */
    @Transaction
    suspend fun setRecipeForProduct(productId: Long, lines: List<ProductMaterial>) {
        clearRecipeForProduct(productId)
        // Ids are ignored on insert: these are rows the editor built, not stored ones, and letting
        // a stale id through would collide with the autoincrement primary key.
        lines.forEach { insertProductMaterial(it.copy(id = 0L, productId = productId)) }
        stampProductEdited(productId)
    }

    // ---- Material entries --------------------------------------------------

    @Query("SELECT * FROM material_entries ORDER BY purchasedAt DESC, entryId DESC")
    fun observeMaterialEntries(): Flow<List<MaterialEntry>>

    /**
     * Purchases with their lines, newest first.
     *
     * The supplies lists are small (a shop records tens of purchases a month, not thousands), so
     * loading the lines alongside the headers costs little and lets the detail screen open without
     * a second asynchronous lookup.
     */
    @Transaction
    @Query("SELECT * FROM material_entries ORDER BY purchasedAt DESC, entryId DESC")
    fun observeMaterialEntriesWithLines(): Flow<List<MaterialEntryWithLines>>

    @Query(
        "SELECT * FROM material_entries WHERE providerId = :providerId " +
            "ORDER BY purchasedAt DESC, entryId DESC"
    )
    fun observeMaterialEntriesForProvider(providerId: Long): Flow<List<MaterialEntry>>

    @Transaction
    @Query("SELECT * FROM material_entries WHERE entryId = :entryId")
    fun observeMaterialEntry(entryId: String): Flow<MaterialEntryWithLines?>

    @Query("SELECT * FROM material_entries WHERE entryId = :entryId")
    suspend fun findMaterialEntry(entryId: String): MaterialEntry?

    @Query("SELECT * FROM material_entry_lines WHERE entryId = :entryId ORDER BY id ASC")
    suspend fun findMaterialEntryLines(entryId: String): List<MaterialEntryLine>

    @Query("SELECT * FROM material_entries")
    suspend fun snapshotMaterialEntries(): List<MaterialEntry>

    @Query("SELECT * FROM material_entry_lines")
    suspend fun snapshotMaterialEntryLines(): List<MaterialEntryLine>

    @Insert
    suspend fun insertMaterialEntryRecord(entry: MaterialEntry)

    /** Creates a purchase, stamping its sync envelope. The uuid is assigned even though the
     * business key is [MaterialEntry.entryId], because two devices can mint the same entryId. */
    suspend fun insertMaterialEntry(entry: MaterialEntry) = insertMaterialEntryRecord(
        entry.copy(
            uuid = entry.uuid.ifBlank { SyncIds.recordUuid() },
            at = System.currentTimeMillis(),
            dirty = 1,
        )
    )

    @Insert
    suspend fun insertMaterialEntryLineRecord(line: MaterialEntryLine): Long

    /** Creates a purchase line, stamping its sync envelope (§6.11). */
    suspend fun insertMaterialEntryLine(line: MaterialEntryLine): Long = insertMaterialEntryLineRecord(
        line.copy(
            uuid = line.uuid.ifBlank { SyncIds.recordUuid() },
            at = System.currentTimeMillis(),
            dirty = 1,
        )
    )

    @Query("DELETE FROM material_entry_lines WHERE entryId = :entryId")
    suspend fun deleteMaterialEntryLines(entryId: String)

    @Query("DELETE FROM material_entry_lines WHERE uuid = :uuid")
    suspend fun deleteMaterialEntryLineByUuid(uuid: String)

    @Delete
    suspend fun deleteMaterialEntryRecord(entry: MaterialEntry)

    /**
     * Records one purchase and increases each material's stock, all-or-nothing.
     *
     * Every validation happens before the first write: a duplicate line, a vanished material or a
     * negative cost must not leave a half-written invoice with some stock already added.
     */
    @Transaction
    suspend fun recordMaterialEntry(
        entryId: String,
        providerId: Long,
        purchasedAt: Long,
        reference: String = "",
        note: String = "",
        lines: List<NewMaterialLine>,
    ): RecordEntryResult {
        if (lines.isEmpty()) return RecordEntryResult.Empty
        val provider = findProvider(providerId) ?: return RecordEntryResult.ProviderNotFound

        val seen = HashSet<Long>()
        var totalCents = 0L
        val prepared = ArrayList<PreparedMaterialLine>(lines.size)
        for (line in lines) {
            val material = findMaterial(line.materialId)
                ?: return RecordEntryResult.MaterialNotFound(line.materialId)
            if (!seen.add(material.id)) {
                return RecordEntryResult.DuplicateMaterial(material.name)
            }
            if (line.quantity <= 0 || line.unitCostCents < 0L) {
                return RecordEntryResult.InvalidLine(
                    materialName = material.name,
                    quantity = line.quantity,
                    unitCostCents = line.unitCostCents,
                )
            }
            if (line.unitCostCents != 0L &&
                line.quantity.toLong() > Long.MAX_VALUE / line.unitCostCents
            ) {
                return RecordEntryResult.TotalTooLarge
            }
            if (line.unitCostCents != 0L &&
                line.quantity.toLong() > Long.MAX_VALUE / line.unitCostCents
            ) {
                return RecordEntryResult.TotalTooLarge
            }
            val lineTotal = line.quantity.toLong() * line.unitCostCents
            if (lineTotal > Long.MAX_VALUE - totalCents) {
                return RecordEntryResult.TotalTooLarge
            }
            if (line.quantity > Int.MAX_VALUE - material.stock) {
                return RecordEntryResult.StockTooLarge(material.name)
            }
            totalCents += lineTotal
            prepared += PreparedMaterialLine(material, line.quantity, line.unitCostCents)
        }

        val entry = MaterialEntry(
            entryId = entryId,
            providerId = provider.id,
            providerName = provider.name,
            purchasedAt = purchasedAt,
            reference = reference.trim(),
            note = note.trim(),
            totalCents = totalCents,
            lineCount = prepared.size,
        )
        insertMaterialEntry(entry)
        for (line in prepared) {
            insertMaterialEntryLine(
                MaterialEntryLine(
                    entryId = entry.entryId,
                    materialId = line.material.id,
                    materialName = line.material.name,
                    unit = line.material.unit,
                    customUnit = line.material.customUnit,
                    quantity = line.quantity,
                    unitCostCents = line.unitCostCents,
                )
            )
            updateMaterial(
                line.material.copy(stock = line.material.stock + line.quantity)
            )
        }
        return RecordEntryResult.Success(entry)
    }

    /**
     * Deletes a purchase and reverses exactly the stock it added.
     *
     * Blocked when a material no longer holds enough units, because that purchase has already been
     * consumed. Nothing is written in that case — not even the lines — so the user can retry after
     * correcting the stock. A successful delete mirrors the purchase uuid into a tombstone, since a
     * material entry is a synced row.
     */
    @Transaction
    suspend fun deleteMaterialEntry(entryId: String): DeleteEntryResult {
        val entry = findMaterialEntry(entryId) ?: return DeleteEntryResult.NotFound
        val lines = findMaterialEntryLines(entryId)

        val quantities = LinkedHashMap<Long, Int>()
        for (line in lines) {
            val materialId = line.materialId ?: continue
            quantities[materialId] = (quantities[materialId] ?: 0) + line.quantity
        }

        for ((materialId, requested) in quantities) {
            val material = findMaterial(materialId) ?: continue
            if (material.stock < requested) {
                return DeleteEntryResult.InsufficientStock(
                    materialName = material.name,
                    available = material.stock,
                    requested = requested,
                )
            }
        }

        for ((materialId, requested) in quantities) {
            val material = findMaterial(materialId) ?: continue
            updateMaterial(material.copy(stock = material.stock - requested))
        }
        deleteMaterialEntryLines(entryId)
        writeTombstone(SyncKinds.MATERIAL_ENTRY, entry.uuid)
        deleteMaterialEntryRecord(entry)
        return DeleteEntryResult.Success(entry)
    }

    // ---- Sync envelope helpers --------------------------------------------

    /**
     * Records a synced row's deletion in [SyncTombstone] so it flows up to the hub.
     *
     * A row that has not acquired a uuid yet (a legacy row the backfill has not reached) has no
     * global identity to tombstone, so the write is skipped. Uses `dirty = 1` and `seq = 0`: the
     * delete is unsent work the engine will carry in its next rev (§7.1). `INSERT OR REPLACE` keeps
     * it idempotent — deleting the same uuid twice does not abort the surrounding transaction.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTombstone(tombstone: SyncTombstone)

    private suspend fun writeTombstone(kind: String, uuid: String, at: Long) {
        if (uuid.isBlank()) return
        insertTombstone(
            SyncTombstone(
                kind = kind,
                uuid = uuid,
                at = at,
                seq = 0L,
                reason = "deleted",
                dirty = 1,
            )
        )
    }

    private suspend fun writeTombstone(kind: String, uuid: String) =
        writeTombstone(kind, uuid, System.currentTimeMillis())

    // ---- Sync tables: tombstones, stock, requests, locations --------------

    @Query("SELECT * FROM sync_tombstones ORDER BY kind ASC, at ASC")
    fun observeTombstones(): Flow<List<SyncTombstone>>

    @Query("SELECT * FROM sync_tombstones")
    suspend fun getTombstones(): List<SyncTombstone>

    @Query("DELETE FROM sync_tombstones WHERE at < :at")
    suspend fun deleteTombstonesOlderThan(at: Long)

    @Query("SELECT * FROM location_stock ORDER BY productUuid ASC, locationId ASC")
    fun observeLocationStock(): Flow<List<LocationStock>>

    @Query("SELECT * FROM location_stock")
    suspend fun getLocationStock(): List<LocationStock>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLocationStock(rows: List<LocationStock>)

    @Query("DELETE FROM location_stock WHERE locationId = :locationId")
    suspend fun deleteLocationStockFor(locationId: String)

    @Query("SELECT * FROM sync_requests ORDER BY at DESC, uuid ASC")
    fun observeRequests(): Flow<List<SyncRequest>>

    @Query("SELECT * FROM sync_requests")
    suspend fun getRequests(): List<SyncRequest>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRequest(request: SyncRequest)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRequests(requests: List<SyncRequest>)

    @Query("UPDATE sync_requests SET resolved = :resolved WHERE uuid = :uuid")
    suspend fun markRequestResolved(uuid: String, resolved: Int)

    @Query("SELECT * FROM sync_locations ORDER BY locationId ASC")
    fun observeSyncLocations(): Flow<List<SyncLocation>>

    @Query("SELECT * FROM sync_locations")
    suspend fun getAllSyncLocations(): List<SyncLocation>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSyncLocations(locations: List<SyncLocation>)

    @Query("DELETE FROM sync_locations")
    suspend fun clearSyncLocations()

    // ---- Shared stock events ----------------------------------------------

    @Query("SELECT * FROM stock_events ORDER BY at ASC, uuid ASC")
    fun observeStockEvents(): Flow<List<StockEvent>>

    @Query("SELECT * FROM stock_events ORDER BY at ASC, uuid ASC")
    suspend fun snapshotStockEvents(): List<StockEvent>

    @Query("SELECT * FROM stock_events WHERE dirty = 1 ORDER BY at ASC, uuid ASC")
    suspend fun getDirtyStockEvents(): List<StockEvent>

    @Query("SELECT * FROM stock_events WHERE uuid = :uuid LIMIT 1")
    suspend fun findStockEvent(uuid: String): StockEvent?

    @Query("SELECT COUNT(*) FROM stock_events WHERE productUuid = :productUuid")
    suspend fun countStockEventsForProduct(productUuid: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStockEvent(event: StockEvent)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStockEvents(events: List<StockEvent>)

    @Query("UPDATE stock_events SET seq = CASE WHEN seq = 0 THEN :seq ELSE seq END, dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearStockEventsDirty(uuids: List<String>, seq: Long)

    @Query("UPDATE stock_events SET conflicted = :conflicted, dirty = 1 WHERE uuid = :uuid AND conflicted != :conflicted")
    suspend fun setStockEventConflicted(uuid: String, conflicted: Int)

    /**
     * Appends one signed stock movement and marks it dirty for the next push.
     *
     * The product row is updated by the caller in the same transaction; the event is the durable
     * merge record, the row is only the materialized view.
     */
    private suspend fun recordStockEvent(
        product: Product,
        delta: Int,
        reason: String,
        sourceUuid: String = "",
        kind: String = StockEventKind.DELTA,
        baseSeq: Long = 0L,
        baseAt: Long = 0L,
        now: Long = System.currentTimeMillis(),
    ) {
        if (delta == 0 || product.uuid.isBlank()) return
        val pool = StockPool.id.ifBlank { "local" }
        /* If the app is moving stock before the asynchronous opening-balance pass has run, the
           quantity before this movement is the missing zero point. Writing it first keeps the
           ledger complete and prevents the movement from looking like the whole count. */
        if (countStockEventsForProduct(product.uuid) == 0) {
            val before = product.quantity - delta
            if (before != 0) {
                upsertStockEvent(
                    StockEvent(
                        uuid = SyncIds.recordUuid(),
                        productUuid = product.uuid,
                        poolId = pool,
                        delta = before,
                        reason = "opening",
                        at = now,
                        dirty = 1,
                    )
                )
            }
        }
        upsertStockEvent(
            StockEvent(
                uuid = SyncIds.recordUuid(),
                productUuid = product.uuid,
                poolId = pool,
                delta = delta,
                reason = reason,
                kind = kind,
                baseSeq = baseSeq,
                baseAt = baseAt,
                at = now,
                seq = 0L,
                dirty = 1,
            )
        )
    }

    /**
     * Appends one shared-pool movement and updates the cached quantity.
     *
     * Used to drain an old transfer request under shared stock: the event is the durable record,
     * and [recordStockEvent] writes the missing opening balance first when the product has no
     * ledger yet, so the movement cannot look like the whole count.
     */
    @Transaction
    suspend fun appendSharedStockDelta(
        productUuid: String,
        delta: Int,
        reason: String,
        sourceUuid: String = "",
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val product = snapshotProducts().firstOrNull { it.uuid == productUuid } ?: return false
        recordStockEvent(product, delta, reason, sourceUuid, now = now)
        updateProductRecord(
            product.copy(
                quantity = product.quantity + delta,
                stockAt = now,
                stockDirty = 1,
            )
        )
        return true
    }

    /**
     * Gives every older product its opening balance in the shared ledger.
     *
     * v13 stores a quantity but has no movement history. The first launch after the upgrade writes
     * one opening event per product, which is what lets the shared-pool materializer rebuild the
     * current count from zero without inventing a second quantity. Idempotent: a product that
     * already has any event is left alone.
     */
    @Transaction
    suspend fun ensureOpeningStockEvents(now: Long = System.currentTimeMillis()) {
        val seen = snapshotStockEvents().mapTo(HashSet()) { it.productUuid }
        snapshotProducts().forEach { product ->
            if (product.uuid.isBlank() || product.uuid in seen || product.quantity == 0) return@forEach
            recordStockEvent(
                product = product,
                delta = product.quantity,
                reason = "opening",
                now = now,
            )
        }
    }

    @Query("DELETE FROM stock_events")
    suspend fun clearStockEvents()

    /**
     * Keeps the net local stock but rewrites it as opening balances in [poolId].
     *
     * The event uuids cannot simply be re-pointed: the hub may already know them from the old
     * pool, and an insert-if-absent event would be ignored. New uuids preserve the quantity and
     * start a clean history in the shared pool.
     */
    @Transaction
    suspend fun addLocalStockToSharedPool(
        poolId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        val sums = HashMap<String, Int>()
        snapshotStockEvents().forEach { event ->
            if (event.conflicted != 0) return@forEach
            sums[event.productUuid] = (sums[event.productUuid] ?: 0) + event.delta
        }
        clearStockEvents()
        sums.forEach { (productUuid, quantity) ->
            if (productUuid.isBlank() || quantity == 0) return@forEach
            upsertStockEvent(
                StockEvent(
                    uuid = SyncIds.recordUuid(),
                    productUuid = productUuid,
                    poolId = poolId,
                    delta = quantity,
                    reason = "join-add",
                    at = now,
                    seq = 0L,
                    dirty = 1,
                )
            )
        }
    }

    /**
     * Replaces the local movement history with one opening event per product.
     *
     * Used once, when a v2 per-location hub is converged into a shared pool. The caller has already
     * summed the synced location counts; [quantities] is that result, not the local product rows.
     */
    @Transaction
    suspend fun replaceStockEventsWithOpeningBalances(
        quantities: Map<String, Int>,
        poolId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        clearStockEvents()
        quantities.forEach { (productUuid, quantity) ->
            if (productUuid.isBlank() || quantity == 0) return@forEach
            upsertStockEvent(
                StockEvent(
                    uuid = SyncIds.recordUuid(),
                    productUuid = productUuid,
                    poolId = poolId,
                    delta = quantity,
                    reason = "migration",
                    at = now,
                    seq = 0L,
                    dirty = 1,
                )
            )
        }
    }

    // ---- Change tracking, per synced table (docs/SYNC.md §7.1) ------------
    //
    // The engine asks three things of each table: which rows still have no uuid (the backfill),
    // which are dirty since the last commit (the collector), and how to clear dirty after a
    // successful push. The deletes are keyed by uuid, not the device-local id, because a row can be
    // moved or renumbered by a restore but its uuid is stable across it. Each set is explicit per
    // table rather than a generic stringly-typed query, matching the rest of this DAO.

    @Query("SELECT * FROM products WHERE uuid = '' ORDER BY id ASC")
    suspend fun getProductsMissingUuid(): List<Product>

    /**
     * How many synced rows still have no uuid, across every table, in one read.
     *
     * The cheap guard [com.example.stockapplication.data.StockRepository.assignMissingUuids] checks
     * before doing any work: on the 99% of launches where nothing is missing this returns 0 without
     * touching a single row, so the one-off migration cost is paid once, on the first launch after
     * upgrade (docs/SYNC.md §3).
     */
    @Query(
        """
        SELECT (SELECT COUNT(*) FROM products WHERE uuid = '')
             + (SELECT COUNT(*) FROM categories WHERE uuid = '')
             + (SELECT COUNT(*) FROM tags WHERE uuid = '')
             + (SELECT COUNT(*) FROM promos WHERE uuid = '')
             + (SELECT COUNT(*) FROM providers WHERE uuid = '')
             + (SELECT COUNT(*) FROM materials WHERE uuid = '')
             + (SELECT COUNT(*) FROM material_entries WHERE uuid = '')
             + (SELECT COUNT(*) FROM product_materials WHERE uuid = '')
             + (SELECT COUNT(*) FROM material_entry_lines WHERE uuid = '')
             + (SELECT COUNT(*) FROM sales WHERE uuid = '')
             + (SELECT COUNT(*) FROM sale_orders WHERE uuid = '')
        """
    )
    suspend fun countRowsMissingUuid(): Int

    /**
     * How many local rows and queue entries still have to reach the hub.
     *
     * This decides whether the Sync badge says "changes waiting"; the exact number is not shown,
     * because a single checkout touches several rows (order, sale line, stock) and would look like
     * three separate edits. The Flow form updates the badge live; the suspend form is for tests
     * and one-shot reads.
     */
    @Query(
        """
        SELECT (SELECT COUNT(*) FROM products WHERE dirty = 1 OR stockDirty = 1)
             + (SELECT COUNT(*) FROM categories WHERE dirty = 1)
             + (SELECT COUNT(*) FROM tags WHERE dirty = 1)
             + (SELECT COUNT(*) FROM promos WHERE dirty = 1)
             + (SELECT COUNT(*) FROM providers WHERE dirty = 1)
             + (SELECT COUNT(*) FROM materials WHERE dirty = 1)
             + (SELECT COUNT(*) FROM material_entries WHERE dirty = 1)
             + (SELECT COUNT(*) FROM product_materials WHERE dirty = 1)
             + (SELECT COUNT(*) FROM material_entry_lines WHERE dirty = 1)
             + (SELECT COUNT(*) FROM sales WHERE dirty = 1)
             + (SELECT COUNT(*) FROM sale_orders WHERE dirty = 1)
             + (SELECT COUNT(*) FROM sync_requests WHERE dirty = 1)
             + (SELECT COUNT(*) FROM sync_tombstones WHERE dirty = 1)
             + (SELECT COUNT(*) FROM sync_images WHERE dirty = 1)
             + (SELECT COUNT(*) FROM stock_events WHERE dirty = 1)
        """
    )
    suspend fun countPendingChanges(): Int

    @Query(
        """
        SELECT (SELECT COUNT(*) FROM products WHERE dirty = 1 OR stockDirty = 1)
             + (SELECT COUNT(*) FROM categories WHERE dirty = 1)
             + (SELECT COUNT(*) FROM tags WHERE dirty = 1)
             + (SELECT COUNT(*) FROM promos WHERE dirty = 1)
             + (SELECT COUNT(*) FROM providers WHERE dirty = 1)
             + (SELECT COUNT(*) FROM materials WHERE dirty = 1)
             + (SELECT COUNT(*) FROM material_entries WHERE dirty = 1)
             + (SELECT COUNT(*) FROM product_materials WHERE dirty = 1)
             + (SELECT COUNT(*) FROM material_entry_lines WHERE dirty = 1)
             + (SELECT COUNT(*) FROM sales WHERE dirty = 1)
             + (SELECT COUNT(*) FROM sale_orders WHERE dirty = 1)
             + (SELECT COUNT(*) FROM sync_requests WHERE dirty = 1)
             + (SELECT COUNT(*) FROM sync_tombstones WHERE dirty = 1)
             + (SELECT COUNT(*) FROM sync_images WHERE dirty = 1)
             + (SELECT COUNT(*) FROM stock_events WHERE dirty = 1)
        """
    )
    fun observePendingChangeCount(): Flow<Int>

    @Query("SELECT * FROM products WHERE dirty = 1")
    suspend fun getDirtyProducts(): List<Product>

    @Query("UPDATE products SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearProductsDirty(uuids: List<String>)

    @Query("SELECT * FROM categories WHERE uuid = '' ORDER BY id ASC")
    suspend fun getCategoriesMissingUuid(): List<Category>

    @Query("SELECT * FROM categories WHERE dirty = 1")
    suspend fun getDirtyCategories(): List<Category>

    @Query("UPDATE categories SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearCategoriesDirty(uuids: List<String>)

    @Query("SELECT * FROM tags WHERE uuid = '' ORDER BY id ASC")
    suspend fun getTagsMissingUuid(): List<Tag>

    @Query("SELECT * FROM tags WHERE dirty = 1")
    suspend fun getDirtyTags(): List<Tag>

    @Query("UPDATE tags SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearTagsDirty(uuids: List<String>)

    @Query("SELECT * FROM promos WHERE uuid = '' ORDER BY id ASC")
    suspend fun getPromosMissingUuid(): List<Promo>

    @Query("SELECT * FROM promos WHERE dirty = 1")
    suspend fun getDirtyPromos(): List<Promo>

    @Query("UPDATE promos SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearPromosDirty(uuids: List<String>)

    @Query("SELECT * FROM providers WHERE uuid = '' ORDER BY id ASC")
    suspend fun getProvidersMissingUuid(): List<Provider>

    @Query("SELECT * FROM providers WHERE dirty = 1")
    suspend fun getDirtyProviders(): List<Provider>

    @Query("UPDATE providers SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearProvidersDirty(uuids: List<String>)

    @Query("SELECT * FROM materials WHERE uuid = '' ORDER BY id ASC")
    suspend fun getMaterialsMissingUuid(): List<Material>

    @Query("SELECT * FROM materials WHERE dirty = 1")
    suspend fun getDirtyMaterials(): List<Material>

    @Query("UPDATE materials SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearMaterialsDirty(uuids: List<String>)

    @Query("SELECT * FROM material_entries WHERE uuid = '' ORDER BY purchasedAt ASC, entryId ASC")
    suspend fun getMaterialEntriesMissingUuid(): List<MaterialEntry>

    @Query("SELECT * FROM material_entries WHERE dirty = 1")
    suspend fun getDirtyMaterialEntries(): List<MaterialEntry>

    @Query("UPDATE material_entries SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearMaterialEntriesDirty(uuids: List<String>)

    @Query("SELECT * FROM product_materials WHERE uuid = '' ORDER BY productId ASC, id ASC")
    suspend fun getProductMaterialsMissingUuid(): List<ProductMaterial>

    @Query("SELECT * FROM product_materials WHERE dirty = 1")
    suspend fun getDirtyProductMaterials(): List<ProductMaterial>

    @Query("UPDATE product_materials SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearProductMaterialsDirty(uuids: List<String>)

    @Query("SELECT * FROM material_entry_lines WHERE uuid = '' ORDER BY entryId ASC, id ASC")
    suspend fun getMaterialEntryLinesMissingUuid(): List<MaterialEntryLine>

    @Query("SELECT * FROM material_entry_lines WHERE dirty = 1")
    suspend fun getDirtyMaterialEntryLines(): List<MaterialEntryLine>

    @Query("UPDATE material_entry_lines SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearMaterialEntryLinesDirty(uuids: List<String>)

    @Query("SELECT * FROM sales WHERE uuid = '' ORDER BY id ASC")
    suspend fun getSalesMissingUuid(): List<Sale>

    @Query("SELECT * FROM sales WHERE dirty = 1")
    suspend fun getDirtySales(): List<Sale>

    @Query("UPDATE sales SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearSalesDirty(uuids: List<String>)

    @Query("SELECT * FROM sale_orders WHERE uuid = '' ORDER BY soldAt ASC, orderId ASC")
    suspend fun getSaleOrdersMissingUuid(): List<SaleOrder>

    @Query("SELECT * FROM sale_orders WHERE dirty = 1")
    suspend fun getDirtySaleOrders(): List<SaleOrder>

    @Query("UPDATE sale_orders SET dirty = 0 WHERE uuid IN (:uuids)")
    suspend fun clearSaleOrdersDirty(uuids: List<String>)

    /**
     * Clears `dirty` on exactly the listed uuids in one table.
     *
     * Dispatches to the per-table queries above; the `table` name is the Room table name. A push
     * clears only what it actually committed (§7.1), by uuid rather than by id so a row that a
     * restore renumbered is still matched.
     */
    @Transaction
    suspend fun clearDirty(table: String, uuids: List<String>) {
        if (uuids.isEmpty()) return
        when (table) {
            "products" -> clearProductsDirty(uuids)
            "categories" -> clearCategoriesDirty(uuids)
            "tags" -> clearTagsDirty(uuids)
            "promos" -> clearPromosDirty(uuids)
            "providers" -> clearProvidersDirty(uuids)
            "materials" -> clearMaterialsDirty(uuids)
            "material_entries" -> clearMaterialEntriesDirty(uuids)
            "product_materials" -> clearProductMaterialsDirty(uuids)
            "material_entry_lines" -> clearMaterialEntryLinesDirty(uuids)
            "sales" -> clearSalesDirty(uuids)
            "sale_orders" -> clearSaleOrdersDirty(uuids)
        }
    }

    /**
     * Deletes one synced row by its global uuid and mirrors the delete into a tombstone.
     *
     * The engine's local write-back runs against uuids (the ids the hub speaks), not the
     * device-local integers, so this is the delete the merge path uses. Unknown uuids are a no-op
     * except for the tombstone, which is still correct: a delete for something not held locally
     * should not resurrect it on a later pull.
     */
    @Transaction
    suspend fun deleteByUuid(table: String, uuid: String) {
        val kind = tombstoneKind(table) ?: return
        writeTombstone(kind, uuid)
        when (table) {
            "products" -> deleteProductByUuid(uuid)
            "categories" -> deleteCategoryByUuid(uuid)
            "tags" -> deleteTagByUuid(uuid)
            "promos" -> deletePromoByUuid(uuid)
            "events" -> deleteEventByUuid(uuid)
            "providers" -> deleteProviderByUuid(uuid)
            "materials" -> deleteMaterialByUuid(uuid)
            "material_entries" -> deleteMaterialEntryByUuid(uuid)
            "product_materials" -> deleteProductMaterialByUuid(uuid)
            "sales" -> deleteSaleByUuid(uuid)
            "sale_orders" -> deleteSaleOrderByUuid(uuid)
        }
    }

    @Query("DELETE FROM products WHERE uuid = :uuid")
    suspend fun deleteProductByUuid(uuid: String)

    @Query("DELETE FROM categories WHERE uuid = :uuid")
    suspend fun deleteCategoryByUuid(uuid: String)

    @Query("DELETE FROM tags WHERE uuid = :uuid")
    suspend fun deleteTagByUuid(uuid: String)

    @Query("DELETE FROM promos WHERE uuid = :uuid")
    suspend fun deletePromoByUuid(uuid: String)

    @Query("DELETE FROM providers WHERE uuid = :uuid")
    suspend fun deleteProviderByUuid(uuid: String)

    @Query("DELETE FROM materials WHERE uuid = :uuid")
    suspend fun deleteMaterialByUuid(uuid: String)

    @Query("DELETE FROM material_entries WHERE uuid = :uuid")
    suspend fun deleteMaterialEntryByUuid(uuid: String)

    @Query("DELETE FROM product_materials WHERE uuid = :uuid")
    suspend fun deleteProductMaterialByUuid(uuid: String)

    @Query("DELETE FROM sales WHERE uuid = :uuid")
    suspend fun deleteSaleByUuid(uuid: String)

    @Query("DELETE FROM sale_orders WHERE uuid = :uuid")
    suspend fun deleteSaleOrderByUuid(uuid: String)

    /** The tombstone kind for a table, or null when the table holds no synced rows. */
    private fun tombstoneKind(table: String): String? = when (table) {
        "products" -> SyncKinds.PRODUCT
        "categories" -> SyncKinds.CATEGORY
        "tags" -> SyncKinds.TAG
        "promos" -> SyncKinds.PROMO
        "events" -> SyncKinds.EVENT
        "providers" -> SyncKinds.PROVIDER
        "materials" -> SyncKinds.MATERIAL
        "material_entries" -> SyncKinds.MATERIAL_ENTRY
        "product_materials" -> SyncKinds.PRODUCT_MATERIAL
        "sales" -> SyncKinds.SALE
        "sale_orders" -> SyncKinds.ORDER
        else -> null
    }

    // ---- Full snapshot (JSON backup) ---------------------------------------

    @Query("SELECT * FROM categories")
    suspend fun snapshotCategories(): List<Category>

    @Query("SELECT * FROM products")
    suspend fun snapshotProducts(): List<Product>

    @Query("SELECT * FROM sale_orders")
    suspend fun snapshotOrders(): List<SaleOrder>

    @Query("SELECT * FROM sales")
    suspend fun snapshotSales(): List<Sale>

    /**
     * Every row of every table, read inside a single transaction.
     *
     * The transaction is the point: without it a sale committed between the product read and the
     * sales read would produce a backup whose `products[].quantity` disagrees with its own ledger,
     * and no amount of care in the serialiser could fix that afterwards.
     *
     * Sale rows carry an empty `orderId` when they predate carts; they are split out here rather
     * than filtered in the exporter, so the split can be unit-tested directly.
     *
     * The sync tables ride along so a backup is a complete statement of the shop, including work
     * the device has not yet pushed.
     *
     * @param appVersionName recorded for support/debugging only — a reader must never branch on it.
     * @param includePromos when true the promo rules are included, so a restore re-arms the
     *   discounts they describe. Off by default at the call site: a backup is usually a *record* of
     *   sales already made, and silently reviving live discounts on restore is not what someone
     *   expects from "restore my data".
     */
    @Transaction
    suspend fun snapshot(
        settings: AppSettings,
        appVersionName: String,
        includePromos: Boolean = false,
    ): DatabaseSnapshot {
        val sales = snapshotSales()
        return DatabaseSnapshot(
            schemaVersion = StockDatabase.SCHEMA_VERSION,
            appVersionName = appVersionName,
            categories = snapshotCategories(),
            products = snapshotProducts(),
            orders = snapshotOrders(),
            saleLines = sales.filter { it.orderId.isNotEmpty() },
            legacySales = sales.filter { it.orderId.isEmpty() },
            settings = settings,
            promos = if (includePromos) snapshotPromos() else emptyList(),
            // Tags are always exported, whatever the `tagsEnabled` setting says. The setting
            // decides whether *this* device shows them; the file is meant to be a complete copy
            // of the data, and dropping them would make a backup taken with the feature off
            // silently destroy the tags of a device that had it on.
            tags = snapshotTags(),
            productTags = snapshotProductTags(),
            providers = snapshotProviders(),
            materials = snapshotMaterials(),
            materialEntries = snapshotMaterialEntries(),
            materialEntryLines = snapshotMaterialEntryLines(),
            productMaterials = snapshotProductMaterials(),
            syncTombstones = getTombstones(),
            locationStock = getLocationStock(),
            syncRequests = getRequests(),
            syncLocations = getAllSyncLocations(),
            stockEvents = snapshotStockEvents(),
            events = snapshotEvents(),
            eventCosts = snapshotEventCosts(),
        )
    }

    // ---- Restore (JSON backup import) --------------------------------------

    /**
     * Writes a parsed backup into this database, all-or-nothing.
     *
     * **Every id is remapped.** The ids in the file are only meaningful inside that file; the
     * target already has rows and its autoincrement counters are elsewhere entirely. So categories
     * and products are inserted through the normal autoGenerate path and the old→new id mapping is
     * carried forward: `products[].categoryId` is translated through it, and every sale line is
     * rebuilt against the new product id. An order whose `orderId` already exists is merged into
     * the existing one by re-using the id — this is what makes importing the same file twice a
     * no-op rather than a duplicate ledger.
     *
     * A line whose product was not in the file (deleted before the export, or skipped as a
     * duplicate) cannot be inserted: `sales[].productId` is a foreign key. Those lines are dropped
     * and counted in [ImportResult.orphanedLines] instead of failing the whole restore.
     *
     * Restored records keep the file's `uuid`/`at` and are marked `dirty = 1`: a backup import is an
     * explicit statement that this is the shop's data, so it must be offered to the hub even
     * against a device that had never seen it (docs/SYNC.md §7.1).
     *
     * @param contents the parsed document, see [JsonImport.readBackup].
     * @param replace when true the four tables are emptied first, so the database ends up exactly
     *   as it was on the exporting device. When false the backup is merged into the existing data.
     */
    @Transaction
    suspend fun restore(contents: BackupContents, replace: Boolean): ImportResult {
        if (replace) {
            // Order matters only for foreign keys; categories and tags are free. The assignment
            // table goes before tags and products, and purchase lines before their entries,
            // materials and providers — the cascades would handle it, but clearing in dependency
            // order keeps the statements honest on a database built before the cascade existed.
            clearAllProductTags()
            clearAllProductMaterials()
            clearAllSales()
            clearAllOrders()
            clearAllProducts()
            clearAllCategories()
            clearAllTags()
            clearAllMaterialEntryLines()
            clearAllMaterialEntries()
            clearAllMaterials()
            clearAllProviders()
            clearAllPromos()
            clearAllTombstones()
            clearAllLocationStock()
            clearAllSyncRequests()
            clearSyncLocations()
            clearStockEvents()
            clearAllEventCosts()
            clearAllEvents()
        }

        var categoriesAdded = 0
        val categoryIds = HashMap<Long, Long>()
        for (category in contents.categories) {
            // Re-use a category of the same name (it is unique in the table) rather than
            // dropping the row or creating a near-duplicate.
            val id = findCategoryByName(category.name)?.id
                ?: insertCategoryRecord(
                    category.copy(
                        id = 0L,
                        uuid = category.uuid.ifBlank { SyncIds.recordUuid() },
                        dirty = 1,
                    )
                ).also { categoriesAdded++ }
            categoryIds[category.id] = id
        }

        var productsAdded = 0
        var productsUpdated = 0
        val productIds = HashMap<Long, Long>()
        for (product in contents.products) {
            val existing = findByBarcode(product.barcode)
            if (existing != null) {
                // Restoring must not resurrect stock that was already sold on this device after
                // the backup was taken, so quantity is only overwritten when replacing outright.
                updateProductRecord(
                    existing.copy(
                        name = product.name,
                        priceCents = product.priceCents,
                        quantity = if (replace) product.quantity else existing.quantity,
                        categoryId = product.categoryId?.let { categoryIds[it] } ?: existing.categoryId,
                        imagePath = product.imagePath ?: existing.imagePath,
                        // Keep the row's own uuid unless the file carries a better one; a backup
                        // import is an explicit statement, so it goes out dirty.
                        uuid = product.uuid.ifBlank { existing.uuid.ifBlank { SyncIds.recordUuid() } },
                        at = product.at,
                        dirty = 1,
                    )
                )
                productIds[product.id] = existing.id
                productsUpdated++
            } else {
                val id = insertProductRecord(
                    product.copy(
                        id = 0L,
                        categoryId = product.categoryId?.let { categoryIds[it] },
                        uuid = product.uuid.ifBlank { SyncIds.recordUuid() },
                        dirty = 1,
                    )
                )
                productIds[product.id] = id
                productsAdded++
            }
        }

        // ---- Promos -------------------------------------------------------
        // A restored promo is re-pointed at the ids this device actually wrote. A category or
        // product that did not survive the read leaves the rule dangling, so it is skipped rather
        // than inserted broken. On merge, an identical existing rule is not inserted twice; the
        // name alone is not enough because two promos may legitimately share one.
        var promosAdded = 0
        val existingPromoKeys = if (replace) {
            HashSet<String>()
        } else {
            snapshotPromos().mapTo(HashSet()) { it.importKey() }
        }
        for (promo in contents.promos) {
            val newCategoryId = promo.categoryId?.let { categoryIds[it] }
            if (promo.kind == PromoKind.CATEGORY && newCategoryId == null) continue
            val newProductIds = promo.productIdList.mapNotNull { productIds[it] }.distinct()
            if (promo.kind == PromoKind.PRODUCTS && newProductIds.isEmpty()) continue
            val restored = promo.copy(
                id = 0L,
                categoryId = if (promo.kind == PromoKind.CATEGORY) newCategoryId else null,
                productIdsCsv = if (promo.kind == PromoKind.PRODUCTS) {
                    newProductIds.joinToString(",")
                } else {
                    ""
                },
                uuid = promo.uuid.ifBlank { SyncIds.recordUuid() },
                dirty = 1,
            )
            if (!existingPromoKeys.add(restored.importKey())) continue
            insertPromoRecord(restored)
            promosAdded++
        }

        // ---- Tags ---------------------------------------------------------
        // After products, because the assignments reference them. Tags are matched by name the way
        // categories are, so importing the same file twice re-uses the existing rows instead of
        // failing on the UNIQUE index.
        val tagIds = HashMap<Long, Long>()
        for (tag in contents.tags) {
            val existing = findTagByName(tag.name)
            val id = existing?.id
                ?: insertTagRecord(tag.copy(id = 0L, uuid = tag.uuid.ifBlank { SyncIds.recordUuid() }, dirty = 1))
            tagIds[tag.id] = id
        }
        for (assignment in contents.productTags) {
            // An assignment is only meaningful if both ends survived the remap: a product that was
            // skipped as a duplicate, or a tag whose row never went in, leaves nothing to point at.
            val newProductId = productIds[assignment.productId] ?: continue
            val newTagId = tagIds[assignment.tagId] ?: continue
            runCatching { insertProductTag(ProductTag(newProductId, newTagId)) }
        }

        // ---- Trade shows and their costs -----------------------------------
        for (event in contents.events) {
            val restored = event.copy(
                id = 0L,
                uuid = event.uuid.ifBlank { SyncIds.recordUuid() },
                dirty = 1,
            )
            val existing = findEventByUuid(restored.uuid)
            if (existing != null) {
                updateEventRecord(restored.copy(id = existing.id))
            } else {
                insertEventRecord(restored)
            }
        }
        for (cost in contents.eventCosts) {
            upsertEventCost(cost.copy(dirty = 1))
        }

        // ---- Supplies -----------------------------------------------------
        // Providers and materials are matched by name, like categories and tags, so importing the
        // same file twice updates the same rows instead of failing on their UNIQUE names.
        var providersAdded = 0
        var providersUpdated = 0
        val providerIds = HashMap<Long, Long>()
        for (provider in contents.providers) {
            val existing = findProviderByName(provider.name)
            if (existing != null) {
                updateProviderRecord(
                    existing.copy(
                        name = provider.name,
                        phone = provider.phone,
                        address = provider.address,
                        notes = provider.notes,
                        uuid = provider.uuid.ifBlank { existing.uuid.ifBlank { SyncIds.recordUuid() } },
                        at = provider.at,
                        dirty = 1,
                    )
                )
                providerIds[provider.id] = existing.id
                providersUpdated++
            } else {
                val id = insertProviderRecord(
                    provider.copy(
                        id = 0L,
                        uuid = provider.uuid.ifBlank { SyncIds.recordUuid() },
                        dirty = 1,
                    )
                )
                providerIds[provider.id] = id
                providersAdded++
            }
        }

        var materialsAdded = 0
        var materialsUpdated = 0
        val materialIds = HashMap<Long, Long>()
        for (material in contents.materials) {
            val existing = findMaterialByName(material.name)
            if (existing != null) {
                updateMaterialRecord(
                    existing.copy(
                        name = material.name,
                        unit = material.unit,
                        customUnit = material.customUnit,
                        // A merge must not resurrect stock used on this device after the backup
                        // was taken. Replacing outright is the one case where the file wins.
                        stock = if (replace) material.stock else existing.stock,
                        lowStockThreshold = material.lowStockThreshold,
                        notes = material.notes,
                        uuid = material.uuid.ifBlank { existing.uuid.ifBlank { SyncIds.recordUuid() } },
                        at = material.at,
                        dirty = 1,
                    )
                )
                materialIds[material.id] = existing.id
                materialsUpdated++
            } else {
                val id = insertMaterialRecord(
                    material.copy(
                        id = 0L,
                        uuid = material.uuid.ifBlank { SyncIds.recordUuid() },
                        dirty = 1,
                    )
                )
                materialIds[material.id] = id
                materialsAdded++
            }
        }

        var recipesAdded = 0
        // Recipes are written after products and materials so both ends of the remap are known.
        //
        // Only a *replacing* restore drops the recipes this device already had. A merge leaves
        // them alone, because an empty `productMaterials` array is indistinguishable between "the
        // file predates recipes" and "the exporting shop had written none" — and silently wiping
        // costing data on the strength of that ambiguity is the one thing a backup must not do.
        // This is the same rule tags follow.
        if (replace) clearAllProductMaterials()
        for (recipeLine in contents.productMaterials) {
            val newProductId = productIds[recipeLine.productId] ?: continue
            insertProductMaterialRecord(
                recipeLine.copy(
                    id = 0L,
                    productId = newProductId,
                    // A material deleted before the export stays unlinked; the snapshotted name
                    // and unit keep the line readable and the cost simply reports as incomplete.
                    materialId = recipeLine.materialId?.let { materialIds[it] },
                    uuid = recipeLine.uuid.ifBlank { SyncIds.recordUuid() },
                    dirty = 1,
                )
            )
            recipesAdded++
        }

        var entriesAdded = 0
        var entryLinesAdded = 0
        // **Stock is authoritative; entries are never replayed.** The material rows above already
        // carry the stock from the file (or this device's stock on merge). Adding each line's
        // quantity again would double-count every purchase.
        val entryLinesByEntry = contents.materialEntryLines.groupBy { it.entryId }
        for (entry in contents.materialEntries) {
            // entryId is the business key, so a repeated import skips the header *and* its lines.
            if (findMaterialEntry(entry.entryId) != null) continue
            insertMaterialEntryRecord(
                entry.copy(
                    providerId = entry.providerId?.let { providerIds[it] },
                    // The snapshot name in the file is authoritative even when the provider row
                    // was deleted before the export.
                    providerName = entry.providerName,
                    uuid = entry.uuid.ifBlank { SyncIds.recordUuid() },
                    dirty = 1,
                )
            )
            entriesAdded++
            for (line in entryLinesByEntry[entry.entryId].orEmpty()) {
                insertMaterialEntryLine(
                    line.copy(
                        id = 0L,
                        entryId = entry.entryId,
                        // A line whose material was deleted before the export becomes an unlinked
                        // historical line; its snapshotted name and unit still render correctly.
                        materialId = line.materialId?.let { materialIds[it] },
                    )
                )
                entryLinesAdded++
            }
        }

        var ordersAdded = 0
        var linesAdded = 0
        var orphaned = 0

        // Lines are grouped by order so the whole import can be driven from the orders the reader
        // validated; a line whose order was dropped is silently skipped by never being reached.
        val linesByOrder = contents.lines.groupBy { it.orderId }
        for (order in contents.orders) {
            if (findOrder(order.orderId) == null) {
                insertOrderRecord(
                    order.copy(uuid = order.uuid.ifBlank { SyncIds.recordUuid() }, dirty = 1)
                )
                ordersAdded++
            }
            for (line in linesByOrder[order.orderId].orEmpty()) {
                val newProductId = productIds[line.productId]
                if (newProductId == null) {
                    orphaned++
                    continue
                }
                insertSaleRecord(
                    line.copy(
                        // Ids are reassigned; only the orderId, which is the real foreign key
                        // between a line and its receipt, is preserved. The uuid and `at` travel
                        // with the row so a re-import of the same ledger dedupes rather than
                        // duplicates, and the write goes out dirty.
                        id = 0L,
                        productId = newProductId,
                        orderId = order.orderId,
                        uuid = line.uuid.ifBlank { SyncIds.recordUuid() },
                        dirty = 1,
                    )
                )
                linesAdded++
            }
        }

        // ---- Sync tables --------------------------------------------------
        // The tombstones, per-location stock, requests and location registry ride straight through:
        // they are keyed by uuid (or composite keys), so nothing needs remapping. Restored deletes
        // stay dirty so the hub still hears about them from this device if it has not seen them.
        for (tombstone in contents.syncTombstones) insertTombstone(tombstone.copy(dirty = 1))
        if (contents.locationStock.isNotEmpty()) {
            upsertLocationStock(contents.locationStock)
        }
        if (contents.syncRequests.isNotEmpty()) {
            upsertRequests(contents.syncRequests)
        }
        if (contents.syncLocations.isNotEmpty()) {
            upsertSyncLocations(contents.syncLocations)
        }
        if (contents.stockEvents.isNotEmpty()) {
            upsertStockEvents(contents.stockEvents.map { it.copy(dirty = 1) })
        }
        /* A file written before the ledger existed has only quantities. Seed their opening
           balances now so the restored shop can join a shared pool without inventing them later. */
        ensureOpeningStockEvents()

        return ImportResult(
            categoriesAdded = categoriesAdded,
            productsAdded = productsAdded,
            productsUpdated = productsUpdated,
            ordersAdded = ordersAdded,
            linesAdded = linesAdded,
            orphanedLines = orphaned,
            skipped = contents.notes,
            replaced = replace,
            providersAdded = providersAdded,
            providersUpdated = providersUpdated,
            materialsAdded = materialsAdded,
            materialsUpdated = materialsUpdated,
            entriesAdded = entriesAdded,
            entryLinesAdded = entryLinesAdded,
            promosAdded = promosAdded,
            recipesAdded = recipesAdded,
        )
    }

    @Query("DELETE FROM sales")
    suspend fun clearAllSales()

    @Query("DELETE FROM sale_orders")
    suspend fun clearAllOrders()

    @Query("DELETE FROM products")
    suspend fun clearAllProducts()

    @Query("DELETE FROM categories")
    suspend fun clearAllCategories()

    @Query("DELETE FROM tags")
    suspend fun clearAllTags()

    @Query("DELETE FROM product_tags")
    suspend fun clearAllProductTags()

    @Query("DELETE FROM product_materials")
    suspend fun clearAllProductMaterials()

    @Query("DELETE FROM material_entry_lines")
    suspend fun clearAllMaterialEntryLines()

    @Query("DELETE FROM material_entries")
    suspend fun clearAllMaterialEntries()

    @Query("DELETE FROM materials")
    suspend fun clearAllMaterials()

    @Query("DELETE FROM providers")
    suspend fun clearAllProviders()

    @Query("DELETE FROM promos")
    suspend fun clearAllPromos()

    @Query("DELETE FROM sync_tombstones")
    suspend fun clearAllTombstones()

    @Query("DELETE FROM location_stock")
    suspend fun clearAllLocationStock()

    @Query("DELETE FROM sync_requests")
    suspend fun clearAllSyncRequests()

    // ---- Trade-show events and their costs --------------------------------

    @Query("SELECT * FROM events ORDER BY startAt ASC, id ASC")
    fun observeEvents(): Flow<List<Event>>

    @Query("SELECT * FROM events ORDER BY startAt ASC, id ASC")
    suspend fun snapshotEvents(): List<Event>

    @Query("SELECT * FROM events WHERE uuid = :uuid LIMIT 1")
    suspend fun findEventByUuid(uuid: String): Event?

    @Query("SELECT * FROM events WHERE id = :id LIMIT 1")
    suspend fun findEventById(id: Long): Event?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEventRecord(event: Event): Long

    @Update
    suspend fun updateEventRecord(event: Event)

    @Delete
    suspend fun deleteEventRecord(event: Event)

    @Query("DELETE FROM events WHERE uuid = :uuid")
    suspend fun deleteEventByUuid(uuid: String)

    @Query("DELETE FROM events")
    suspend fun clearAllEvents()

    @Query("SELECT * FROM event_costs ORDER BY spentAt ASC, uuid ASC")
    fun observeEventCosts(): Flow<List<EventCost>>

    @Query("SELECT * FROM event_costs ORDER BY spentAt ASC, uuid ASC")
    suspend fun snapshotEventCosts(): List<EventCost>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEventCost(row: EventCost)

    @Delete
    suspend fun deleteEventCostRecord(row: EventCost)

    @Query("DELETE FROM event_costs WHERE uuid = :uuid")
    suspend fun deleteEventCostByUuid(uuid: String)

    @Query("DELETE FROM event_costs WHERE eventUuid = :eventUuid")
    suspend fun deleteEventCostsForEvent(eventUuid: String)

    @Query("DELETE FROM event_costs")
    suspend fun clearAllEventCosts()

    /** Empties every synced shop table so the next pull rebuilds this device from the hub. */
    @Transaction
    suspend fun clearLocalDataForHubReset() {
        clearAllProductTags()
        clearAllProductMaterials()
        clearAllSales()
        clearAllOrders()
        clearAllProducts()
        clearAllCategories()
        clearAllTags()
        clearAllMaterialEntryLines()
        clearAllMaterialEntries()
        clearAllMaterials()
        clearAllProviders()
        clearAllPromos()
        clearAllTombstones()
        clearAllLocationStock()
        clearAllSyncRequests()
        clearSyncLocations()
        clearStockEvents()
        clearAllSyncImages()
        clearAllEventCosts()
        clearAllEvents()
    }

    // ---- Image index (docs/SYNC.md §6.8) ----------------------------------

    @Query("SELECT * FROM sync_images ORDER BY hash ASC")
    suspend fun getSyncImages(): List<SyncImage>

    @Query("SELECT * FROM sync_images WHERE dirty = 1")
    suspend fun getDirtySyncImages(): List<SyncImage>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSyncImages(rows: List<SyncImage>)

    @Query("UPDATE sync_images SET dirty = 0, seq = :seq WHERE hash IN (:hashes)")
    suspend fun clearSyncImagesDirty(hashes: List<String>, seq: Long)

    @Query("DELETE FROM sync_images")
    suspend fun clearAllSyncImages()

    /** Products whose photo has not been hashed yet, for the one-off pass before a sync. */
    @Query("SELECT * FROM products WHERE imageHash = '' AND imagePath IS NOT NULL AND imagePath <> ''")
    suspend fun getProductsMissingImageHash(): List<Product>

    /** Writes a content hash without touching the catalogue flags: hashing is not an edit. */
    @Query("UPDATE products SET imageHash = :hash WHERE id = :id")
    suspend fun setProductImageHash(id: Long, hash: String)

    /** Points a product at a locally stored blob, without re-flagging it as an edit. */
    @Query("UPDATE products SET imagePath = :path, imageHash = :hash WHERE id = :id")
    suspend fun setProductImagePath(id: Long, path: String, hash: String)

    /** Raw write used by the merge: it must not re-stamp the row as a local edit. */
    @Update
    suspend fun updateMaterialEntryLineRecord(line: MaterialEntryLine)

    /** Adds stock back to an existing product (used when re-supplying via scanner or form). */
    @Transaction
    suspend fun restock(productId: Long, amount: Int): Product? {
        if (amount <= 0) return findById(productId)
        val product = findById(productId) ?: return null
        val updated = product.copy(quantity = product.quantity + amount)
        updateProductStock(updated, "restock")
        return updated
    }

    /**
     * Backfills the sync envelope on every synced table that still has rows with no uuid.
     *
     * SQLite cannot call a UUID generator from a migration, so the schema-12 migration leaves the
     * new columns at their defaults and this assigns identity here — once, on the first launch after
     * upgrade (docs/SYNC.md §3). A migrated row gets `at = now` so anything the hub already knows
     * wins unless the user edits it after migrating, and `dirty = 1` so the newly-identified rows are
     * offered up on the next push. Runs inside one transaction so a partial backfill is never seen.
     */
    @Transaction
    suspend fun assignMissingUuids(now: Long) {
        getProductsMissingUuid().forEach { product ->
            updateProduct(product.copy(uuid = SyncIds.recordUuid(), at = now))
        }
        getCategoriesMissingUuid().forEach { category ->
            updateCategory(category.copy(uuid = SyncIds.recordUuid(), at = now))
        }
        getTagsMissingUuid().forEach { tag ->
            updateTag(tag.copy(uuid = SyncIds.recordUuid(), at = now))
        }
        getPromosMissingUuid().forEach { promo ->
            updatePromo(promo.copy(uuid = SyncIds.recordUuid(), at = now))
        }
        getProvidersMissingUuid().forEach { provider ->
            updateProvider(provider.copy(uuid = SyncIds.recordUuid(), at = now))
        }
        getMaterialsMissingUuid().forEach { material ->
            updateMaterial(material.copy(uuid = SyncIds.recordUuid(), at = now))
        }
        getMaterialEntriesMissingUuid().forEach { entry ->
            updateMaterialEntry(entry.copy(uuid = SyncIds.recordUuid(), at = now))
        }
        getProductMaterialsMissingUuid().forEach { line ->
            updateProductMaterial(line.copy(uuid = SyncIds.recordUuid(), at = now))
        }
        getMaterialEntryLinesMissingUuid().forEach { line ->
            updateMaterialEntryLineRecord(
                line.copy(uuid = SyncIds.recordUuid(), at = now, dirty = 1)
            )
        }
        getSalesMissingUuid().forEach { sale ->
            updateSale(sale.copy(uuid = SyncIds.recordUuid(), at = now))
        }
        getSaleOrdersMissingUuid().forEach { order ->
            updateSaleOrder(order.copy(uuid = SyncIds.recordUuid(), at = now))
        }
    }

    @Update
    suspend fun updateCategoryRecord(category: Category)

    suspend fun updateCategory(category: Category) = updateCategoryRecord(
        category.copy(at = System.currentTimeMillis(), dirty = 1)
    )

    @Update
    suspend fun updateTagRecord(tag: Tag)

    suspend fun updateTag(tag: Tag) = updateTagRecord(tag.copy(at = System.currentTimeMillis(), dirty = 1))

    @Update
    suspend fun updateMaterialEntryRecord(entry: MaterialEntry)

    suspend fun updateMaterialEntry(entry: MaterialEntry) = updateMaterialEntryRecord(
        entry.copy(at = System.currentTimeMillis(), dirty = 1)
    )

    @Update
    suspend fun updateProductMaterialRecord(line: ProductMaterial)

    suspend fun updateProductMaterial(line: ProductMaterial) = updateProductMaterialRecord(
        line.copy(at = System.currentTimeMillis(), dirty = 1)
    )

    @Update
    suspend fun updateSaleRecord(sale: Sale)

    suspend fun updateSale(sale: Sale) = updateSaleRecord(
        sale.copy(at = System.currentTimeMillis(), dirty = 1)
    )

    @Update
    suspend fun updateSaleOrderRecord(order: SaleOrder)

    suspend fun updateSaleOrder(order: SaleOrder) = updateSaleOrderRecord(
        order.copy(at = System.currentTimeMillis(), dirty = 1)
    )
}

/** Outcome of an attempted sale. */
sealed interface SaleResult {
    data class Success(val product: Product) : SaleResult
    data class InsufficientStock(val product: Product) : SaleResult
    data object ProductNotFound : SaleResult
}

/** Outcome of attempting to complete a whole cart. */
sealed interface OrderResult {
    data class Success(val order: SaleOrder) : OrderResult
    data class InsufficientStock(val product: Product, val requested: Int) : OrderResult
    data class ProductNotFound(val productName: String) : OrderResult
}

/** Outcome of cancelling / voiding a previously recorded sale. */
sealed interface CancelResult {
    data class Success(val sale: Sale, val product: Product) : CancelResult
    data class ProductMissing(val sale: Sale) : CancelResult
    data object NotFound : CancelResult
}

/**
 * What a JSON restore actually wrote.
 *
 * The counts are of *rows this device did not already have*, so importing the same file twice
 * reports zero everywhere instead of doubling the ledger. [skipped] lists the reasons rows were
 * unreadable; [orphanedLines] counts lines that parsed but referenced a product that could not be
 * imported, and is kept separate because it is the one loss the user cannot see in the file.
 */
data class ImportResult(
    val categoriesAdded: Int,
    val productsAdded: Int,
    val productsUpdated: Int,
    val ordersAdded: Int,
    val linesAdded: Int,
    val orphanedLines: Int,
    /** Rows the reader dropped, with the reason. Empty when the file imported in full. */
    val skipped: List<String>,
    /** True when the database was emptied first, rather than merged into. */
    val replaced: Boolean,
    /** Supply rows added by this restore. Kept separate so the dialog can describe them. */
    val providersAdded: Int = 0,
    val providersUpdated: Int = 0,
    val materialsAdded: Int = 0,
    val materialsUpdated: Int = 0,
    val entriesAdded: Int = 0,
    val entryLinesAdded: Int = 0,
    /** Promo rules added by this restore. */
    val promosAdded: Int = 0,
    /** Recipe lines added by this restore. */
    val recipesAdded: Int = 0,
) {
    val totalAdded: Int
        get() = categoriesAdded + productsAdded + ordersAdded + linesAdded +
            providersAdded + materialsAdded + entriesAdded + entryLinesAdded + promosAdded
}

/** Identity of a promo for "is this rule already here?" during a merge restore. */
private fun Promo.importKey(): String = listOf(
    name.trim().lowercase(),
    kind.name,
    categoryId?.toString().orEmpty(),
    productIdsCsv,
    thresholdQuantity.toString(),
    discountType.name,
    discountPercentBasisPoints.toString(),
    discountFixedCents.toString(),
    enabled.toString(),
    startsAt?.toString().orEmpty(),
    endsAt?.toString().orEmpty(),
).joinToString("|")

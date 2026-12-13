package com.example.stockapplication.data.sync

import android.content.Context
import com.example.stockapplication.data.BarcodeGenerator
import com.example.stockapplication.data.Category
import com.example.stockapplication.data.DiscountType
import com.example.stockapplication.data.LocationStock
import com.example.stockapplication.data.Material
import com.example.stockapplication.data.MaterialEntry
import com.example.stockapplication.data.MaterialEntryLine
import com.example.stockapplication.data.MaterialUnit
import com.example.stockapplication.data.PaymentMethod
import com.example.stockapplication.data.Product
import com.example.stockapplication.data.ProductImages
import com.example.stockapplication.data.ProductMaterial
import com.example.stockapplication.data.Promo
import com.example.stockapplication.data.PromoKind
import com.example.stockapplication.data.Provider
import com.example.stockapplication.data.Sale
import com.example.stockapplication.data.SaleOrder
import com.example.stockapplication.data.StockDao
import com.example.stockapplication.data.SyncIds
import com.example.stockapplication.data.SyncImage
import com.example.stockapplication.data.SyncRequest
import com.example.stockapplication.data.SyncTombstone
import com.example.stockapplication.data.Tag
import com.example.stockapplication.data.sync.SyncEngine.Me
import java.io.File
import java.security.MessageDigest

/**
 * The bridge between Room and the pure [SyncEngine] (the desktop's `syncLocalState` /
 * `syncApplyState`).
 *
 * The engine speaks the wire shape — maps keyed by uuid, with `uuid`/`at`/`dirty` on every record —
 * while Room speaks typed rows keyed by device-local ids. This file is the only place that
 * translates between the two, so a field added to one side has exactly one other side to update.
 *
 * **Stock and catalogue are projected separately.** The product row carries both, but a count
 * change and a rename are different facts (docs/SYNC.md §6.11); [localState] emits the count as a
 * `stock` row of this location and the rest as a catalogue row, each with its own dirty flag.
 *
 * **Ids never cross the wire.** Every link (`categoryId`, `productIdsCsv`, `providerId`, …) is
 * projected as the uuid of its target and translated back on apply, because integer ids are
 * device-local and collide between installs (§2).
 */
internal class SyncBridge(private val context: Context, private val dao: StockDao) {

    // ------------------------------------------------------------------ identity helpers

    private fun categoryUuid(id: Long?, byId: Map<String, String>): String =
        if (id == null || id == 0L) "" else byId[id.toString()] ?: ""

    // ------------------------------------------------------------------ local -> state

    /**
     * Projects the database into the engine's state shape.
     *
     * Every row is included, clean or not: the merge needs the whole local picture to know what
     * this device already believes, and the collector looks only at the dirty ones.
     */
    suspend fun localState(cfg: SyncConfig): SyncObject {
        val state = SyncEngine.emptyState()
        val categories = dao.snapshotCategories()
        val tags = dao.snapshotTags()
        val products = dao.snapshotProducts()
        val promos = dao.snapshotPromos()
        val providers = dao.snapshotProviders()
        val materials = dao.snapshotMaterials()
        val entries = dao.snapshotMaterialEntries()
        val entryLines = dao.snapshotMaterialEntryLines()
        val productMaterials = dao.snapshotProductMaterials()
        val productTags = dao.snapshotProductTags()
        val orders = dao.snapshotOrders()
        val sales = dao.snapshotSales()

        val categoryUuids = categories.associate { it.id.toString() to it.uuid }
        val productUuids = products.associate { it.id.toString() to it.uuid }
        val tagUuids = tags.associate { it.id.toString() to it.uuid }
        val materialUuids = materials.associate { it.id.toString() to it.uuid }
        val entryUuids = entries.associate { it.entryId to it.uuid }
        val orderUuids = orders.associate { it.orderId to it.uuid }

        SyncEngine.list(state, "categories").addAll(categories.map { row ->
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "name" to row.name,
            )
        })
        SyncEngine.list(state, "tags").addAll(tags.map { row ->
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "name" to row.name,
            )
        })
        SyncEngine.list(state, "products").addAll(products.map { row ->
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "name" to row.name,
                "barcode" to row.barcode,
                "priceCents" to row.priceCents,
                "categoryUuid" to categoryUuid(row.categoryId, categoryUuids),
                "imageHash" to row.imageHash,
            )
        })
        SyncEngine.list(state, "productTags").addAll(productTags.mapNotNull { link ->
            val product = productUuids[link.productId.toString()] ?: return@mapNotNull null
            val tag = tagUuids[link.tagId.toString()] ?: return@mapNotNull null
            if (product.isEmpty() || tag.isEmpty()) return@mapNotNull null
            syncObjectOf(
                "uuid" to product + "|" + tag,
                "at" to 0L,
                "dirty" to 0L,
                "productUuid" to product,
                "tagUuid" to tag,
            )
        })
        SyncEngine.list(state, "promos").addAll(promos.map { row ->
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "name" to row.name,
                "kind" to row.kind.name,
                "categoryUuid" to categoryUuid(row.categoryId, categoryUuids),
                "productUuids" to row.productIdList.mapNotNull { productUuids[it.toString()] }
                    .filter { it.isNotEmpty() },
                "thresholdQuantity" to row.thresholdQuantity.toLong(),
                "discountType" to row.discountType.name,
                "discountPercentBasisPoints" to row.discountPercentBasisPoints.toLong(),
                "discountFixedCents" to row.discountFixedCents,
                "enabled" to if (row.enabled) 1L else 0L,
                "startsAt" to row.startsAt,
                "endsAt" to row.endsAt,
            )
        })
        SyncEngine.list(state, "providers").addAll(providers.map { row ->
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "name" to row.name,
                "phone" to row.phone,
                "address" to row.address,
                "notes" to row.notes,
            )
        })
        SyncEngine.list(state, "materials").addAll(materials.map { row ->
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "name" to row.name,
                "unit" to row.unit.name,
                "customUnit" to row.customUnit,
                "stock" to row.stock.toLong(),
                "lowStockThreshold" to row.lowStockThreshold.toLong(),
                "notes" to row.notes,
            )
        })
        SyncEngine.list(state, "materialEntries").addAll(entries.map { row ->
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "entryId" to row.entryId,
                "providerUuid" to (providers.firstOrNull { it.id == row.providerId }?.uuid ?: ""),
                "providerName" to row.providerName,
                "purchasedAt" to row.purchasedAt,
                "reference" to row.reference,
                "note" to row.note,
                "totalCents" to row.totalCents,
                "lineCount" to row.lineCount.toLong(),
            )
        })
        SyncEngine.list(state, "materialEntryLines").addAll(entryLines.mapNotNull { row ->
            val entryUuid = entryUuids[row.entryId] ?: return@mapNotNull null
            if (row.uuid.isBlank() || entryUuid.isBlank()) return@mapNotNull null
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "entryUuid" to entryUuid,
                "materialUuid" to (row.materialId?.let { materialUuids[it.toString()] } ?: ""),
                "materialName" to row.materialName,
                "unit" to row.unit.name,
                "customUnit" to row.customUnit,
                "quantity" to row.quantity.toLong(),
                "unitCostCents" to row.unitCostCents,
            )
        })
        SyncEngine.list(state, "productMaterials").addAll(productMaterials.mapNotNull { row ->
            val product = productUuids[row.productId.toString()] ?: return@mapNotNull null
            if (row.uuid.isBlank() || product.isBlank()) return@mapNotNull null
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "productUuid" to product,
                "materialUuid" to (row.materialId?.let { materialUuids[it.toString()] } ?: ""),
                "materialName" to row.materialName,
                "unit" to row.unit.name,
                "customUnit" to row.customUnit,
                "quantityMilli" to row.quantityMilli,
            )
        })

        (dao.getLocationStock()).forEach { row ->
            SyncEngine.list(state, "stock").add(
                syncObjectOf(
                    "productUuid" to row.productUuid,
                    "locationId" to row.locationId,
                    "quantity" to row.quantity.toLong(),
                    "at" to row.at,
                    "seq" to row.seq,
                    "reason" to row.reason,
                    "dirty" to 0L,
                )
            )
        }
        products.forEach { row ->
            if (row.uuid.isBlank()) return@forEach
            SyncEngine.list(state, "stock").add(
                syncObjectOf(
                    "productUuid" to row.uuid,
                    "locationId" to cfg.locationId,
                    "quantity" to row.quantity.toLong(),
                    "at" to (if (row.stockAt > 0) row.stockAt else row.at),
                    "seq" to row.stockSeq,
                    "reason" to "",
                    /* A count with no seq has never been on the hub — a new product or a row that
                       predates sync. It must be published once even if no edit set the flag. */
                    "dirty" to (if (row.stockDirty != 0 || row.stockSeq == 0L) 1L else 0L),
                )
            )
        }

        orders.forEach { row ->
            SyncEngine.list(state, "orders").add(
                syncObjectOf(
                    "uuid" to row.uuid,
                    "at" to row.at,
                    "dirty" to row.dirty.toLong(),
                    "orderId" to row.orderId,
                    "locationId" to row.locationId.ifEmpty { cfg.locationId },
                    "soldAt" to row.soldAt,
                    "paymentMethod" to row.paymentMethod.name,
                    "itemsSubtotalCents" to row.itemsSubtotalCents,
                    "promoDiscountCents" to row.promoDiscountCents,
                    "promoName" to row.promoName,
                    "taxRateBasisPoints" to row.taxRateBasisPoints.toLong(),
                    "taxCents" to row.taxCents,
                    "cardFeeRateBasisPoints" to row.cardFeeRateBasisPoints.toLong(),
                    "cardFeeFixedCents" to row.cardFeeFixedCents,
                    "cardFeeCents" to row.cardFeeCents,
                    "totalCents" to row.totalCents,
                    "itemCount" to row.itemCount.toLong(),
                    "note" to row.note,
                )
            )
        }
        sales.forEach { row ->
            if (row.uuid.isBlank()) return@forEach
            SyncEngine.list(state, "lines").add(
                syncObjectOf(
                    "uuid" to row.uuid,
                    "at" to row.at,
                    "dirty" to row.dirty.toLong(),
                    "orderUuid" to (orderUuids[row.orderId] ?: ""),
                    "productUuid" to (productUuids[row.productId.toString()] ?: ""),
                    "productName" to row.productName,
                    "barcode" to row.barcode,
                    "quantity" to row.quantity.toLong(),
                    "unitPriceCents" to row.unitPriceCents,
                    "soldAt" to row.soldAt,
                )
            )
        }

        dao.getRequests().forEach { row ->
            val fields = runCatching { syncParseJson(row.fieldsJson) }.getOrNull()
            SyncEngine.list(state, "requests").add(
                syncObjectOf(
                    "uuid" to row.uuid,
                    "kind" to row.kind,
                    "targetUuid" to row.targetUuid,
                    "fields" to (fields as? SyncObject ?: syncObject()),
                    "note" to row.note,
                    "at" to row.at,
                    "seq" to row.seq,
                    "deviceId" to row.deviceId,
                    "locationId" to row.locationId,
                    "resolved" to row.resolved.toLong(),
                    "dirty" to row.dirty.toLong(),
                )
            )
        }
        dao.getSyncImages().forEach { row ->
            SyncEngine.list(state, "images").add(
                syncObjectOf(
                    "hash" to row.hash,
                    "ext" to row.ext,
                    "bytes" to row.bytes,
                    "at" to row.at,
                    "seq" to row.seq,
                    "dirty" to row.dirty.toLong(),
                )
            )
        }
        dao.getTombstones().forEach { row ->
            SyncEngine.list(state, "tombstones").add(
                syncObjectOf(
                    "kind" to row.kind,
                    "uuid" to row.uuid,
                    "at" to row.at,
                    "seq" to row.seq,
                    "reason" to row.reason,
                    "dirty" to row.dirty.toLong(),
                )
            )
        }
        return SyncEngine.normaliseState(state)
    }

    // ------------------------------------------------------------------ state -> local

    /**
     * Writes a merged state back into Room as a plain diff.
     *
     * The merged state already contains this device's protected pending work, so there is nothing
     * left to decide here: update what is present, insert what is new, drop catalogue rows a
     * tombstone hid. Raw DAO writes are used throughout — none of them re-stamp `dirty`, because a
     * merge is not an edit.
     */
    suspend fun applyState(state: SyncObject, cfg: SyncConfig) {
        val me = cfg.locationId
        val categories = SyncEngine.list(state, "categories").objects()
        val tags = SyncEngine.list(state, "tags").objects()
        val products = SyncEngine.list(state, "products").objects()
        val promos = SyncEngine.list(state, "promos").objects()
        val providers = SyncEngine.list(state, "providers").objects()
        val materials = SyncEngine.list(state, "materials").objects()
        val entries = SyncEngine.list(state, "materialEntries").objects()
        val entryLines = SyncEngine.list(state, "materialEntryLines").objects()
        val productMaterials = SyncEngine.list(state, "productMaterials").objects()
        val productTags = SyncEngine.list(state, "productTags").objects()
        val orders = SyncEngine.list(state, "orders").objects()
        val lines = SyncEngine.list(state, "lines").objects()

        // ---- deletes first: a row the hub hid must stop occupying its unique key (barcode, name)
        // before something new can take it.
        val keepCategories = categories.uuidSet()
        val keepTags = tags.uuidSet()
        val keepProducts = products.uuidSet()
        val keepPromos = promos.uuidSet()
        val keepProviders = providers.uuidSet()
        val keepMaterials = materials.uuidSet()
        val keepEntries = entries.uuidSet()
        val keepEntryLines = entryLines.uuidSet()
        val keepProductMaterials = productMaterials.uuidSet()

        dao.snapshotCategories().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepCategories) dao.deleteCategoryByUuid(it.uuid) }
        dao.snapshotTags().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepTags) dao.deleteTagByUuid(it.uuid) }
        dao.snapshotProducts().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepProducts) dao.deleteProductByUuid(it.uuid) }
        dao.snapshotPromos().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepPromos) dao.deletePromoByUuid(it.uuid) }
        dao.snapshotProviders().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepProviders) dao.deleteProviderByUuid(it.uuid) }
        dao.snapshotMaterials().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepMaterials) dao.deleteMaterialByUuid(it.uuid) }
        dao.snapshotMaterialEntries().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepEntries) dao.deleteMaterialEntryByUuid(it.uuid) }
        dao.snapshotMaterialEntryLines().forEach {
            if (it.uuid.isNotBlank() && it.uuid !in keepEntryLines) dao.deleteMaterialEntryLineByUuid(it.uuid)
        }
        dao.snapshotProductMaterials().forEach {
            if (it.uuid.isNotBlank() && it.uuid !in keepProductMaterials) dao.deleteProductMaterialByUuid(it.uuid)
        }

        // ---- categories, then tags: products and links point at them
        val categoryByUuid = LinkedHashMap<String, Category>()
        dao.snapshotCategories().forEach { categoryByUuid[it.uuid] = it }
        categories.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val cur = categoryByUuid[uuid]
            val name = row["name"].syncStr()
            if (cur == null) {
                val id = dao.insertCategoryRecord(
                    Category(id = 0L, name = name, uuid = uuid, at = row["at"].syncNum(), dirty = row["dirty"].syncNum().toInt())
                )
                categoryByUuid[uuid] = Category(id = id, name = name, uuid = uuid, at = row["at"].syncNum(), dirty = row["dirty"].syncNum().toInt())
            } else {
                dao.updateCategoryRecord(cur.copy(name = name, at = row["at"].syncNum(), dirty = row["dirty"].syncNum().toInt()))
                categoryByUuid[uuid] = cur.copy(name = name, at = row["at"].syncNum(), dirty = row["dirty"].syncNum().toInt())
            }
        }
        val categoryIdByUuid = categoryByUuid.mapValues { it.value.id }

        val tagByUuid = LinkedHashMap<String, Tag>()
        dao.snapshotTags().forEach { tagByUuid[it.uuid] = it }
        tags.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val cur = tagByUuid[uuid]
            val name = row["name"].syncStr()
            if (cur == null) {
                val id = dao.insertTagRecord(Tag(id = 0L, name = name, uuid = uuid, at = row["at"].syncNum(), dirty = row["dirty"].syncNum().toInt()))
                tagByUuid[uuid] = Tag(id = id, name = name, uuid = uuid, at = row["at"].syncNum(), dirty = row["dirty"].syncNum().toInt())
            } else {
                dao.updateTagRecord(cur.copy(name = name, at = row["at"].syncNum(), dirty = row["dirty"].syncNum().toInt()))
                tagByUuid[uuid] = cur.copy(name = name, at = row["at"].syncNum(), dirty = row["dirty"].syncNum().toInt())
            }
        }
        val tagIdByUuid = tagByUuid.mapValues { it.value.id }

        // ---- providers and materials before the rows that point at them
        val providerByUuid = LinkedHashMap<String, Provider>()
        dao.snapshotProviders().forEach { providerByUuid[it.uuid] = it }
        providers.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val cur = providerByUuid[uuid]
            val next = (cur ?: Provider(id = 0L, name = "", uuid = uuid)).copy(
                name = row["name"].syncStr(),
                phone = row["phone"].syncStr(),
                address = row["address"].syncStr(),
                notes = row["notes"].syncStr(),
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            if (cur == null) {
                val id = dao.insertProviderRecord(next)
                providerByUuid[uuid] = next.copy(id = id)
            } else {
                dao.updateProviderRecord(next)
                providerByUuid[uuid] = next
            }
        }
        val providerIdByUuid = providerByUuid.mapValues { it.value.id }

        val materialByUuid = LinkedHashMap<String, Material>()
        dao.snapshotMaterials().forEach { materialByUuid[it.uuid] = it }
        materials.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val cur = materialByUuid[uuid]
            val next = (cur ?: Material(id = 0L, name = "", uuid = uuid)).copy(
                name = row["name"].syncStr(),
                unit = MaterialUnit.fromId(row["unit"].syncStr()),
                customUnit = row["customUnit"].syncStr(),
                stock = row["stock"].syncNum().toInt(),
                lowStockThreshold = row["lowStockThreshold"].syncNum().toInt(),
                notes = row["notes"].syncStr(),
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            if (cur == null) {
                val id = dao.insertMaterialRecord(next)
                materialByUuid[uuid] = next.copy(id = id)
            } else {
                dao.updateMaterialRecord(next)
                materialByUuid[uuid] = next
            }
        }
        val materialIdByUuid = materialByUuid.mapValues { it.value.id }

        // ---- products. A new product whose barcode is already taken locally is the one collision
        // that cannot be inserted; adopt the existing row when it has no identity of its own yet.
        val productByUuid = LinkedHashMap<String, Product>()
        dao.snapshotProducts().forEach { productByUuid[it.uuid] = it }
        products.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val cur = productByUuid[uuid]
            val barcode = row["barcode"].syncStr()
            val hash = row["imageHash"].syncStr()
            val localImage = cur?.imagePath
                ?: productByUuid.values.firstOrNull { it.imageHash == hash && it.imagePath != null }?.imagePath
                ?: SyncImageStore.blobFileName(hash)?.takeIf { hash.isNotEmpty() && SyncImageStore.blobFile(context, hash)?.exists() == true }
            val next = (cur ?: Product(id = 0L, barcode = barcode, name = "", quantity = 0, uuid = uuid)).copy(
                name = row["name"].syncStr(),
                barcode = barcode.ifBlank { cur?.barcode ?: BarcodeGenerator.next() },
                priceCents = row["priceCents"].syncNum(),
                categoryId = categoryIdByUuid[row["categoryUuid"].syncStr()],
                imageHash = hash,
                imagePath = localImage ?: cur?.imagePath,
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            if (cur == null) {
                val clash = dao.findByBarcode(next.barcode)
                if (clash != null && clash.uuid.isBlank()) {
                    // The local row has no identity yet, so it is the same shelf item the hub is
                    // describing; give it the hub's uuid instead of failing the whole merge.
                    dao.updateProductRecord(next.copy(id = clash.id, uuid = uuid, quantity = clash.quantity))
                    productByUuid[uuid] = next.copy(id = clash.id)
                } else {
                    val id = runCatching { dao.insertProductRecord(next) }.getOrNull()
                        ?: return@forEach
                    productByUuid[uuid] = next.copy(id = id)
                }
            } else {
                dao.updateProductRecord(next)
                productByUuid[uuid] = next
            }
        }
        val productIdByUuid = productByUuid.mapValues { it.value.id }

        // ---- promos
        val promoByUuid = LinkedHashMap<String, Promo>()
        dao.snapshotPromos().forEach { promoByUuid[it.uuid] = it }
        promos.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val cur = promoByUuid[uuid]
            val ids = (syncArrayOrNull(row["productUuids"]) ?: syncArray())
                .mapNotNull { productIdByUuid[it.syncStr()] }
                .distinct()
            val next = (cur ?: Promo(id = 0L, name = "", uuid = uuid)).copy(
                name = row["name"].syncStr(),
                kind = runCatching { PromoKind.valueOf(row["kind"].syncStr()) }.getOrDefault(PromoKind.CATEGORY),
                categoryId = categoryIdByUuid[row["categoryUuid"].syncStr()],
                productIdsCsv = ids.joinToString(","),
                thresholdQuantity = row["thresholdQuantity"].syncNum().toInt(),
                discountType = runCatching { DiscountType.valueOf(row["discountType"].syncStr()) }
                    .getOrDefault(DiscountType.PERCENT),
                discountPercentBasisPoints = row["discountPercentBasisPoints"].syncNum().toInt(),
                discountFixedCents = row["discountFixedCents"].syncNum(),
                enabled = row["enabled"].syncTruthy(),
                startsAt = row["startsAt"].let { if (it == null || it is com.example.stockapplication.data.JsonParser.JsonNull) null else it.syncNum() },
                endsAt = row["endsAt"].let { if (it == null || it is com.example.stockapplication.data.JsonParser.JsonNull) null else it.syncNum() },
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            if (cur == null) promoByUuid[uuid] = next.copy(id = dao.insertPromoRecord(next))
            else {
                dao.updatePromoRecord(next)
                promoByUuid[uuid] = next
            }
        }

        // ---- purchase headers, then their lines
        val entryByUuid = LinkedHashMap<String, MaterialEntry>()
        dao.snapshotMaterialEntries().forEach { entryByUuid[it.uuid] = it }
        val entryIdByUuid = HashMap<String, String>()
        entries.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val cur = entryByUuid[uuid]
            val wantedId = row["entryId"].syncStr().ifBlank { "ENT-" + uuid.take(8) }
            val entryId = when {
                cur != null -> cur.entryId
                dao.findMaterialEntry(wantedId) == null -> wantedId
                else -> "ENT-" + uuid.take(8)
            }
            val next = (cur ?: MaterialEntry(
                entryId = entryId,
                providerId = null,
                providerName = "",
                purchasedAt = 0L,
                totalCents = 0L,
                lineCount = 0,
                uuid = uuid,
            )).copy(
                providerId = providerIdByUuid[row["providerUuid"].syncStr()],
                providerName = row["providerName"].syncStr(),
                purchasedAt = row["purchasedAt"].syncNum(),
                reference = row["reference"].syncStr(),
                note = row["note"].syncStr(),
                totalCents = row["totalCents"].syncNum(),
                lineCount = row["lineCount"].syncNum().toInt(),
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            if (cur == null) dao.insertMaterialEntryRecord(next)
            else dao.updateMaterialEntryRecord(next)
            entryByUuid[uuid] = next
            entryIdByUuid[uuid] = entryId
        }

        val entryLineByUuid = HashMap<String, MaterialEntryLine>()
        dao.snapshotMaterialEntryLines().forEach { if (it.uuid.isNotBlank()) entryLineByUuid[it.uuid] = it }
        entryLines.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val entryUuid = row["entryUuid"].syncStr()
            val entryId = entryIdByUuid[entryUuid] ?: entryByUuid[entryUuid]?.entryId ?: return@forEach
            val cur = entryLineByUuid[uuid]
            val next = (cur ?: MaterialEntryLine(
                entryId = entryId,
                materialId = null,
                materialName = "",
                unit = MaterialUnit.PIECE,
                quantity = 0,
                unitCostCents = 0L,
                uuid = uuid,
            )).copy(
                entryId = entryId,
                materialId = materialIdByUuid[row["materialUuid"].syncStr()],
                materialName = row["materialName"].syncStr(),
                unit = MaterialUnit.fromId(row["unit"].syncStr()),
                customUnit = row["customUnit"].syncStr(),
                quantity = row["quantity"].syncNum().toInt(),
                unitCostCents = row["unitCostCents"].syncNum(),
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            if (cur == null) {
                val id = dao.insertMaterialEntryLineRecord(next)
                entryLineByUuid[uuid] = next.copy(id = id)
            } else {
                dao.updateMaterialEntryLineRecord(next)
                entryLineByUuid[uuid] = next
            }
        }

        // ---- recipes: identity is the uuid, but (productId, materialId) is unique locally
        val recipeByUuid = HashMap<String, ProductMaterial>()
        dao.snapshotProductMaterials().forEach { if (it.uuid.isNotBlank()) recipeByUuid[it.uuid] = it }
        val recipeByPair = HashMap<String, ProductMaterial>()
        dao.snapshotProductMaterials().forEach { recipeByPair[it.productId.toString() + "|" + (it.materialId ?: "")] = it }
        productMaterials.forEach { row ->
            val uuid = row["uuid"].syncStr()
            val productId = productIdByUuid[row["productUuid"].syncStr()] ?: return@forEach
            if (uuid.isEmpty()) return@forEach
            val materialId = materialIdByUuid[row["materialUuid"].syncStr()]
            val cur = recipeByUuid[uuid]
                ?: recipeByPair[productId.toString() + "|" + (materialId ?: "")]
            val next = (cur ?: ProductMaterial(
                productId = productId,
                materialId = materialId,
                materialName = "",
                uuid = uuid,
            )).copy(
                productId = productId,
                materialId = materialId,
                materialName = row["materialName"].syncStr(),
                unit = MaterialUnit.fromId(row["unit"].syncStr()),
                customUnit = row["customUnit"].syncStr(),
                quantityMilli = row["quantityMilli"].syncNum(),
                uuid = uuid,
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            if (cur == null) {
                val id = dao.insertProductMaterialRecord(next)
                recipeByUuid[uuid] = next.copy(id = id)
            } else {
                dao.updateProductMaterialRecord(next)
                recipeByUuid[uuid] = next
            }
        }

        // ---- tag links: the pair is the identity, so the table is rebuilt from the merged set.
        dao.clearAllProductTags()
        productTags.forEach { row ->
            val productId = productIdByUuid[row["productUuid"].syncStr()] ?: return@forEach
            val tagId = tagIdByUuid[row["tagUuid"].syncStr()] ?: return@forEach
            dao.insertProductTag(com.example.stockapplication.data.ProductTag(productId, tagId))
        }

        // ---- sales: append-only, deduped by uuid (docs/SYNC.md §6.6)
        val orderByUuid = HashMap<String, SaleOrder>()
        dao.snapshotOrders().forEach { if (it.uuid.isNotBlank()) orderByUuid[it.uuid] = it }
        orders.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty() || orderByUuid.containsKey(uuid)) return@forEach
            val wanted = row["orderId"].syncStr().ifBlank { "ORD-" + uuid.take(8) }
            val orderId = if (dao.findOrder(wanted) == null) wanted else "ORD-" + uuid.take(8)
            val next = SaleOrder(
                orderId = orderId,
                soldAt = row["soldAt"].syncNum(),
                paymentMethod = runCatching { PaymentMethod.valueOf(row["paymentMethod"].syncStr()) }
                    .getOrDefault(PaymentMethod.CASH),
                itemsSubtotalCents = row["itemsSubtotalCents"].syncNum(),
                promoDiscountCents = row["promoDiscountCents"].syncNum(),
                promoName = row["promoName"].syncStr(),
                taxRateBasisPoints = row["taxRateBasisPoints"].syncNum().toInt(),
                taxCents = row["taxCents"].syncNum(),
                cardFeeRateBasisPoints = row["cardFeeRateBasisPoints"].syncNum().toInt(),
                cardFeeFixedCents = row["cardFeeFixedCents"].syncNum(),
                cardFeeCents = row["cardFeeCents"].syncNum(),
                totalCents = row["totalCents"].syncNum(),
                itemCount = row["itemCount"].syncNum().toInt(),
                note = row["note"].syncStr(),
                uuid = uuid,
                at = row["at"].syncNum(),
                dirty = 0,
                locationId = row["locationId"].syncStr(),
            )
            dao.insertOrderRecord(next)
            orderByUuid[uuid] = next
        }

        val lineByUuid = HashSet<String>()
        dao.snapshotSales().forEach { if (it.uuid.isNotBlank()) lineByUuid.add(it.uuid) }
        lines.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty() || uuid in lineByUuid) return@forEach
            val productId = productIdByUuid[row["productUuid"].syncStr()] ?: return@forEach
            val orderUuid = row["orderUuid"].syncStr()
            val orderId = orderByUuid[orderUuid]?.orderId ?: ""
            dao.insertSaleRecord(
                Sale(
                    productId = productId,
                    productName = row["productName"].syncStr(),
                    barcode = row["barcode"].syncStr(),
                    quantity = row["quantity"].syncNum().toInt(),
                    unitPriceCents = row["unitPriceCents"].syncNum(),
                    soldAt = row["soldAt"].syncNum(),
                    orderId = orderId,
                    uuid = uuid,
                    at = row["at"].syncNum(),
                    dirty = 0,
                )
            )
            lineByUuid.add(uuid)
        }

        // ---- requests and their resolved flags
        val requests = SyncEngine.list(state, "requests").objects()
        dao.upsertRequests(requests.map { row ->
            SyncRequest(
                uuid = row["uuid"].syncStr(),
                kind = row["kind"].syncStr(),
                targetUuid = row["targetUuid"].syncStr(),
                fieldsJson = syncStableStringify(row["fields"] ?: syncObject()),
                at = row["at"].syncNum(),
                seq = row["seq"].syncNum(),
                deviceId = row["deviceId"].syncStr(),
                locationId = row["locationId"].syncStr(),
                note = row["note"].syncStr(),
                resolved = if (row["resolved"].syncTruthy()) 1 else 0,
                dirty = row["dirty"].syncNum().toInt(),
            )
        })

        // ---- tombstones and the per-location stock view
        dao.clearAllTombstones()
        SyncEngine.list(state, "tombstones").objects().forEach { row ->
            dao.insertTombstone(
                SyncTombstone(
                    kind = row["kind"].syncStr(),
                    uuid = row["uuid"].syncStr(),
                    at = row["at"].syncNum(),
                    seq = row["seq"].syncNum(),
                    reason = row["reason"].syncStr(),
                    dirty = row["dirty"].syncNum().toInt(),
                )
            )
        }

        dao.clearAllLocationStock()
        val others = SyncEngine.list(state, "stock")
            .mapNotNull { it as? SyncObject }
            .filter { it["locationId"].syncStr() != me && it["productUuid"].syncStr().isNotEmpty() }
            .map {
                LocationStock(
                    productUuid = it["productUuid"].syncStr(),
                    locationId = it["locationId"].syncStr(),
                    quantity = it["quantity"].syncNum().toInt(),
                    at = it["at"].syncNum(),
                    seq = it["seq"].syncNum(),
                    reason = it["reason"].syncStr(),
                )
            }
        if (others.isNotEmpty()) dao.upsertLocationStock(others)

        // ---- this location's own count: the merged row is the truth for products.quantity
        SyncEngine.list(state, "stock").objects().forEach { raw ->
            val row = raw as? SyncObject ?: return@forEach
            if (row["locationId"].syncStr() != me) return@forEach
            val product = productByUuid[row["productUuid"].syncStr()] ?: return@forEach
            dao.updateProductRecord(
                product.copy(
                    quantity = row["quantity"].syncNum().toInt(),
                    stockSeq = row["seq"].syncNum(),
                    stockAt = maxOf(product.stockAt, row["at"].syncNum()),
                    stockDirty = row["dirty"].syncNum().toInt(),
                )
            )
        }

        // ---- image index
        val images = SyncEngine.list(state, "images").objects()
        dao.clearAllSyncImages()
        dao.upsertSyncImages(images.mapNotNull { raw ->
            val row = raw as? SyncObject ?: return@mapNotNull null
            val hash = row["hash"].syncStr()
            if (hash.isEmpty()) return@mapNotNull null
            SyncImage(
                hash = hash,
                ext = row["ext"].syncStr().ifEmpty { "jpg" },
                bytes = row["bytes"].syncNum(),
                at = row["at"].syncNum(),
                seq = row["seq"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
        })
    }

    // ------------------------------------------------------------------ sub proposals

    /**
     * Turns a sub's dirty catalogue rows into requests by diffing them against the hub's own state.
     *
     * The diff is the key: sending the whole row would let a quantity-only edit on a stall
     * overwrite a price main changed yesterday. Only fields that genuinely differ from what the hub
     * has become a request, exactly like the desktop captures them at edit time. Returns the
     * request rows so the caller can publish them in the same rev.
     */
    suspend fun queueSubCatalogRequests(local: SyncObject, hubOnly: SyncObject?, cfg: SyncConfig): SyncArray {
        val made = syncArray()
        val hub = hubOnly ?: SyncEngine.emptyState()
        val now = System.currentTimeMillis()
        val tableOf = mapOf(
            "categories" to "categories",
            "tags" to "tags",
            "products" to "products",
            "promos" to "promos",
            "providers" to "providers",
            "materials" to "materials",
            "materialEntries" to "material_entries",
            "materialEntryLines" to "material_entry_lines",
            "productMaterials" to "product_materials",
        )
        val kindOf = mapOf(
            "categories" to "category",
            "tags" to "tag",
            "products" to "product",
            "promos" to "promo",
            "providers" to "provider",
            "materials" to "material",
            "materialEntries" to "materialEntry",
            "materialEntryLines" to "materialEntryLine",
            "productMaterials" to "productMaterial",
        )
        val existing = dao.getRequests().filter { it.resolved == 0 }
        val cleared = HashMap<String, MutableList<String>>()

        for ((key, table) in tableOf) {
            val hubRows = SyncEngine.list(hub, key).mapNotNull { it as? SyncObject }
                .associateBy { it["uuid"].syncStr() }
            SyncEngine.list(local, key).forEach { raw ->
                val row = raw as? SyncObject ?: return@forEach
                val uuid = row["uuid"].syncStr()
                if (uuid.isEmpty() || !row["dirty"].syncTruthy()) return@forEach
                val before = hubRows[uuid]
                val fields = syncObject()
                row.forEach { (field, value) ->
                    if (field == "uuid" || field == "at" || field == "dirty" || field == "seq") return@forEach
                    val old = before?.get(field)
                    if (old == null || syncStableStringify(old) != syncStableStringify(value)) {
                        fields[field] = value
                    }
                }
                if (fields.isEmpty()) {
                    cleared.getOrPut(table) { ArrayList() }.add(uuid)
                    return@forEach
                }
                val kind = kindOf.getValue(key)
                val prior = existing.firstOrNull { it.kind == kind && it.targetUuid == uuid }
                val requestUuid = prior?.uuid ?: SyncIds.recordUuid()
                dao.upsertRequest(
                    SyncRequest(
                        uuid = requestUuid,
                        kind = kind,
                        targetUuid = uuid,
                        fieldsJson = syncStableStringify(fields),
                        at = now,
                        seq = prior?.seq ?: 0L,
                        deviceId = cfg.deviceId,
                        locationId = cfg.locationId,
                        note = "",
                        resolved = 0,
                        dirty = 1,
                    )
                )
                made.add(
                    syncObjectOf(
                        "uuid" to requestUuid,
                        "kind" to kind,
                        "targetUuid" to uuid,
                        "fields" to fields,
                        "note" to "",
                        "at" to now,
                        "seq" to (prior?.seq ?: 0L),
                        "resolved" to 0L,
                        "dirty" to 1L,
                    )
                )
                cleared.getOrPut(table) { ArrayList() }.add(uuid)
            }
        }
        cleared.forEach { (table, uuids) -> dao.clearDirty(table, uuids) }

        // Tag links are not rows in the product's record, so they are diffed as a set.
        val hubLinks = SyncEngine.list(hub, "productTags").mapNotNull { it as? SyncObject }
            .associateBy { it["uuid"].syncStr() }
        val localLinks = SyncEngine.list(local, "productTags").mapNotNull { it as? SyncObject }
            .associateBy { it["uuid"].syncStr() }
        localLinks.keys.filter { it !in hubLinks }.forEach { linkUuid ->
            val link = localLinks.getValue(linkUuid)
            val requestUuid = existing.firstOrNull { it.kind == "productTag" && it.targetUuid == linkUuid }?.uuid
                ?: SyncIds.recordUuid()
            val fields = syncObjectOf(
                "productUuid" to link["productUuid"],
                "tagUuid" to link["tagUuid"],
            )
            dao.upsertRequest(
                SyncRequest(
                    uuid = requestUuid, kind = "productTag", targetUuid = linkUuid,
                    fieldsJson = syncStableStringify(fields), at = now, seq = 0L,
                    deviceId = cfg.deviceId, locationId = cfg.locationId, resolved = 0, dirty = 1,
                )
            )
            made.add(
                syncObjectOf(
                    "uuid" to requestUuid, "kind" to "productTag", "targetUuid" to linkUuid,
                    "fields" to fields, "note" to "", "at" to now, "seq" to 0L,
                    "resolved" to 0L, "dirty" to 1L,
                )
            )
        }
        hubLinks.keys.filter { it !in localLinks }.forEach { linkUuid ->
            /* A removed link has to be remembered locally too, or the very next merge would
               re-add it from the hub before main has seen the request. The tombstone hides it
               here, and `collect` turns it into the same delete request a product delete uses. */
            val now2 = System.currentTimeMillis()
            val tomb = com.example.stockapplication.data.SyncTombstone(
                kind = "productTag",
                uuid = linkUuid,
                at = now2,
                seq = 0L,
                reason = "deleted",
                dirty = 1,
            )
            dao.insertTombstone(tomb)
            SyncEngine.list(local, "tombstones").add(
                syncObjectOf(
                    "kind" to "productTag",
                    "uuid" to linkUuid,
                    "at" to now2,
                    "seq" to 0L,
                    "reason" to "deleted",
                    "dirty" to 1L,
                )
            )
        }
        return made
    }

    /**
     * Marks a main's link additions and removals for the next rev, since links have no dirty flag
     * of their own. Additions are sent as catalogue rows; removals as `productTag` tombstones,
     * which `collect` turns into the ordinary `deletes` array.
     */
    suspend fun markMainLinkChanges(local: SyncObject, hubOnly: SyncObject?) {
        val hub = hubOnly ?: return
        val hubLinks = SyncEngine.list(hub, "productTags").mapNotNull { it as? SyncObject }
            .associateBy { it["uuid"].syncStr() }
        val localRows = SyncEngine.list(local, "productTags")
        localRows.forEach { raw ->
            val row = raw as? SyncObject ?: return@forEach
            if (row["uuid"].syncStr() !in hubLinks) row["dirty"] = 1L
        }
        hubLinks.keys.filter { it !in localRows.mapNotNull { r -> (r as? SyncObject)?.get("uuid")?.syncStr() }.toSet() }
            .forEach { linkUuid ->
                val now = System.currentTimeMillis()
                val tomb = SyncTombstone(
                    kind = "productTag",
                    uuid = linkUuid,
                    at = now,
                    seq = 0L,
                    reason = "deleted",
                    dirty = 1,
                )
                dao.insertTombstone(tomb)
                SyncEngine.list(local, "tombstones").add(
                    syncObjectOf(
                        "kind" to "productTag",
                        "uuid" to linkUuid,
                        "at" to now,
                        "seq" to 0L,
                        "reason" to "deleted",
                        "dirty" to 1L,
                    )
                )
            }
    }
}

// ---------------------------------------------------------------------- small state helpers

private fun SyncArray.objects(): List<SyncObject> = mapNotNull { it as? SyncObject }

private fun List<SyncObject>.uuidSet(): Set<String> =
    mapNotNull { it["uuid"]?.syncStr() }.filter { it.isNotEmpty() }.toSet()

/**
 * Content-addressed photo files (docs/SYNC.md §6.8).
 *
 * A blob is stored under `sync-<sha256>.<ext>` inside the same private folder the editor writes to,
 * so the hash is both the identity and the name, and a repeated download overwrites identical
 * bytes. Every download is verified before it is allowed to become a product photo: a truncated
 * transfer must never be shown as the shop's picture.
 */
internal object SyncImageStore {

    fun blobFileName(hash: String): String? =
        if (hash.isBlank()) null else "sync-" + hash.lowercase() + ".jpg"

    fun blobFile(context: Context, hash: String): File? =
        blobFileName(hash)?.let { ProductImages.imageFile(context, it) }

    /** A local file name already holding these bytes, if any (the editor's own photos are not
     * renamed on first sync, so the product keeps pointing at the file it always had). */
    fun localPathFor(context: Context, hash: String): String? {
        if (hash.isBlank()) return null
        return blobFileName(hash)?.takeIf { ProductImages.imageFile(context, it)?.exists() == true }
    }

    suspend fun indexMissingHashes(context: Context, dao: StockDao, now: Long): Int {
        var added = 0
        dao.getProductsMissingImageHash().forEach { product ->
            val file = ProductImages.imageFile(context, product.imagePath) ?: return@forEach
            if (!file.exists()) return@forEach
            val hash = runCatching { sha256(file.readBytes()) }.getOrNull() ?: return@forEach
            dao.setProductImageHash(product.id, hash)
            dao.upsertSyncImages(listOf(SyncImage(hash = hash, ext = "jpg", bytes = file.length(), at = now, seq = 0, dirty = 1)))
            added++
        }
        return added
    }

    /** Writes verified bytes under the content name; false when the download was corrupt. */
    fun writeBlob(context: Context, hash: String, bytes: ByteArray): Boolean {
        if (sha256(bytes) != hash.lowercase()) return false
        val file = blobFile(context, hash) ?: return false
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return true
    }

    fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

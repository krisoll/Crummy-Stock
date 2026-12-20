package com.example.stockapplication.data.sync

import android.content.Context
import com.example.stockapplication.data.BarcodeGenerator
import com.example.stockapplication.data.Category
import com.example.stockapplication.data.DiscountType
import com.example.stockapplication.data.Event
import com.example.stockapplication.data.EventCost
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
import com.example.stockapplication.data.StockEvent
import com.example.stockapplication.data.StockEventKind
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
        val events = dao.snapshotEvents()
        val eventCosts = dao.snapshotEventCosts()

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
        SyncEngine.list(state, "events").addAll(events.map { row ->
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "name" to row.name,
                "startAt" to row.startAt,
                "endAt" to row.endAt,
                "place" to row.place,
                "notes" to row.notes,
                "archived" to if (row.archived) 1L else 0L,
            )
        })
        SyncEngine.list(state, "eventCosts").addAll(eventCosts.map { row ->
            syncObjectOf(
                "uuid" to row.uuid,
                "at" to row.at,
                "dirty" to row.dirty.toLong(),
                "eventUuid" to row.eventUuid,
                "label" to row.label,
                "amountCents" to row.amountCents,
                "spentAt" to row.spentAt,
                "note" to row.note,
                "deviceId" to row.deviceId,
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
                    "eventUuid" to row.eventUuid,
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
        /* The shared stock ledger. Every event travels, clean or dirty; the collector decides
           which dirty ones go into a rev, and the uuid is what makes a replay safe. */
        dao.snapshotStockEvents().forEach { row ->
            state.syncRows("stockEvents").add(
                syncObjectOf(
                    "uuid" to row.uuid,
                    "productUuid" to row.productUuid,
                    "poolId" to row.poolId,
                    "delta" to row.delta.toLong(),
                    "reason" to row.reason,
                    "kind" to row.kind,
                    "baseSeq" to row.baseSeq,
                    "baseAt" to row.baseAt,
                    "deviceId" to row.deviceId,
                    "sourceUuid" to row.sourceUuid,
                    "at" to row.at,
                    "seq" to row.seq,
                    "dirty" to row.dirty.toLong(),
                    "conflicted" to row.conflicted.toLong(),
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
     * One incoming record resolved to the local row that will carry it.
     *
     * [row] is null when the local database has no row for this natural key yet and the record has
     * to be inserted. [aliases] holds every other uuid that must resolve to the same row: duplicate
     * uuids from a hub, and the uuid the adopted local row had before the merge.
     */
    private class KeyedTarget<T>(
        val row: T?,
        val uuid: String,
        val key: String,
        val previousUuid: String,
        val previousKey: String,
        val aliases: List<String>,
    )

    /**
     * Resolves incoming records to at most one local row per natural key.
     *
     * A hub can legitimately contain two records with the same name or barcode when they were
     * created on different devices. Room's UNIQUE indexes (`categories.name`, `products.barcode`,
     * …) cannot represent both, so the merge has to turn the extra records into aliases of one
     * local row instead of trying to insert a duplicate and aborting the whole sync. The choice is
     * deterministic: a hub uuid that already exists locally wins, then any hub uuid, then the
     * lowest uuid. That keeps the winner stable across repeated pulls.
     *
     * A row whose uuid is absent from the hub keeps its local id and adopts the hub's uuid, so
     * products, tags, purchases and promos that point at it by integer id do not lose their link.
     */
    private fun <T> planKeyed(
        incoming: List<Pair<String, String>>,
        locals: List<T>,
        idOf: (T) -> Long,
        uuidOf: (T) -> String,
        keyOf: (T) -> String,
        preferredUuids: Set<String> = emptySet(),
    ): List<KeyedTarget<T>> {
        val byUuid = locals.filter { uuidOf(it).isNotBlank() }.associateBy(uuidOf)
        val byKey = locals.associateBy(keyOf)
        val seenUuids = HashSet<String>()
        val groups = LinkedHashMap<String, MutableList<String>>()
        incoming.forEach { (uuid, key) ->
            if (uuid.isBlank() || !seenUuids.add(uuid)) return@forEach
            groups.getOrPut(key) { mutableListOf() }.add(uuid)
        }
        // A local row whose uuid appears anywhere in the merge belongs to that uuid, not to a
        // same-name record from a different device. Claiming it by name first would re-key a row
        // the hub already knows under another identity.
        val reserved = groups.values.asSequence().flatten()
            .mapNotNull { uuid -> byUuid[uuid]?.let(idOf) }
            .toHashSet()
        val groupKeyByUuid = HashMap<String, String>()
        groups.forEach { (key, uuids) -> uuids.forEach { groupKeyByUuid[it] = key } }
        val claimed = HashSet<Long>()
        val plans = ArrayList<KeyedTarget<T>>(groups.size)
        groups.forEach { (key, uuids) ->
            // A uuid the hub already knows is the identity that has to survive; otherwise the
            // next pull would keep resurrecting the local-only uuid and re-key the row forever.
            val canonicalUuid = uuids.filter { it in preferredUuids && byUuid[it] != null }.minOrNull()
                ?: uuids.filter { it in preferredUuids }.minOrNull()
                ?: uuids.filter { byUuid[it] != null }.minOrNull()
                ?: uuids.minOrNull()
                ?: return@forEach
            val row = byUuid[canonicalUuid] ?: byKey[key]?.takeIf {
                val id = idOf(it)
                id !in claimed &&
                    (id !in reserved || groupKeyByUuid[uuidOf(it)] == key)
            }
            if (row != null) claimed += idOf(row)
            val aliases = ArrayList<String>(uuids.size + 1)
            uuids.forEach { if (it != canonicalUuid && it !in aliases) aliases += it }
            val previousUuid = row?.let(uuidOf).orEmpty()
            if (previousUuid.isNotBlank() && previousUuid != canonicalUuid && previousUuid !in aliases) {
                aliases += previousUuid
            }
            plans += KeyedTarget(
                row = row,
                uuid = canonicalUuid,
                key = key,
                previousUuid = previousUuid,
                previousKey = row?.let(keyOf).orEmpty(),
                aliases = aliases,
            )
        }
        return plans
    }

    /** A value that cannot collide with [used]; used for the brief name/barcode freeing pass. */
    private fun uniquePlaceholder(prefix: String, discriminator: String, used: MutableSet<String>): String {
        val base = prefix + discriminator
        var candidate = base
        var suffix = 2
        while (!used.add(candidate)) {
            candidate = "$base-$suffix"
            suffix++
        }
        return candidate
    }

    /** A barcode-shaped placeholder, so a crash inside the apply transaction is still readable. */
    private fun uniqueBarcode(used: MutableSet<String>, discriminator: String): String {
        val base = "SYNC-" + discriminator
        var candidate = base.take(48)
        var suffix = 2
        while (!used.add(candidate)) {
            candidate = "$base-$suffix".take(48)
            suffix++
        }
        return candidate
    }

    private suspend fun applyCategories(
        rows: List<SyncObject>,
        preferredUuids: Set<String>,
    ): HashMap<String, Long> {
        val incoming = LinkedHashMap<String, SyncObject>()
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isNotEmpty()) incoming.putIfAbsent(uuid, row)
        }
        val locals = dao.snapshotCategories()
        val plans = planKeyed(
            incoming.keys.map { it to incoming.getValue(it)["name"].syncStr() },
            locals,
            Category::id,
            Category::uuid,
            Category::name,
            preferredUuids,
        )
        val keysInUse = HashSet<String>()
        locals.forEach { keysInUse += it.name }
        plans.forEach { keysInUse += it.key }
        plans.forEach { plan ->
            val row = plan.row ?: return@forEach
            if (plan.previousKey == plan.key) return@forEach
            dao.updateCategoryRecord(row.copy(name = uniquePlaceholder("__sync__", plan.uuid, keysInUse)))
        }
        val targetIds = plans.mapNotNull { it.row?.id }.toHashSet()
        val finalKeys = plans.mapTo(HashSet()) { it.key }
        locals.forEach { row ->
            if (row.id !in targetIds && row.name in finalKeys) {
                dao.updateCategoryRecord(row.copy(name = uniquePlaceholder("${row.name} (local)", row.id.toString(), keysInUse)))
            }
        }
        val idByUuid = HashMap<String, Long>()
        plans.forEach { plan ->
            val row = incoming[plan.uuid] ?: return@forEach
            val next = Category(
                id = plan.row?.id ?: 0L,
                name = plan.key,
                uuid = plan.uuid,
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            val id = if (plan.row != null) {
                dao.updateCategoryRecord(next)
                plan.row.id
            } else {
                dao.insertCategoryRecord(next)
            }
            plan.aliases.forEach { if (!idByUuid.containsKey(it)) idByUuid[it] = id }
            idByUuid[plan.uuid] = id
        }
        return idByUuid
    }

    private suspend fun applyTags(
        rows: List<SyncObject>,
        preferredUuids: Set<String>,
    ): HashMap<String, Long> {
        val incoming = LinkedHashMap<String, SyncObject>()
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isNotEmpty()) incoming.putIfAbsent(uuid, row)
        }
        val locals = dao.snapshotTags()
        val plans = planKeyed(
            incoming.keys.map { it to incoming.getValue(it)["name"].syncStr() },
            locals,
            Tag::id,
            Tag::uuid,
            Tag::name,
            preferredUuids,
        )
        val keysInUse = HashSet<String>()
        locals.forEach { keysInUse += it.name }
        plans.forEach { keysInUse += it.key }
        plans.forEach { plan ->
            val row = plan.row ?: return@forEach
            if (plan.previousKey == plan.key) return@forEach
            dao.updateTagRecord(row.copy(name = uniquePlaceholder("__sync__", plan.uuid, keysInUse)))
        }
        val targetIds = plans.mapNotNull { it.row?.id }.toHashSet()
        val finalKeys = plans.mapTo(HashSet()) { it.key }
        locals.forEach { row ->
            if (row.id !in targetIds && row.name in finalKeys) {
                dao.updateTagRecord(row.copy(name = uniquePlaceholder("${row.name} (local)", row.id.toString(), keysInUse)))
            }
        }
        val idByUuid = HashMap<String, Long>()
        plans.forEach { plan ->
            val row = incoming[plan.uuid] ?: return@forEach
            val next = Tag(
                id = plan.row?.id ?: 0L,
                name = plan.key,
                uuid = plan.uuid,
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            val id = if (plan.row != null) {
                dao.updateTagRecord(next)
                plan.row.id
            } else {
                dao.insertTagRecord(next)
            }
            plan.aliases.forEach { if (!idByUuid.containsKey(it)) idByUuid[it] = id }
            idByUuid[plan.uuid] = id
        }
        return idByUuid
    }

    private suspend fun applyProviders(
        rows: List<SyncObject>,
        preferredUuids: Set<String>,
    ): HashMap<String, Long> {
        val incoming = LinkedHashMap<String, SyncObject>()
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isNotEmpty()) incoming.putIfAbsent(uuid, row)
        }
        val locals = dao.snapshotProviders()
        val plans = planKeyed(
            incoming.keys.map { it to incoming.getValue(it)["name"].syncStr() },
            locals,
            Provider::id,
            Provider::uuid,
            Provider::name,
            preferredUuids,
        )
        val keysInUse = HashSet<String>()
        locals.forEach { keysInUse += it.name }
        plans.forEach { keysInUse += it.key }
        plans.forEach { plan ->
            val row = plan.row ?: return@forEach
            if (plan.previousKey == plan.key) return@forEach
            dao.updateProviderRecord(row.copy(name = uniquePlaceholder("__sync__", plan.uuid, keysInUse)))
        }
        val targetIds = plans.mapNotNull { it.row?.id }.toHashSet()
        val finalKeys = plans.mapTo(HashSet()) { it.key }
        locals.forEach { row ->
            if (row.id !in targetIds && row.name in finalKeys) {
                dao.updateProviderRecord(row.copy(name = uniquePlaceholder("${row.name} (local)", row.id.toString(), keysInUse)))
            }
        }
        val idByUuid = HashMap<String, Long>()
        plans.forEach { plan ->
            val row = incoming[plan.uuid] ?: return@forEach
            val next = (plan.row ?: Provider(id = 0L, name = "", uuid = plan.uuid)).copy(
                name = plan.key,
                phone = row["phone"].syncStr(),
                address = row["address"].syncStr(),
                notes = row["notes"].syncStr(),
                uuid = plan.uuid,
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            val id = if (plan.row != null) {
                dao.updateProviderRecord(next)
                plan.row.id
            } else {
                dao.insertProviderRecord(next)
            }
            plan.aliases.forEach { if (!idByUuid.containsKey(it)) idByUuid[it] = id }
            idByUuid[plan.uuid] = id
        }
        return idByUuid
    }

    private suspend fun applyMaterials(
        rows: List<SyncObject>,
        preferredUuids: Set<String>,
    ): HashMap<String, Long> {
        val incoming = LinkedHashMap<String, SyncObject>()
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isNotEmpty()) incoming.putIfAbsent(uuid, row)
        }
        val locals = dao.snapshotMaterials()
        val plans = planKeyed(
            incoming.keys.map { it to incoming.getValue(it)["name"].syncStr() },
            locals,
            Material::id,
            Material::uuid,
            Material::name,
            preferredUuids,
        )
        val keysInUse = HashSet<String>()
        locals.forEach { keysInUse += it.name }
        plans.forEach { keysInUse += it.key }
        plans.forEach { plan ->
            val row = plan.row ?: return@forEach
            if (plan.previousKey == plan.key) return@forEach
            dao.updateMaterialRecord(row.copy(name = uniquePlaceholder("__sync__", plan.uuid, keysInUse)))
        }
        val targetIds = plans.mapNotNull { it.row?.id }.toHashSet()
        val finalKeys = plans.mapTo(HashSet()) { it.key }
        locals.forEach { row ->
            if (row.id !in targetIds && row.name in finalKeys) {
                dao.updateMaterialRecord(row.copy(name = uniquePlaceholder("${row.name} (local)", row.id.toString(), keysInUse)))
            }
        }
        val idByUuid = HashMap<String, Long>()
        plans.forEach { plan ->
            val row = incoming[plan.uuid] ?: return@forEach
            val next = (plan.row ?: Material(id = 0L, name = "", uuid = plan.uuid)).copy(
                name = plan.key,
                unit = MaterialUnit.fromId(row["unit"].syncStr()),
                customUnit = row["customUnit"].syncStr(),
                stock = row["stock"].syncNum().toInt(),
                lowStockThreshold = row["lowStockThreshold"].syncNum().toInt(),
                notes = row["notes"].syncStr(),
                uuid = plan.uuid,
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            val id = if (plan.row != null) {
                dao.updateMaterialRecord(next)
                plan.row.id
            } else {
                dao.insertMaterialRecord(next)
            }
            plan.aliases.forEach { if (!idByUuid.containsKey(it)) idByUuid[it] = id }
            idByUuid[plan.uuid] = id
        }
        return idByUuid
    }

    /**
     * Applies products and returns both links needed later: uuid -> local id, and uuid -> the
     * canonical product uuid (so a stock row that still names a merged duplicate lands on the
     * surviving product).
     */
    private suspend fun applyProducts(
        rows: List<SyncObject>,
        categoryIdByUuid: Map<String, Long>,
        preferredUuids: Set<String>,
    ): Pair<HashMap<String, Long>, HashMap<String, String>> {
        val incoming = LinkedHashMap<String, SyncObject>()
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isNotEmpty()) incoming.putIfAbsent(uuid, row)
        }
        val locals = dao.snapshotProducts()
        val localsByUuid = locals.filter { it.uuid.isNotBlank() }.associateBy { it.uuid }
        val usedBarcodes = HashSet<String>()
        locals.forEach { usedBarcodes += it.barcode }
        incoming.values.forEach { row ->
            val barcode = row["barcode"].syncStr()
            if (barcode.isNotEmpty()) usedBarcodes += barcode
        }
        val finalBarcodeByUuid = HashMap<String, String>()
        incoming.forEach { (uuid, row) ->
            val barcode = row["barcode"].syncStr()
            finalBarcodeByUuid[uuid] = if (barcode.isNotEmpty()) {
                barcode
            } else {
                /* A hub row can lack a barcode (older web data). Reuse the barcode this device
                   already minted for that uuid; generating a fresh one every pull would make the
                   product's identity churn without anything actually changing. */
                localsByUuid[uuid]?.barcode?.takeIf { it.isNotEmpty() }
                    ?: uniqueBarcode(usedBarcodes, uuid)
            }
        }
        val plans = planKeyed(
            incoming.keys.map { it to finalBarcodeByUuid.getValue(it) },
            locals,
            Product::id,
            Product::uuid,
            Product::barcode,
            preferredUuids,
        )
        plans.forEach { plan ->
            val row = plan.row ?: return@forEach
            if (plan.previousKey == plan.key) return@forEach
            dao.updateProductRecord(row.copy(barcode = uniqueBarcode(usedBarcodes, plan.uuid)))
        }
        val targetIds = plans.mapNotNull { it.row?.id }.toHashSet()
        val finalBarcodes = plans.mapTo(HashSet()) { it.key }
        locals.forEach { row ->
            if (row.id !in targetIds && row.barcode in finalBarcodes) {
                dao.updateProductRecord(row.copy(barcode = uniqueBarcode(usedBarcodes, "local-" + row.id)))
            }
        }
        val idByUuid = HashMap<String, Long>()
        val productUuidByUuid = HashMap<String, String>()
        plans.forEach { plan ->
            val row = incoming[plan.uuid] ?: return@forEach
            val base = plan.row ?: Product(
                id = 0L,
                barcode = plan.key,
                name = "",
                quantity = 0,
                uuid = plan.uuid,
            )
            val hash = row["imageHash"].syncStr()
            val localImage = base.imagePath
                ?: if (hash.isNotEmpty()) {
                    locals.firstOrNull { it.imageHash == hash && it.imagePath != null }?.imagePath
                } else {
                    null
                }
                ?: SyncImageStore.blobFileName(hash)?.takeIf {
                    hash.isNotEmpty() && SyncImageStore.blobFile(context, hash)?.exists() == true
                }
            val next = base.copy(
                name = row["name"].syncStr(),
                barcode = plan.key,
                priceCents = row["priceCents"].syncNum(),
                categoryId = categoryIdByUuid[row["categoryUuid"].syncStr()],
                imageHash = hash,
                imagePath = localImage ?: base.imagePath,
                uuid = plan.uuid,
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            val id = if (plan.row != null) {
                dao.updateProductRecord(next)
                plan.row.id
            } else {
                dao.insertProductRecord(next)
            }
            plan.aliases.forEach {
                if (!idByUuid.containsKey(it)) idByUuid[it] = id
                if (!productUuidByUuid.containsKey(it)) productUuidByUuid[it] = plan.uuid
            }
            idByUuid[plan.uuid] = id
            productUuidByUuid[plan.uuid] = plan.uuid
        }
        return idByUuid to productUuidByUuid
    }

    private suspend fun applyPromos(
        rows: List<SyncObject>,
        categoryIdByUuid: Map<String, Long>,
        productIdByUuid: Map<String, Long>,
    ) {
        val byUuid = LinkedHashMap<String, Promo>()
        dao.snapshotPromos().forEach { byUuid[it.uuid] = it }
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val cur = byUuid[uuid]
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
                startsAt = row["startsAt"].let {
                    if (it == null || it is com.example.stockapplication.data.JsonParser.JsonNull) null else it.syncNum()
                },
                endsAt = row["endsAt"].let {
                    if (it == null || it is com.example.stockapplication.data.JsonParser.JsonNull) null else it.syncNum()
                },
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            if (cur == null) byUuid[uuid] = next.copy(id = dao.insertPromoRecord(next))
            else {
                dao.updatePromoRecord(next)
                byUuid[uuid] = next
            }
        }
    }

    private suspend fun applyEvents(rows: List<SyncObject>) {
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val cur = dao.findEventByUuid(uuid)
            val next = Event(
                id = cur?.id ?: 0L,
                name = row["name"].syncStr(),
                startAt = row["startAt"].syncNum(),
                endAt = row["endAt"].syncNum(),
                place = row["place"].syncStr(),
                notes = row["notes"].syncStr(),
                archived = row["archived"].syncTruthy(),
                uuid = uuid,
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            if (cur == null) dao.insertEventRecord(next) else dao.updateEventRecord(next)
        }
    }

    private suspend fun applyEventCosts(rows: List<SyncObject>) {
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            dao.upsertEventCost(
                EventCost(
                    uuid = uuid,
                    eventUuid = row["eventUuid"].syncStr(),
                    label = row["label"].syncStr(),
                    amountCents = row["amountCents"].syncNum(),
                    spentAt = row["spentAt"].syncNum(),
                    note = row["note"].syncStr(),
                    deviceId = row["deviceId"].syncStr(),
                    at = row["at"].syncNum(),
                    seq = row["seq"].syncNum(),
                    dirty = row["dirty"].syncNum().toInt(),
                )
            )
        }
    }

    private suspend fun applyEntries(
        rows: List<SyncObject>,
        providerIdByUuid: Map<String, Long>,
    ): HashMap<String, String> {
        val byUuid = LinkedHashMap<String, MaterialEntry>()
        dao.snapshotMaterialEntries().forEach {
            if (it.uuid.isNotBlank()) byUuid.putIfAbsent(it.uuid, it)
        }
        val idByUuid = HashMap<String, String>()
        val usedEntryIds = byUuid.values.mapTo(HashSet()) { it.entryId }
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty() || idByUuid.containsKey(uuid)) return@forEach
            val cur = byUuid[uuid]
            var entryId = if (cur != null) {
                cur.entryId
            } else {
                row["entryId"].syncStr().ifBlank { "ENT-" + uuid.take(8) }
            }
            if (cur == null) {
                var suffix = 2
                while (entryId in usedEntryIds || dao.findMaterialEntry(entryId) != null) {
                    entryId = "ENT-" + uuid.take(8) + "-" + suffix
                    suffix++
                }
            }
            usedEntryIds += entryId
            val next = (cur ?: MaterialEntry(
                entryId = entryId,
                providerId = null,
                providerName = "",
                purchasedAt = 0L,
                totalCents = 0L,
                lineCount = 0,
                uuid = uuid,
            )).copy(
                entryId = entryId,
                providerId = providerIdByUuid[row["providerUuid"].syncStr()],
                providerName = row["providerName"].syncStr(),
                purchasedAt = row["purchasedAt"].syncNum(),
                reference = row["reference"].syncStr(),
                note = row["note"].syncStr(),
                totalCents = row["totalCents"].syncNum(),
                lineCount = row["lineCount"].syncNum().toInt(),
                uuid = uuid,
                at = row["at"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
            )
            if (cur == null) dao.insertMaterialEntryRecord(next)
            else dao.updateMaterialEntryRecord(next)
            idByUuid[uuid] = entryId
        }
        return idByUuid
    }

    /**
     * Rebuilds purchase lines from the merged set: the `(entryId, materialId)` pair is unique
     * locally but a hub can describe the same pair twice under different uuids. Rows that predate
     * the uuid backfill are retained at the end, unlinked if their pair was already taken, so a
     * failed backfill cannot silently delete purchase history.
     */
    private suspend fun rebuildEntryLines(
        rows: List<SyncObject>,
        entryIdByUuid: Map<String, String>,
        materialIdByUuid: Map<String, Long>,
    ) {
        val blank = dao.snapshotMaterialEntryLines().filter { it.uuid.isBlank() }
        dao.clearAllMaterialEntryLines()
        val seenUuids = HashSet<String>()
        val seenPairs = HashSet<String>()
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty() || !seenUuids.add(uuid)) return@forEach
            val entryId = entryIdByUuid[row["entryUuid"].syncStr()] ?: return@forEach
            val materialId = materialIdByUuid[row["materialUuid"].syncStr()]
            if (materialId != null && !seenPairs.add("$entryId|$materialId")) return@forEach
            dao.insertMaterialEntryLineRecord(
                MaterialEntryLine(
                    entryId = entryId,
                    materialId = materialId,
                    materialName = row["materialName"].syncStr(),
                    unit = MaterialUnit.fromId(row["unit"].syncStr()),
                    customUnit = row["customUnit"].syncStr(),
                    quantity = row["quantity"].syncNum().toInt(),
                    unitCostCents = row["unitCostCents"].syncNum(),
                    uuid = uuid,
                    at = row["at"].syncNum(),
                    dirty = row["dirty"].syncNum().toInt(),
                )
            )
        }
        blank.forEach { line ->
            if (dao.findMaterialEntry(line.entryId) == null) return@forEach
            val materialId = line.materialId?.takeIf { dao.findMaterial(it) != null }
            val key = materialId?.let { "${line.entryId}|$it" }
            val preserved = if (key == null || seenPairs.add(key)) line else line.copy(materialId = null)
            runCatching { dao.insertMaterialEntryLineRecord(preserved.copy(id = 0L)) }
        }
    }

    /** Recipes have the same local pair rule as purchase lines, so they are rebuilt the same way. */
    private suspend fun rebuildRecipes(
        rows: List<SyncObject>,
        productIdByUuid: Map<String, Long>,
        materialIdByUuid: Map<String, Long>,
    ) {
        val blank = dao.snapshotProductMaterials().filter { it.uuid.isBlank() }
        dao.clearAllProductMaterials()
        val seenUuids = HashSet<String>()
        val seenPairs = HashSet<String>()
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty() || !seenUuids.add(uuid)) return@forEach
            val productId = productIdByUuid[row["productUuid"].syncStr()] ?: return@forEach
            val materialId = materialIdByUuid[row["materialUuid"].syncStr()]
            if (materialId != null && !seenPairs.add("$productId|$materialId")) return@forEach
            dao.insertProductMaterialRecord(
                ProductMaterial(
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
            )
        }
        blank.forEach { line ->
            if (dao.findById(line.productId) == null) return@forEach
            val materialId = line.materialId?.takeIf { dao.findMaterial(it) != null }
            val key = materialId?.let { "${line.productId}|$it" }
            val preserved = if (key == null || seenPairs.add(key)) line else line.copy(materialId = null)
            runCatching { dao.insertProductMaterialRecord(preserved.copy(id = 0L)) }
        }
    }

    /** Tag links are a pure set of pairs; rebuilding also covers two hub tags that merged. */
    private suspend fun rebuildTagLinks(
        rows: List<SyncObject>,
        productIdByUuid: Map<String, Long>,
        tagIdByUuid: Map<String, Long>,
    ) {
        dao.clearAllProductTags()
        val seen = HashSet<String>()
        rows.forEach { row ->
            val productId = productIdByUuid[row["productUuid"].syncStr()] ?: return@forEach
            val tagId = tagIdByUuid[row["tagUuid"].syncStr()] ?: return@forEach
            if (seen.add("$productId|$tagId")) {
                dao.insertProductTag(com.example.stockapplication.data.ProductTag(productId, tagId))
            }
        }
    }

    private suspend fun applyOrders(rows: List<SyncObject>): HashMap<String, SaleOrder> {
        val byUuid = HashMap<String, SaleOrder>()
        dao.snapshotOrders().forEach { if (it.uuid.isNotBlank()) byUuid.putIfAbsent(it.uuid, it) }
        val usedIds = byUuid.values.mapTo(HashSet()) { it.orderId }
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty() || byUuid.containsKey(uuid)) return@forEach
            var orderId = row["orderId"].syncStr().ifBlank { "ORD-" + uuid.take(8) }
            var suffix = 2
            while (orderId in usedIds || dao.findOrder(orderId) != null) {
                orderId = "ORD-" + uuid.take(8) + "-" + suffix
                suffix++
            }
            usedIds += orderId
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
                eventUuid = row["eventUuid"].syncStr(),
            )
            dao.insertOrderRecord(next)
            byUuid[uuid] = next
        }
        return byUuid
    }

    private suspend fun applySales(
        rows: List<SyncObject>,
        productIdByUuid: Map<String, Long>,
        orderByUuid: Map<String, SaleOrder>,
    ) {
        val seen = HashSet<String>()
        dao.snapshotSales().forEach { if (it.uuid.isNotBlank()) seen.add(it.uuid) }
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty() || uuid in seen) return@forEach
            val productId = productIdByUuid[row["productUuid"].syncStr()] ?: return@forEach
            val orderId = orderByUuid[row["orderUuid"].syncStr()]?.orderId ?: ""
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
            seen.add(uuid)
        }
    }

    private suspend fun applyRequestsAndTombstones(state: SyncObject) {
        dao.upsertRequests(SyncEngine.list(state, "requests").objects().map { row ->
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
    }

    private suspend fun applyStock(
        state: SyncObject,
        me: String,
        productIdByUuid: Map<String, Long>,
        productUuidByUuid: Map<String, String>,
    ) {
        dao.clearAllLocationStock()
        val rows = SyncEngine.list(state, "stock").objects()
        val others = rows
            .filter { it["locationId"].syncStr() != me && it["productUuid"].syncStr().isNotEmpty() }
            .mapNotNull { row ->
                val productUuid = productUuidByUuid[row["productUuid"].syncStr()] ?: return@mapNotNull null
                LocationStock(
                    productUuid = productUuid,
                    locationId = row["locationId"].syncStr(),
                    quantity = row["quantity"].syncNum().toInt(),
                    at = row["at"].syncNum(),
                    seq = row["seq"].syncNum(),
                    reason = row["reason"].syncStr(),
                )
            }
        if (others.isNotEmpty()) dao.upsertLocationStock(others)

        rows.forEach { row ->
            if (row["locationId"].syncStr() != me) return@forEach
            val productId = productIdByUuid[row["productUuid"].syncStr()] ?: return@forEach
            val product = dao.findById(productId) ?: return@forEach
            dao.updateProductRecord(
                product.copy(
                    quantity = row["quantity"].syncNum().toInt(),
                    stockSeq = row["seq"].syncNum(),
                    stockAt = maxOf(product.stockAt, row["at"].syncNum()),
                    stockDirty = row["dirty"].syncNum().toInt(),
                )
            )
        }
    }

    /**
     * Persists incoming stock events and rebuilds the affected product quantities.
     *
     * Rebuilding from the ledger (rather than adding only the new deltas) makes this idempotent:
     * an event already in the table contributes exactly once, whether it arrived in this merge or
     * a previous one. Products with no events keep their existing count, which is what lets a v13
     * database open before its one-time opening balance is written.
     */
    private suspend fun applyStockEvents(
        rows: List<SyncObject>,
        productUuidByUuid: Map<String, String> = emptyMap(),
    ) {
        if (rows.isEmpty()) return
        fun canonical(productUuid: String): String = productUuidByUuid[productUuid] ?: productUuid
        val stored = dao.snapshotStockEvents().associateBy { it.uuid }
        val incoming = ArrayList<StockEvent>()
        rows.forEach { row ->
            val uuid = row["uuid"].syncStr()
            if (uuid.isEmpty()) return@forEach
            val event = StockEvent(
                uuid = uuid,
                productUuid = canonical(row["productUuid"].syncStr()),
                poolId = row["poolId"].syncStr(),
                delta = row["delta"].syncNum().toInt(),
                reason = row["reason"].syncStr(),
                kind = row["kind"].syncStr().ifEmpty { StockEventKind.DELTA },
                baseSeq = row["baseSeq"].syncNum(),
                baseAt = row["baseAt"].syncNum(),
                deviceId = row["deviceId"].syncStr(),
                sourceUuid = row["sourceUuid"].syncStr(),
                at = row["at"].syncNum(),
                seq = row["seq"].syncNum(),
                dirty = row["dirty"].syncNum().toInt(),
                conflicted = row["conflicted"].syncNum().toInt(),
            )
            if (event.productUuid.isEmpty() || event.poolId.isEmpty()) return@forEach
            val current = stored[uuid]
            if (current == null) {
                incoming += event
            } else {
                if (current.conflicted == 0 && event.conflicted != 0) {
                    dao.setStockEventConflicted(uuid, 1)
                }
                if (current.dirty != 0 && current.productUuid != event.productUuid) {
                    incoming += current.copy(productUuid = event.productUuid)
                }
            }
        }
        if (incoming.isNotEmpty()) dao.upsertStockEvents(incoming)
        /* A duplicate product merged into its canonical row must not publish its unpushed event
           under the dead alias uuid; other devices may not know that alias. */
        dao.snapshotStockEvents().forEach { event ->
            if (event.dirty != 0) {
                val canonicalUuid = canonical(event.productUuid)
                if (canonicalUuid != event.productUuid) {
                    dao.upsertStockEvent(event.copy(productUuid = canonicalUuid))
                }
            }
        }

        val products = dao.snapshotProducts().associateBy { it.uuid }
        dao.snapshotStockEvents()
            .groupBy { canonical(it.productUuid) }
            .forEach { (productUuid, events) ->
                val product = products[productUuid] ?: return@forEach
                val ledger = StockLedger.materialize(0, events)
                ledger.conflicts.forEach { dao.setStockEventConflicted(it.uuid, 1) }
                dao.updateProductRecord(
                    product.copy(
                        quantity = ledger.quantity,
                        stockAt = maxOf(product.stockAt, events.maxOfOrNull { it.at } ?: 0L),
                        stockSeq = maxOf(product.stockSeq, events.maxOfOrNull { it.seq } ?: 0L),
                        stockDirty = 0,
                    )
                )
            }
    }

    private suspend fun applyImages(state: SyncObject) {
        dao.clearAllSyncImages()
        dao.upsertSyncImages(SyncEngine.list(state, "images").objects().mapNotNull { raw ->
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

    /**
     * Writes a merged state back into Room as a plain diff.
     *
     * The merged state already contains this device's protected pending work, so there is nothing
     * left to decide here: update what is present, insert what is new, drop catalogue rows a
     * tombstone hid. Raw DAO writes are used throughout — none of them re-stamp `dirty`, because a
     * merge is not an edit.
     *
     * ## Natural keys are reconciled before anything is written
     *
     * A uuid is the wire identity, but Room additionally enforces local natural keys: category,
     * tag, provider and material names, product barcodes, recipe pairs and purchase-line pairs.
     * Two devices can independently create "Drinks" (or the same barcode), and a hub assembled
     * from both is valid sync data that the local schema cannot store twice. Every one of those
     * keys is therefore planned up front: the first record keeps the row, duplicates become
     * aliases of it, and a local row with the same key but a different uuid adopts the hub uuid.
     * That makes the write order irrelevant and keeps a constraint from aborting the merge.
     *
     * [hubState] is the hub's own view before this device's unpushed work. Its uuids win a
     * natural-key collision, so repeated pulls do not oscillate between a local-only uuid and the
     * hub uuid.
     */
    suspend fun applyState(
        state: SyncObject,
        cfg: SyncConfig,
        hubState: SyncObject? = null,
    ) {
        val me = cfg.locationId
        val categories = SyncEngine.list(state, "categories").objects()
        val tags = SyncEngine.list(state, "tags").objects()
        val products = SyncEngine.list(state, "products").objects()
        val promos = SyncEngine.list(state, "promos").objects()
        val events = SyncEngine.list(state, "events").objects()
        val eventCosts = SyncEngine.list(state, "eventCosts").objects()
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
        val keepEvents = events.uuidSet()
        val keepEventCosts = eventCosts.uuidSet()
        val keepProviders = providers.uuidSet()
        val keepMaterials = materials.uuidSet()
        val keepEntries = entries.uuidSet()
        val keepEntryLines = entryLines.uuidSet()
        val keepProductMaterials = productMaterials.uuidSet()
        val keepOrders = orders.uuidSet()
        val keepLines = lines.uuidSet()

        dao.snapshotCategories().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepCategories) dao.deleteCategoryByUuid(it.uuid) }
        dao.snapshotTags().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepTags) dao.deleteTagByUuid(it.uuid) }
        dao.snapshotProducts().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepProducts) dao.deleteProductByUuid(it.uuid) }
        dao.snapshotPromos().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepPromos) dao.deletePromoByUuid(it.uuid) }
        dao.snapshotEvents().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepEvents) dao.deleteEventByUuid(it.uuid) }
        dao.snapshotEventCosts().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepEventCosts) dao.deleteEventCostByUuid(it.uuid) }
        dao.snapshotProviders().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepProviders) dao.deleteProviderByUuid(it.uuid) }
        dao.snapshotMaterials().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepMaterials) dao.deleteMaterialByUuid(it.uuid) }
        dao.snapshotMaterialEntries().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepEntries) dao.deleteMaterialEntryByUuid(it.uuid) }
        dao.snapshotMaterialEntryLines().forEach {
            if (it.uuid.isNotBlank() && it.uuid !in keepEntryLines) dao.deleteMaterialEntryLineByUuid(it.uuid)
        }
        dao.snapshotProductMaterials().forEach {
            if (it.uuid.isNotBlank() && it.uuid !in keepProductMaterials) dao.deleteProductMaterialByUuid(it.uuid)
        }
        /* Orders and sale lines are append-only on the wire, but a cleanup revision can hide old
           duplicates with tombstones. Drop local rows the synced state no longer contains. */
        dao.snapshotOrders().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepOrders) dao.deleteOrderRecord(it) }
        dao.snapshotSales().forEach { if (it.uuid.isNotBlank() && it.uuid !in keepLines) dao.deleteSaleRecord(it) }

        val preferredCategories = hubState?.let { SyncEngine.list(it, "categories").objects().uuidSet() }.orEmpty()
        val preferredTags = hubState?.let { SyncEngine.list(it, "tags").objects().uuidSet() }.orEmpty()
        val preferredProducts = hubState?.let { SyncEngine.list(it, "products").objects().uuidSet() }.orEmpty()
        val preferredProviders = hubState?.let { SyncEngine.list(it, "providers").objects().uuidSet() }.orEmpty()
        val preferredMaterials = hubState?.let { SyncEngine.list(it, "materials").objects().uuidSet() }.orEmpty()

        val categoryIdByUuid = applyCategories(categories, preferredCategories)
        val tagIdByUuid = applyTags(tags, preferredTags)
        val providerIdByUuid = applyProviders(providers, preferredProviders)
        val materialIdByUuid = applyMaterials(materials, preferredMaterials)
        val (productIdByUuid, productUuidByUuid) = applyProducts(products, categoryIdByUuid, preferredProducts)
        applyPromos(promos, categoryIdByUuid, productIdByUuid)
        applyEvents(events)
        applyEventCosts(eventCosts)
        val entryIdByUuid = applyEntries(entries, providerIdByUuid)
        rebuildEntryLines(entryLines, entryIdByUuid, materialIdByUuid)
        rebuildRecipes(productMaterials, productIdByUuid, materialIdByUuid)
        rebuildTagLinks(productTags, productIdByUuid, tagIdByUuid)
        val orderByUuid = applyOrders(orders)
        applySales(lines, productIdByUuid, orderByUuid)
        applyRequestsAndTombstones(state)
        applyStock(state, me, productIdByUuid, productUuidByUuid)
        applyStockEvents(SyncEngine.list(state, "stockEvents").objects(), productUuidByUuid)
        applyImages(state)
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
            "events" to "events",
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
            "events" to "event",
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

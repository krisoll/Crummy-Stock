package com.example.stockapplication.data.sync

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.example.stockapplication.data.Category
import com.example.stockapplication.data.DiscountType
import com.example.stockapplication.data.Event
import com.example.stockapplication.data.Material
import com.example.stockapplication.data.MaterialEntry
import com.example.stockapplication.data.MaterialEntryLine
import com.example.stockapplication.data.MaterialUnit
import com.example.stockapplication.data.Product
import com.example.stockapplication.data.ProductMaterial
import com.example.stockapplication.data.Promo
import com.example.stockapplication.data.PromoKind
import com.example.stockapplication.data.Provider
import com.example.stockapplication.data.StockDao
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.SyncLocation
import com.example.stockapplication.data.SyncRequest
import com.example.stockapplication.data.SyncRoleSub
import com.example.stockapplication.data.Tag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/** What the Sync screen renders. Kept separate from [SyncConfig] so a failed sync never lossily
 * round-trips the user's settings. */
data class SyncUiState(
    val config: SyncConfig = SyncConfig(),
    val busy: Boolean = false,
    val progress: String = "",
    val error: String = "",
    val lastMessage: String = "",
    val report: SyncReport? = null,
    val locations: List<SyncLocation> = emptyList(),
    val requests: List<SyncRequest> = emptyList(),
    /** Stocktakes that arrived against a newer revision and were not applied. */
    val conflictedStockEvents: List<com.example.stockapplication.data.StockEvent> = emptyList(),
    /** Non-null when the user has to decide how local stock joins the hub's shared pool. */
    val poolJoin: SyncPoolJoin? = null,
)

/**
 * The app's single entry point to sync: settings, the session, and the small main-side actions.
 *
 * It is deliberately not a background service. Nothing runs unless the user presses a button or
 * accepts the one prompt shown after launch, and the prompt never syncs on its own
 * (docs/SYNC.md §1, §9).
 */
class SyncManager(
    private val context: Context,
    private val db: StockDatabase,
    private val dao: StockDao,
) {
    private val store = SyncConfigStore(context)
    private val bridge = SyncBridge(context, dao)
    private val baseStore = SyncBaseStore(context)
    private val _state = MutableStateFlow(SyncUiState())
    val state: StateFlow<SyncUiState> = _state.asStateFlow()

    /**
     * Sync is owned by the manager, not by whichever screen pressed the button. Leaving the Sync
     * screen or rotating the activity cancels a rememberCoroutineScope, and a sync caught in that
     * cancellation would otherwise stop halfway and show "rememberCoroutineScope left the
     * composition" as an error. The manager lives for the whole process, so the work finishes.
     */
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Local work still waiting for a push; drives the colour-coded sync badge. */
    val pendingChanges: Flow<Int> = dao.observePendingChangeCount()

    private var initialized = false

    /** Loads settings and mints this installation's identity once. Safe to call repeatedly. */
    suspend fun initialize(defaultLocation: String, defaultDevice: String) {
        val loaded = store.load()
        val withIdentity = store.ensureIdentity(loaded, defaultLocation, defaultDevice)
        if (withIdentity != loaded) store.save(withIdentity)
        withContext(Dispatchers.IO) { dao.ensureOpeningStockEvents() }
        _state.value = _state.value.copy(config = withIdentity)
        refreshLists()
        initialized = true
    }

    suspend fun saveConfig(config: SyncConfig) {
        val clean = store.ensureIdentity(config, config.locationName.ifBlank { "Main shop" }, config.deviceName.ifBlank { "This phone" })
        store.save(clean)
        _state.value = _state.value.copy(config = clean, error = "")
        refreshLists()
    }

    suspend fun refreshLists() = withContext(Dispatchers.IO) {
        _state.value = _state.value.copy(
            locations = dao.getAllSyncLocations(),
            requests = dao.getRequests().filter { it.resolved == 0 },
            conflictedStockEvents = dao.snapshotStockEvents().filter { it.conflicted != 0 },
        )
    }

    suspend fun sync(mode: SyncMode): SyncReport? = withContext(Dispatchers.IO) {
        if (_state.value.busy) return@withContext null
        _state.value = _state.value.copy(busy = true, error = "", progress = "Connecting…")
        try {
            val config = _state.value.config
            val runner = SyncRunner(context, db, dao, bridge, store, config)
            val report = runner.run(mode)
            val saved = store.load()
            _state.value = _state.value.copy(
                busy = false,
                progress = "",
                config = saved,
                lastMessage = report.message,
                report = report,
                error = "",
            )
            refreshLists()
            report
        } catch (join: SharedPoolJoinRequiredException) {
            _state.value = _state.value.copy(
                busy = false,
                progress = "",
                error = "",
                lastMessage = "",
                poolJoin = SyncPoolJoin(join.hubPoolId, join.localEventCount),
            )
            null
        } catch (cancelled: CancellationException) {
            /* Cancellation is not a sync failure. Clear the in-flight marker and let the caller's
               cancellation propagate without writing "…left the composition" into the error UI. */
            _state.value = _state.value.copy(busy = false, progress = "")
            throw cancelled
        } catch (error: Exception) {
            _state.value = _state.value.copy(
                busy = false,
                progress = "",
                error = error.message ?: error.toString(),
                lastMessage = "",
            )
            null
        }
    }

    /**
     * Starts a sync in the manager-owned scope, optionally saving the draft settings first.
     * Callers from Compose should use this instead of launching in a composition scope.
     */
    fun startSync(mode: SyncMode, configToSave: SyncConfig? = null) {
        if (_state.value.busy) return
        syncScope.launch {
            if (configToSave != null) saveConfig(configToSave)
            syncWithImageIndex(mode)
        }
    }

    /** Applies the Add/Replace choice and retries the sync in the manager-owned scope. */
    fun startPoolJoinResolution(addLocalStock: Boolean) {
        syncScope.launch {
            if (resolvePoolJoin(addLocalStock)) syncWithImageIndex(SyncMode.SYNC)
        }
    }

    /**
     * Resolves the shared-pool join prompt, then the caller retries the sync.
     *
     * Adding keeps the net local quantity as new opening events in the hub pool. Replacing drops
     * the local ledger and lets the hub's events define the count.
     */
    suspend fun resolvePoolJoin(addLocalStock: Boolean): Boolean = withContext(Dispatchers.IO) {
        val join = _state.value.poolJoin ?: return@withContext false
        SharedPoolJoinResolver.resolve(context, dao, join, addLocalStock)
        _state.value = _state.value.copy(poolJoin = null, error = "")
        true
    }

    fun cancelPoolJoin() {
        _state.value = _state.value.copy(poolJoin = null)
    }

    /** Runs the hashing pass a photo added before sync needs, then the requested session. */
    suspend fun syncWithImageIndex(mode: SyncMode): SyncReport? {
        withContext(Dispatchers.IO) {
            SyncImageStore.indexMissingHashes(context, dao, System.currentTimeMillis())
        }
        return sync(mode)
    }

    // ------------------------------------------------------------------ main-side actions

    /**
     * Applies a sub's catalogue proposal on main, exactly as the desktop does: main writes the
     * record itself, so the change carries main's own seq and the request retires on its own. A
     * delete proposal removes the record and leaves a tombstone.
     */
    suspend fun applyRequest(requestUuid: String): Boolean = withContext(Dispatchers.IO) {
        val request = dao.getRequests().firstOrNull { it.uuid == requestUuid } ?: return@withContext false
        val fields = runCatching { syncParseJson(request.fieldsJson) as? SyncObject }.getOrNull() ?: syncObject()
        if (fields["deleted"] == true) {
            deleteByKind(request.kind, request.targetUuid)
            markResolved(request, 1)
            refreshLists()
            return@withContext true
        }
        val ok = when (request.kind) {
            "product" -> applyProduct(request.targetUuid, fields)
            "category" -> applyCategory(request.targetUuid, fields)
            "tag" -> applyTag(request.targetUuid, fields)
            "promo" -> applyPromo(request.targetUuid, fields)
            "event" -> applyEvent(request.targetUuid, fields)
            "provider" -> applyProvider(request.targetUuid, fields)
            "material" -> applyMaterial(request.targetUuid, fields)
            "materialEntry" -> applyMaterialEntry(request.targetUuid, fields)
            "materialEntryLine" -> applyMaterialEntryLine(request.targetUuid, fields)
            "productMaterial" -> applyProductMaterial(request.targetUuid, fields)
            "productTag" -> applyProductTag(request.targetUuid, fields)
            else -> false
        }
        if (ok) markResolved(request, 1)
        refreshLists()
        ok
    }

    private suspend fun markResolved(request: SyncRequest, resolved: Int) {
        dao.upsertRequest(request.copy(resolved = resolved, dirty = 1, at = System.currentTimeMillis()))
    }

    private suspend fun deleteByKind(kind: String, uuid: String) {
        val table = when (kind) {
            "product" -> "products"
            "category" -> "categories"
            "tag" -> "tags"
            "promo" -> "promos"
            "event" -> "events"
            "provider" -> "providers"
            "material" -> "materials"
            "materialEntry" -> "material_entries"
            "materialEntryLine" -> "material_entry_lines"
            "productMaterial" -> "product_materials"
            else -> return
        }
        if (table == "material_entry_lines") {
            dao.deleteMaterialEntryLineByUuid(uuid)
            dao.insertTombstone(com.example.stockapplication.data.SyncTombstone(kind, uuid, System.currentTimeMillis(), 0L, "request", 1))
            return
        }
        dao.deleteByUuid(table, uuid)
    }

    private suspend fun applyEvent(uuid: String, fields: SyncObject): Boolean {
        val cur = dao.findEventByUuid(uuid)
        val next = Event(
            id = cur?.id ?: 0L,
            name = fields["name"]?.syncStr() ?: cur?.name ?: return false,
            startAt = fields["startAt"]?.syncNum() ?: cur?.startAt ?: 0L,
            endAt = fields["endAt"]?.syncNum() ?: cur?.endAt ?: 0L,
            place = fields["place"]?.syncStr() ?: cur?.place.orEmpty(),
            notes = fields["notes"]?.syncStr() ?: cur?.notes.orEmpty(),
            archived = fields["archived"]?.syncTruthy() ?: cur?.archived ?: false,
            uuid = uuid,
            at = System.currentTimeMillis(),
            dirty = 0,
        )
        if (cur == null) dao.insertEventRecord(next) else dao.updateEventRecord(next)
        return true
    }

    private suspend fun applyCategory(uuid: String, fields: SyncObject): Boolean {
        val cur = dao.snapshotCategories().firstOrNull { it.uuid == uuid } ?: return false
        dao.updateCategory(cur.copy(name = fields["name"].syncStr().ifEmpty { cur.name }))
        return true
    }

    private suspend fun applyTag(uuid: String, fields: SyncObject): Boolean {
        val cur = dao.snapshotTags().firstOrNull { it.uuid == uuid } ?: return false
        dao.updateTag(cur.copy(name = fields["name"].syncStr().ifEmpty { cur.name }))
        return true
    }

    private suspend fun applyProduct(uuid: String, fields: SyncObject): Boolean {
        val cur = dao.snapshotProducts().firstOrNull { it.uuid == uuid } ?: return false
        val categoryUuid = fields["categoryUuid"].syncStr()
        val categoryId = dao.snapshotCategories().firstOrNull { it.uuid == categoryUuid }?.id ?: cur.categoryId
        val hash = fields["imageHash"].syncStr()
        dao.updateProduct(
            cur.copy(
                name = fields["name"].syncStr().ifEmpty { cur.name },
                barcode = fields["barcode"].syncStr().ifEmpty { cur.barcode },
                priceCents = if (fields.containsKey("priceCents")) fields["priceCents"].syncNum() else cur.priceCents,
                categoryId = if (fields.containsKey("categoryUuid")) categoryId else cur.categoryId,
                imageHash = if (fields.containsKey("imageHash")) hash else cur.imageHash,
            )
        )
        return true
    }

    private suspend fun applyPromo(uuid: String, fields: SyncObject): Boolean {
        val cur = dao.snapshotPromos().firstOrNull { it.uuid == uuid } ?: return false
        val categoryUuid = fields["categoryUuid"].syncStr()
        val categoryId = dao.snapshotCategories().firstOrNull { it.uuid == categoryUuid }?.id
        val productIds = (fields["productUuids"] as? SyncArray).orEmpty()
            .mapNotNull { u -> dao.snapshotProducts().firstOrNull { it.uuid == u.syncStr() }?.id }
        dao.updatePromo(
            cur.copy(
                name = fields["name"].syncStr().ifEmpty { cur.name },
                kind = runCatching { PromoKind.valueOf(fields["kind"].syncStr()) }.getOrDefault(cur.kind),
                categoryId = if (fields.containsKey("categoryUuid")) categoryId else cur.categoryId,
                productIdsCsv = if (fields.containsKey("productUuids")) productIds.joinToString(",") else cur.productIdsCsv,
                thresholdQuantity = if (fields.containsKey("thresholdQuantity")) fields["thresholdQuantity"].syncNum().toInt() else cur.thresholdQuantity,
                discountType = runCatching { DiscountType.valueOf(fields["discountType"].syncStr()) }.getOrDefault(cur.discountType),
                discountPercentBasisPoints = if (fields.containsKey("discountPercentBasisPoints")) fields["discountPercentBasisPoints"].syncNum().toInt() else cur.discountPercentBasisPoints,
                discountFixedCents = if (fields.containsKey("discountFixedCents")) fields["discountFixedCents"].syncNum() else cur.discountFixedCents,
                enabled = if (fields.containsKey("enabled")) fields["enabled"].syncTruthy() else cur.enabled,
            )
        )
        return true
    }

    private suspend fun applyProvider(uuid: String, fields: SyncObject): Boolean {
        val cur = dao.snapshotProviders().firstOrNull { it.uuid == uuid } ?: return false
        dao.updateProvider(
            cur.copy(
                name = fields["name"].syncStr().ifEmpty { cur.name },
                phone = fields["phone"]?.let { fields["phone"].syncStr() } ?: cur.phone,
                address = fields["address"]?.let { fields["address"].syncStr() } ?: cur.address,
                notes = fields["notes"]?.let { fields["notes"].syncStr() } ?: cur.notes,
            )
        )
        return true
    }

    private suspend fun applyMaterial(uuid: String, fields: SyncObject): Boolean {
        val cur = dao.snapshotMaterials().firstOrNull { it.uuid == uuid } ?: return false
        dao.updateMaterial(
            cur.copy(
                name = fields["name"].syncStr().ifEmpty { cur.name },
                unit = if (fields.containsKey("unit")) MaterialUnit.fromId(fields["unit"].syncStr()) else cur.unit,
                customUnit = fields["customUnit"]?.let { fields["customUnit"].syncStr() } ?: cur.customUnit,
                notes = fields["notes"]?.let { fields["notes"].syncStr() } ?: cur.notes,
                lowStockThreshold = if (fields.containsKey("lowStockThreshold")) fields["lowStockThreshold"].syncNum().toInt() else cur.lowStockThreshold,
            )
        )
        return true
    }

    private suspend fun applyMaterialEntry(uuid: String, fields: SyncObject): Boolean {
        val cur = dao.snapshotMaterialEntries().firstOrNull { it.uuid == uuid } ?: return false
        val providerId = dao.snapshotProviders().firstOrNull { it.uuid == fields["providerUuid"].syncStr() }?.id
        dao.updateMaterialEntry(
            cur.copy(
                providerId = if (fields.containsKey("providerUuid")) providerId else cur.providerId,
                reference = fields["reference"]?.let { fields["reference"].syncStr() } ?: cur.reference,
                note = fields["note"]?.let { fields["note"].syncStr() } ?: cur.note,
            )
        )
        return true
    }

    private suspend fun applyMaterialEntryLine(uuid: String, fields: SyncObject): Boolean {
        val cur = dao.snapshotMaterialEntryLines().firstOrNull { it.uuid == uuid } ?: return false
        dao.updateMaterialEntryLineRecord(
            cur.copy(
                quantity = if (fields.containsKey("quantity")) fields["quantity"].syncNum().toInt() else cur.quantity,
                unitCostCents = if (fields.containsKey("unitCostCents")) fields["unitCostCents"].syncNum() else cur.unitCostCents,
                at = System.currentTimeMillis(),
                dirty = 1,
            )
        )
        return true
    }

    private suspend fun applyProductMaterial(uuid: String, fields: SyncObject): Boolean {
        val cur = dao.snapshotProductMaterials().firstOrNull { it.uuid == uuid } ?: return false
        dao.updateProductMaterial(
            cur.copy(
                quantityMilli = if (fields.containsKey("quantityMilli")) fields["quantityMilli"].syncNum() else cur.quantityMilli,
                at = System.currentTimeMillis(),
                dirty = 1,
            )
        )
        return true
    }

    private suspend fun applyProductTag(linkUuid: String, fields: SyncObject): Boolean {
        val productUuid = fields["productUuid"].syncStr()
        val tagUuid = fields["tagUuid"].syncStr()
        val product = dao.snapshotProducts().firstOrNull { it.uuid == productUuid } ?: return false
        val tag = dao.snapshotTags().firstOrNull { it.uuid == tagUuid } ?: return false
        dao.insertProductTag(com.example.stockapplication.data.ProductTag(product.id, tag.id))
        return true
    }

    /**
     * Accepts a transfer queued by an older app, adding the units to the shared pool as one event.
     *
     * Shared stock has no per-location transfers any more; this only drains a request that was
     * already in flight when the hub was converted. The event keeps the movement in the ledger, so
     * the next materialisation does not erase it.
     */
    suspend fun receiveTransfer(requestUuid: String): Boolean {
        val config = _state.value.config
        return withContext(Dispatchers.IO) {
            var ok = false
            db.withTransaction {
                val request = dao.getRequests().firstOrNull { it.uuid == requestUuid } ?: return@withTransaction
                if (request.kind != "transfer" || request.resolved == 1) return@withTransaction
                val fields = runCatching { syncParseJson(request.fieldsJson) as? SyncObject }.getOrNull()
                    ?: return@withTransaction
                if (fields["to"].syncStr() != config.locationId) return@withTransaction
                val delta = fields["delta"].syncNum().toInt()
                if (delta <= 0) return@withTransaction
                val product = dao.snapshotProducts().firstOrNull { it.uuid == request.targetUuid }
                    ?: return@withTransaction
                val now = System.currentTimeMillis()
                if (!dao.appendSharedStockDelta(
                        productUuid = product.uuid,
                        delta = delta,
                        reason = "transfer-in",
                        sourceUuid = request.uuid,
                        now = now,
                    )
                ) return@withTransaction
                dao.upsertRequest(request.copy(resolved = 1, dirty = 1, at = now))
                ok = true
            }
            refreshLists()
            ok
        }
    }

    /**
     * Clears this device's shop tables, requests, tombstones and stock ledger, forgets the replay
     * base, then pulls the hub from revision zero. Settings and this installation's ids stay put.
     */
    fun startResetFromHub(configToSave: SyncConfig? = null) {
        if (_state.value.busy) return
        syncScope.launch {
            if (configToSave != null) saveConfig(configToSave)
            clearLocalForHubReset()
            syncWithImageIndex(SyncMode.SYNC)
        }
    }

    suspend fun clearLocalForHubReset() = withContext(Dispatchers.IO) {
        db.withTransaction { dao.clearLocalDataForHubReset() }
        baseStore.save(null)
        val saved = store.load().copy(lastSeq = 0L, lastSyncAt = 0L, hubId = "")
        store.save(saved)
        _state.value = _state.value.copy(
            config = saved,
            error = "",
            lastMessage = "",
            report = null,
            poolJoin = null,
        )
        refreshLists()
    }

    /** Forgets the hub identity but keeps this device's own ids and settings. */
    suspend fun forgetHub() {
        val config = _state.value.config.copy(hubId = "", lastSeq = 0L, lastSyncAt = 0L)
        store.save(config)
        /* The edit base describes that hub; keeping it would make the next hub's first diff lie. */
        baseStore.save(null)
        _state.value = _state.value.copy(config = config, lastMessage = "", error = "")
    }

    /** Called by the folder picker once the user grants access. */
    fun folderDisplayName(uri: String): String = runCatching {
        android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(uri))
    }.getOrDefault(uri)
}

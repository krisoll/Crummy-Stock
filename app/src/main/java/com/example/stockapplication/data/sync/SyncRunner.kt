package com.example.stockapplication.data.sync

import android.content.Context
import androidx.room.withTransaction
import com.example.stockapplication.data.ProductImages
import com.example.stockapplication.data.StockDao
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.StockEvent
import com.example.stockapplication.data.StockEventKind
import com.example.stockapplication.data.StockPool
import com.example.stockapplication.data.SyncIds
import com.example.stockapplication.data.SyncImage
import com.example.stockapplication.data.SyncLocation
import com.example.stockapplication.data.SyncRequest
import com.example.stockapplication.data.SyncTombstone
import com.example.stockapplication.data.SyncRoleMain
import com.example.stockapplication.data.SyncRoleSub
import com.example.stockapplication.data.sync.SyncEngine.Me
import kotlinx.coroutines.delay
import kotlin.random.Random

/** How much of a session the user asked for. Pull never writes to the hub. */
enum class SyncMode { SYNC, PULL, FULL }

data class SyncConflict(
    val kind: String,
    val uuid: String,
    val localSeq: Long,
    val hubSeq: Long,
    val reason: String,
)

data class SyncReport(
    val revsRead: Int = 0,
    val photosDownloaded: Int = 0,
    val changesSent: Int = 0,
    val sentRev: String = "",
    val seq: Long = 0L,
    val conflicts: List<SyncConflict> = emptyList(),
    val message: String = "",
)

/**
 * One pull-merge-push session against a hub, ported from the desktop `syncRun`.
 *
 * The order is not negotiable: pull, merge with this device's unpushed rows, apply, then push what
 * is still dirty. A push is built on the seq the pull saw; if another device commits first, the
 * transport raises [SyncConflictException] and the whole session is re-opened, so the retry rebases
 * instead of overwriting. Four attempts, then the local changes simply stay dirty for next time —
 * nothing is ever silently discarded (docs/SYNC.md §7.3).
 */
internal class SyncRunner(
    private val context: Context,
    private val db: StockDatabase,
    private val dao: StockDao,
    private val bridge: SyncBridge,
    private val store: SyncConfigStore,
    initial: SyncConfig,
    /** Overridable for unit tests with an in-memory hub; production uses the real transports. */
    private val transportFactory: ((SyncConfig) -> SyncTransport)? = null,
) {
    private var config: SyncConfig = initial
    private val baseStore = SyncBaseStore(context)

    private class Pulled(
        val hub: SyncObject?,
        val hubOnly: SyncObject?,
        val mergedState: SyncObject?,
        val revs: Int,
        val photos: Int,
        val conflicts: List<SyncConflict>,
        val seq: Long,
        /** Set when this pull converted a v2 per-location hub into the shared pool. */
        val migratedPoolId: String? = null,
    )

    suspend fun run(mode: SyncMode): SyncReport {
        if (!config.enabled) throw IllegalStateException("Sync is off. Turn it on first.")
        if (!config.hasHub) throw IllegalStateException("Choose the hub repository or folder first.")

        var attempt = 0
        while (true) {
            val session = transport().open()
            val pulled = pull(session)
            if (mode == SyncMode.PULL) {
                store.save(config)
                return SyncReport(
                    revsRead = pulled.revs,
                    photosDownloaded = pulled.photos,
                    seq = pulled.seq,
                    conflicts = pulled.conflicts,
                    message = summary(pulled, 0),
                )
            }
            try {
                val firstBootstrap = pulled.hub == null
                val sent = push(session, pulled, mode == SyncMode.FULL || firstBootstrap)
                store.save(config)
                return SyncReport(
                    revsRead = pulled.revs,
                    photosDownloaded = pulled.photos,
                    changesSent = sent.first,
                    sentRev = sent.second,
                    seq = config.lastSeq,
                    conflicts = pulled.conflicts,
                    message = summary(pulled, sent.first),
                )
            } catch (conflict: SyncConflictException) {
                if (++attempt >= SyncEngine.PUSH_TRIES) throw conflict
                // Another device committed while this one was uploading. Back off so a slow
                // initial upload can finish; immediate retries all land inside the same window.
                delay(backoffMillis(attempt))
            }
        }
    }

    private fun backoffMillis(attempt: Int): Long =
        (500L shl (attempt - 1)).coerceAtMost(8_000L) + Random.nextLong(0L, 300L)

    private suspend fun transport(): SyncTransport =
        transportFactory?.invoke(config) ?: if (config.transport == SyncTransportKind.FOLDER) {
            FolderTransport(context, config)
        } else {
            GitHubTransport(context, config)
        }

    // ------------------------------------------------------------------ pull

    private suspend fun pull(session: SyncSession): Pulled {
        val now = System.currentTimeMillis()
        val floor = config.lastSeq
        val hub = readHub(session) ?: return Pulled(null, null, null, 0, 0, emptyList(), floor)
        adopt(hub)

        val snapshot = if (hub["snapshotSeq"].syncNum() > floor && hub["snapshotPath"].syncStr().isNotEmpty()) {
            val path = SyncPaths.join(config.prefix, hub["snapshotPath"].syncStr())
            val text = session.readText(path) ?: throw IllegalStateException("The hub snapshot is missing.")
            val parsed = syncParseJson(text) as? SyncObject
                ?: throw IllegalStateException("The hub snapshot is not valid JSON.")
            if (parsed["format"].syncStr() != SyncEngine.FMT_SNAPSHOT) {
                throw IllegalStateException("A snapshot file has an unknown format.")
            }
            parsed
        } else null

        val snapshotSeq = snapshot?.get("seq").syncNum() ?: 0L
        val start = maxOf(floor, snapshotSeq)
        val entries = (hub["revs"] as? SyncArray).orEmpty()
            .mapNotNull { it as? SyncObject }
            .filter { it["seq"].syncNum() > start }
            .sortedBy { it["seq"].syncNum() }
        var previous = start
        val revs = entries.map { entry ->
            val rel = entry["path"].syncStr().ifEmpty {
                SyncEngine.revPath(entry["seq"].syncNum(), entry["deviceId"].syncStr())
            }
            val text = session.readText(SyncPaths.join(config.prefix, rel))
                ?: throw IllegalStateException("The hub is missing $rel.")
            val rev = syncParseJson(text) as? SyncObject
                ?: throw IllegalStateException("A sync revision is not valid JSON.")
            checkRev(rev, entry, previous)
            previous = rev["seq"].syncNum()
            rev
        }

        val me = Me(config.deviceId, config.locationId, config.role)
        val ctx = syncObjectOf(
            "me" to syncObjectOf(
                "deviceId" to me.deviceId,
                "locationId" to me.locationId,
                "role" to me.role,
            ),
            "lastAppliedSeq" to floor,
            "nowMs" to now,
            "appVersion" to "android",
        )
        val localBefore = bridge.localState(config)
        val base = baseStore.load()
        /* The replay base. A hub snapshot is authoritative when this device is behind compaction;
           otherwise the stored base is the hub as this device last saw it. With no base yet, clean
           local rows are the hub's state and dirty ones are not part of it — a wide first diff,
           never a wrong one. Passing a bare `null` here would make "already up to date" look like
           an empty hub. */
        val baseSnapshot = snapshot
            ?: (base?.let { stateAt(it, floor) } ?: cleanState(localBefore, floor))
        /* What the hub believes without this device's unpushed work: the base mirror plus the
           pulled revs. A push diffs against it. */
        val hubOnly = SyncEngine.merge(
            SyncEngine.MergeInput(local = null, hub = hub, snapshot = baseSnapshot, revs = revs, ctx = ctx)
        ).state
        /* A v2 hub has no stock pool. Main is the only device allowed to converge it: it sums the
           hub's per-location counts once, replaces its own opening/opening+sales history with that
           one baseline, and the push below stamps the hub as v3. */
        val migratedPoolId = migratePerLocationHub(hub, hubOnly, localBefore, now)
        val seededStock = seedLocalStock(hub, hubOnly, localBefore, now)
        val local = if (migratedPoolId == null && !seededStock) localBefore else bridge.localState(config)
        val merged = SyncEngine.merge(
            SyncEngine.MergeInput(
                local = local,
                hub = hub,
                snapshot = baseSnapshot,
                revs = revs,
                ctx = ctx,
                base = base,
            )
        )

        /* `hubOnly` names the identities the hub already knows, so a natural-key collision on
           this device adopts the hub uuid instead of resurrecting the local-only one forever. */
        db.withTransaction { bridge.applyState(merged.state, config, hubOnly) }
        /* The local rows are now the three-way blend; the base becomes the hub's own state, so the
           next edit is measured against what the hub really has. A successful push advances it
           again to include the pushed edits. */
        baseStore.save(hubOnly)

        config = config.copy(
            lastSeq = merged.lastAppliedSeq,
            lastSyncAt = now,
            hubId = hub["hubId"].syncStr(),
        )
        adoptLocations(hub)

        val photos = downloadPhotos(session, merged.state)
        val conflicts = merged.conflicts.mapNotNull { raw ->
            val row = raw as? SyncObject ?: return@mapNotNull null
            SyncConflict(
                kind = row["kind"].syncStr(),
                uuid = row["uuid"].syncStr(),
                localSeq = row["localSeq"].syncNum(),
                hubSeq = row["hubSeq"].syncNum(),
                reason = row["reason"].syncStr(),
            )
        }
        return Pulled(
            hub = hub,
            hubOnly = hubOnly,
            mergedState = merged.state,
            revs = revs.size,
            photos = photos,
            conflicts = conflicts,
            seq = merged.lastAppliedSeq,
            migratedPoolId = migratedPoolId,
        )
    }

    /**
     * Converts a v2 per-location hub into one shared pool, once, on Main.
     *
     * The sum is built from the hub's location rows, except for Main's own location: that row is
     * replaced by the phone's live quantity so an unsynced sale on Main is not lost during the
     * migration. Returns the new pool id, or null when this is already a shared hub or this device
     * is not Main.
     */
    private suspend fun migratePerLocationHub(
        hub: SyncObject,
        hubOnly: SyncObject,
        localBefore: SyncObject,
        now: Long,
    ): String? {
        if (config.role != SyncRoleMain) return null
        if (hub["stockPoolId"].syncStr().isNotEmpty()) return null
        val poolId = SharedStockMigration.poolIdFor(hub["hubId"].syncStr())
        val sums = SharedStockMigration.openingBalances(hubOnly, localBefore, config.locationId)
        dao.replaceStockEventsWithOpeningBalances(sums, poolId, now)
        StockPool.adopt(context, poolId)
        return poolId
    }

    /**
     * Gives a device its first ledger when it meets a hub that already has a shared pool.
     *
     * Main's opening sum used this device's last published row, so the device starts from that
     * count and only the difference to its live (possibly unsynced) count is recorded. Without it
     * the first shared pull would overwrite an unsynced sale back to the hub's older figure.
     */
    private suspend fun seedLocalStock(
        hub: SyncObject,
        hubOnly: SyncObject,
        localBefore: SyncObject,
        now: Long,
    ): Boolean {
        if (StockPool.isSeedDisabled(context)) return false
        val poolId = hub["stockPoolId"].syncStr()
        if (poolId.isEmpty()) return false
        if (dao.snapshotStockEvents().isNotEmpty()) return false
        val deltas = SharedStockMigration.branchAdjustments(hubOnly, localBefore, config.locationId)
        if (deltas.isEmpty()) return false
        dao.upsertStockEvents(
            deltas.map { (productUuid, delta) ->
                StockEvent(
                    uuid = SyncIds.recordUuid(),
                    productUuid = productUuid,
                    poolId = poolId,
                    delta = delta,
                    reason = "migration",
                    kind = StockEventKind.DELTA,
                    deviceId = config.deviceId,
                    at = now,
                    dirty = 1,
                )
            }
        )
        StockPool.adopt(context, poolId)
        StockPool.markSeedDisabled(context)
        StockPool.markJoined(context, poolId)
        return true
    }

    private suspend fun readHub(session: SyncSession): SyncObject? {
        val path = SyncPaths.join(config.prefix, "hub.json")
        val text = session.readText(path) ?: return null
        val hub = syncParseJson(text) as? SyncObject
            ?: throw IllegalStateException("The hub file is not valid JSON.")
        if (hub["format"].syncStr() != SyncEngine.FMT_HUB) {
            throw IllegalStateException("That folder or repository is not a Crummy Stock hub.")
        }
        if (hub["version"].syncNum() > SyncEngine.HUB_VERSION) {
            throw IllegalStateException("The hub was written by a newer version of the app. Update this app before syncing.")
        }
        if (config.hubId.isNotEmpty() && hub["hubId"].syncStr() != config.hubId) {
            throw IllegalStateException("The hub identity changed. Check that you opened the right repository or folder.")
        }
        return hub
    }

    /** Main is whoever `hub.json` says owns the catalogue; the role follows the hub, not the phone. */
    private suspend fun adopt(hub: SyncObject) {
        val mainLocation = hub["mainLocation"].syncStr()
        if (mainLocation.isNotEmpty()) {
            val role = if (mainLocation == config.locationId) SyncRoleMain else SyncRoleSub
            if (config.role != role) config = config.copy(role = role)
        }
        if (hub["hubId"].syncStr().isNotEmpty()) config = config.copy(hubId = hub["hubId"].syncStr())
        /* A device with no ledger of its own is a fresh till: it belongs to the hub's pool from
           now on. A device that already has events keeps its own pool until the join prompt has
           decided whether those units are added to the hub or replaced by it. */
        val hubPool = hub["stockPoolId"].syncStr()
        if (hubPool.isNotEmpty()) {
            val events = dao.snapshotStockEvents()
            when {
                events.isEmpty() ||
                    events.all { it.poolId == hubPool } ||
                    StockPool.joinedPoolId(context) == hubPool -> {
                    if (StockPool.id != hubPool) StockPool.adopt(context, hubPool)
                    if (StockPool.joinedPoolId(context) != hubPool) StockPool.markJoined(context, hubPool)
                }
                else -> {
                    /* Replacing or adding local counts is a user decision (docs/SYNC.md join flow).
                       A backup restored on a synced phone lands here too: its events belong to the
                       pool they were exported from, not necessarily this hub. */
                    throw SharedPoolJoinRequiredException(
                        hubPoolId = hubPool,
                        localEventCount = events.size,
                    )
                }
            }
        }
    }

    private fun checkRev(rev: SyncObject, entry: SyncObject, previous: Long) {
        if (rev["format"].syncStr() != SyncEngine.FMT_REV) {
            throw IllegalStateException("A sync file has an unknown format. Stop and update the app.")
        }
        if (rev["version"].syncNum() > SyncEngine.VERSION) {
            throw IllegalStateException("A sync file was written by a newer version of the app.")
        }
        if (entry["seq"].syncNum() != rev["seq"].syncNum()) {
            throw IllegalStateException("The hub is damaged: a revision number does not match its index.")
        }
        if (rev["prevSeq"] != null && rev["prevSeq"].syncNum() != previous) {
            throw IllegalStateException("The hub is damaged: a revision is missing. Nothing was changed here.")
        }
        if (rev["kind"].syncStr() !in setOf("main", "sub")) {
            throw IllegalStateException("The hub is damaged: a revision has no kind.")
        }
    }

    /** The stored base with the seq the merge floor expects; a base is a state, not a snapshot file. */
    private fun stateAt(state: SyncObject, seq: Long): SyncObject {
        val out = syncClone(state) as SyncObject
        out["seq"] = seq
        return out
    }

    /**
     * The hub's likely state when this device has never stored a base: clean local rows are what
     * the hub already told us, dirty ones are not part of it.
     */
    private fun cleanState(state: SyncObject, seq: Long): SyncObject {
        val out = syncClone(state) as SyncObject
        (SyncEngine.CATALOG_KEYS + listOf("stock", "stockEvents", "requests", "images", "tombstones", "orders", "lines"))
            .forEach { key ->
                val rows = SyncEngine.list(out, key)
                val keep = rows.filter { item ->
                    val row = item as? SyncObject ?: return@filter false
                    !row["dirty"].syncTruthy()
                }
                rows.clear()
                rows.addAll(keep)
            }
        out["seq"] = seq
        return out
    }

    /** Photos are fetched only for hashes the merged catalogue names and this device lacks. */
    private suspend fun downloadPhotos(session: SyncSession, state: SyncObject): Int {
        if (!config.photos) return 0
        val wanted = LinkedHashSet<String>()
        SyncEngine.list(state, "products").forEach { raw ->
            val row = raw as? SyncObject ?: return@forEach
            val hash = row["imageHash"].syncStr().lowercase()
            if (hash.isNotEmpty() && SyncImageStore.blobFile(context, hash)?.exists() != true) wanted.add(hash)
        }
        var downloaded = 0
        wanted.forEach { hash ->
            val bytes = session.readBytes(SyncPaths.join(config.prefix, SyncEngine.blobPath(hash, "jpg"))) ?: return@forEach
            if (!SyncImageStore.writeBlob(context, hash, bytes)) return@forEach
            dao.snapshotProducts().forEach { product ->
                if (product.imageHash == hash) {
                    dao.setProductImagePath(product.id, SyncImageStore.blobFileName(hash)!!, hash)
                }
            }
            dao.upsertSyncImages(
                listOf(SyncImage(hash = hash, ext = "jpg", bytes = bytes.size.toLong(), at = System.currentTimeMillis(), seq = config.lastSeq, dirty = 0))
            )
            downloaded++
        }
        return downloaded
    }

    private suspend fun adoptLocations(hub: SyncObject) {
        val rows = (hub["locations"] as? SyncArray).orEmpty().mapNotNull { raw ->
            val row = raw as? SyncObject ?: return@mapNotNull null
            val id = row["locationId"].syncStr()
            if (id.isEmpty()) return@mapNotNull null
            SyncLocation(
                locationId = id,
                name = row["name"].syncStr().ifEmpty { id },
                role = row["role"].syncStr().ifEmpty { "sub" },
                deviceId = row["deviceId"].syncStr(),
                lastSeenAt = row["lastSeenAt"].syncNum(),
                note = row["note"].syncStr(),
                payloadJson = syncStableStringify(row),
            )
        }
        if (rows.isNotEmpty()) dao.upsertSyncLocations(rows)
    }

    // ------------------------------------------------------------------ push

    /** Returns the number of changed rows sent and the rev id. */
    private suspend fun push(session: SyncSession, pulled: Pulled, full: Boolean): Pair<Int, String> {
        val now = System.currentTimeMillis()
        if (pulled.hub == null && config.role != SyncRoleMain) {
            /* The first device into an empty hub becomes the Main inventory and seeds the hub
               with its full local state. Later devices follow the hub's main location. */
            config = config.copy(role = SyncRoleMain)
        }
        var hub = pulled.hub ?: newHub(now)
        adopt(hub)

        val local = bridge.localState(config)
        val base = baseStore.load()
        if (config.role != SyncRoleMain) {
            val requests = bridge.queueSubCatalogRequests(local, base ?: pulled.hubOnly, config)
            val existing = SyncEngine.list(local, "requests").mapNotNull { (it as? SyncObject)?.get("uuid")?.syncStr() }
            requests.forEach { raw ->
                if ((raw as? SyncObject)?.get("uuid")?.syncStr() !in existing) {
                    SyncEngine.list(local, "requests").add(raw)
                }
            }
        } else {
            bridge.markMainLinkChanges(local, base ?: pulled.hubOnly)
        }

        var rev = SyncEngine.collectRev(
            state = local,
            me = Me(config.deviceId, config.locationId, config.role),
            hubSeq = hub["seq"].syncNum(),
            now = now,
            full = full,
            appVersion = "android",
            hubState = pulled.hubOnly,
            baseState = base,
        )
        if (rev != null && !config.photos) {
            /* v2 carries images as ops; strip those, not a legacy `images` array. */
            val ops = rev["ops"] as? SyncArray
            if (ops != null) {
                ops.removeAll { (it as? SyncObject)?.get("op").syncStr() == "image" }
                (rev["changes"] as? SyncObject)?.put("images", 0L)
                if (ops.isEmpty()) rev = null
            }
        }
        if (rev == null) {
            if (pulled.hub == null) {
                /* First sync of an empty shop still creates the hub, so the next device can
                   join even if this one had no rows to send yet. */
                session.commit(emptyList(), syncStableStringify(hub), "Create sync hub")
                config = config.copy(
                    lastSeq = hub["seq"].syncNum(),
                    lastSyncAt = now,
                    hubId = hub["hubId"].syncStr(),
                )
            } else if (pulled.migratedPoolId != null) {
                /* An empty v2 shop has no stock rows to seed, but the hub still has to carry the
                   shared-pool marker so the next device joins the same model. */
                val next = syncClone(hub) as SyncObject
                next["version"] = SyncEngine.HUB_VERSION.toLong()
                next["stockPoolId"] = pulled.migratedPoolId
                next["updatedAt"] = now
                next["updatedBy"] = config.deviceId
                session.commit(emptyList(), syncStableStringify(next), "Migrate sync hub")
                config = config.copy(lastSeq = next["seq"].syncNum(), lastSyncAt = now)
            }
            return 0 to ""
        }

        val next = hubAdvance(hub, rev, now)
        pulled.migratedPoolId?.let { poolId ->
            next["version"] = SyncEngine.HUB_VERSION.toLong()
            next["stockPoolId"] = poolId
        }
        val files = ArrayList<SyncFile>()
        if (config.photos) {
            SyncEngine.list(local, "images").forEach { raw ->
                val image = raw as? SyncObject ?: return@forEach
                if (!image["dirty"].syncTruthy()) return@forEach
                val hash = image["hash"].syncStr().lowercase()
                if (hash.isEmpty()) return@forEach
                val bytes = SyncImageStore.blobFile(context, hash)?.takeIf { it.exists() }?.readBytes()
                    ?: return@forEach
                files.add(
                    SyncFile(
                        path = SyncPaths.join(config.prefix, SyncEngine.blobPath(hash, image["ext"].syncStr().ifEmpty { "jpg" })),
                        bytes = bytes,
                        keepExisting = true,
                    )
                )
            }
        }
        // Blobs and the snapshot go first; the rev follows, and `commit` adds hub.json last. A
        // reader therefore never sees a manifest naming something that is not there yet.
        files.add(
            SyncFile(
                path = SyncPaths.join(config.prefix, SyncEngine.revPath(rev["seq"].syncNum(), config.deviceId)),
                text = syncPrettyJson(rev) + "\n",
            )
        )
        if (next["compact"] == true) {
            files.add(
                SyncFile(
                    path = SyncPaths.join(config.prefix, next["snapshotPath"].syncStr()),
                    text = syncPrettyJson(snapshotFile(local, next, now)) + "\n",
                )
            )
        }
        next.remove("compact")

        session.commit(files, syncPrettyJson(next) + "\n", "Sync from " + config.locationName)

        db.withTransaction { clearDirty(rev, next["seq"].syncNum()) }
        /* The edits just pushed are on the hub now, so the base advances with them; anything still
           dirty (not collected) stays behind it and is offered again next time. */
        baseStore.save(pulled.mergedState)
        config = config.copy(lastSeq = next["seq"].syncNum(), lastSyncAt = now, hubId = next["hubId"].syncStr())
        adoptLocations(next)

        val changes = (rev["changes"] as? SyncObject)?.values?.sumOf { it.syncNum() } ?: 0L
        return changes.toInt() to rev["revId"].syncStr()
    }

    private fun newHub(now: Long): SyncObject {
        if (config.role != SyncRoleMain) {
            throw IllegalStateException(
                "The first device to sync must be the main inventory. Set this device to main, sync once, then add the others."
            )
        }
        val hubId = "hub-" + java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        return syncObjectOf(
            "format" to SyncEngine.FMT_HUB,
            "version" to SyncEngine.HUB_VERSION.toLong(),
            "hubId" to hubId,
            "createdAt" to now,
            "updatedAt" to now,
            "updatedBy" to config.deviceId,
            "seq" to 0L,
            "head" to "",
            "snapshotSeq" to 0L,
            "snapshotPath" to "",
            "catalogOwner" to config.deviceId,
            "mainLocation" to config.locationId,
            "stockPoolId" to StockPool.id,
            "locations" to syncArray().apply { add(locationRow(null, now)) },
            "devices" to syncArray().apply { add(deviceRow(now, 0L)) },
            "revs" to syncArray(),
        )
    }

    private fun hubAdvance(hub: SyncObject, rev: SyncObject, now: Long): SyncObject {
        val next = syncClone(hub) as SyncObject
        val seq = rev["seq"].syncNum()
        next["seq"] = seq
        next["head"] = rev["revId"]
        next["updatedAt"] = now
        next["updatedBy"] = config.deviceId
        if (config.role == SyncRoleMain &&
            (next["catalogOwner"].syncStr().isEmpty() || next["catalogOwner"].syncStr() == config.deviceId)
        ) {
            next["catalogOwner"] = config.deviceId
            next["mainLocation"] = config.locationId
        }
        val oldLocation = (next["locations"] as? SyncArray).orEmpty()
            .mapNotNull { it as? SyncObject }
            .firstOrNull { it["locationId"].syncStr() == config.locationId }
        val locations = syncArray()
        (next["locations"] as? SyncArray).orEmpty().forEach { raw ->
            val row = raw as? SyncObject ?: return@forEach
            if (row["locationId"].syncStr() != config.locationId) locations.add(row)
        }
        locations.add(locationRow(oldLocation, now))
        next["locations"] = locations

        val devices = syncArray()
        (next["devices"] as? SyncArray).orEmpty().forEach { raw ->
            val row = raw as? SyncObject ?: return@forEach
            if (row["deviceId"].syncStr() != config.deviceId) devices.add(row)
        }
        devices.add(deviceRow(now, seq))
        next["devices"] = devices

        val entry = syncObjectOf(
            "seq" to seq,
            "revId" to rev["revId"],
            "path" to SyncEngine.revPath(seq, config.deviceId),
            "deviceId" to config.deviceId,
            "locationId" to config.locationId,
            "kind" to rev["kind"],
            "at" to now,
            "changes" to rev["changes"],
        )
        val revs = syncArray()
        (next["revs"] as? SyncArray).orEmpty().forEach { raw ->
            val row = raw as? SyncObject ?: return@forEach
            if (row["seq"].syncNum() > next["snapshotSeq"].syncNum()) revs.add(row)
        }
        revs.add(entry)
        if (revs.size > SyncEngine.MAX_REVS) {
            next["compact"] = true
            next["snapshotSeq"] = seq
            next["snapshotPath"] = SyncEngine.snapshotPath(seq, config.deviceId)
            next["revs"] = syncArray()
        } else {
            next["revs"] = revs
        }
        return next
    }

    private fun snapshotFile(state: SyncObject, hub: SyncObject, now: Long): SyncObject {
        val out = syncObjectOf(
            "format" to SyncEngine.FMT_SNAPSHOT,
            "version" to (hub["version"].syncNum().takeIf { it > 0L } ?: SyncEngine.VERSION.toLong()),
            "hubId" to hub["hubId"],
            "seq" to hub["seq"].syncNum(),
            "at" to now,
            "deviceId" to config.deviceId,
            "catalog" to syncObject(),
            "stock" to syncArray(),
            "sales" to syncObjectOf("orders" to syncArray(), "lines" to syncArray()),
            "requests" to syncArray(),
            "images" to syncArray(),
            "tombstones" to syncArray(),
        )
        SyncEngine.CATALOG_KEYS.forEach { key ->
            val clean = syncArray()
            SyncEngine.list(state, key).forEach { raw ->
                val row = syncClone(raw) as? SyncObject ?: return@forEach
                row.remove("dirty")
                row.remove("syncSeq")
                clean.add(row)
            }
            (out["catalog"] as SyncObject)[key] = clean
        }
        fun cleanList(key: String): SyncArray {
            val clean = syncArray()
            SyncEngine.list(state, key).forEach { raw ->
                val row = syncClone(raw) as? SyncObject ?: return@forEach
                row.remove("dirty")
                row.remove("syncSeq")
                clean.add(row)
            }
            return clean
        }
        out["stock"] = cleanList("stock")
        if (SyncEngine.list(state, "stockEvents").isNotEmpty()) {
            out["stockEvents"] = cleanList("stockEvents")
        }
        out["requests"] = cleanList("requests")
        out["images"] = cleanList("images")
        out["tombstones"] = cleanList("tombstones")
        out["sales"] = syncObjectOf("orders" to cleanList("orders"), "lines" to cleanList("lines"))
        return out
    }

    private fun locationRow(old: SyncObject?, now: Long): SyncObject {
        val row = old?.let { syncClone(it) as SyncObject } ?: syncObjectOf(
            "locationId" to config.locationId,
            "createdAt" to now,
            "createdBy" to config.deviceId,
        )
        row["locationId"] = config.locationId
        row["name"] = config.locationName.ifBlank { config.locationId }
        row["role"] = config.role
        row["lastSeenAt"] = now
        row["note"] = row["note"].syncStr()
        return row
    }

    private fun deviceRow(now: Long, seq: Long): SyncObject = syncObjectOf(
        "deviceId" to config.deviceId,
        "locationId" to config.locationId,
        "name" to config.deviceName.ifBlank { config.deviceId },
        "platform" to "android",
        "appVersion" to "android",
        "lastSyncAt" to now,
        "lastSeenSeq" to seq,
    )

    // ------------------------------------------------------------------ dirty clearing

    /**
     * Clears the flags of exactly what the commit carried — never the whole table, so an edit made
     * while the push was in flight stays dirty and goes out next time (§7.1).
     */
    private suspend fun clearDirty(rev: SyncObject, seq: Long) {
        val ops = rev["ops"]
        if (ops is List<*>) {
            clearDirtyOps(ops as SyncArray, rev, seq)
            return
        }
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
        (rev["catalog"] as? SyncObject)?.forEach { (key, rows) ->
            val table = tableOf[key] ?: return@forEach
            val uuids = (rows as? SyncArray).orEmpty().mapNotNull { (it as? SyncObject)?.get("uuid")?.syncStr() }
            if (uuids.isNotEmpty()) dao.clearDirty(table, uuids)
        }
        val stockUuids = (rev["stock"] as? SyncArray).orEmpty()
            .mapNotNull { (it as? SyncObject)?.get("productUuid")?.syncStr() }
        if (stockUuids.isNotEmpty()) dao.clearProductsStockDirty(stockUuids, seq)

        (rev["sales"] as? SyncObject)?.let { sales ->
            val orders = (sales["orders"] as? SyncArray).orEmpty()
                .mapNotNull { (it as? SyncObject)?.get("uuid")?.syncStr() }
            if (orders.isNotEmpty()) dao.clearSaleOrdersDirty(orders)
            val lines = (sales["lines"] as? SyncArray).orEmpty()
                .mapNotNull { (it as? SyncObject)?.get("uuid")?.syncStr() }
            if (lines.isNotEmpty()) dao.clearSalesDirty(lines)
        }

        val requestUuids = (rev["requests"] as? SyncArray).orEmpty()
            .mapNotNull { (it as? SyncObject)?.get("uuid")?.syncStr() }
        val storedRequests = dao.getRequests().associateBy { it.uuid }
        dao.upsertRequests(
            requestUuids.mapNotNull { uuid ->
                storedRequests[uuid]?.copy(seq = seq, dirty = 0)
            }
        )

        val deletes = (rev["deletes"] as? SyncArray).orEmpty()
        val tombstones = dao.getTombstones().associateBy { it.kind + "|" + it.uuid }
        deletes.forEach { raw ->
            val row = raw as? SyncObject ?: return@forEach
            val key = row["kind"].syncStr() + "|" + row["uuid"].syncStr()
            tombstones[key]?.let { dao.insertTombstone(it.copy(seq = seq, dirty = 0)) }
        }
        /* A sub's catalogue delete left as a request rather than a delete. The tombstone stays to
           hide the row, but it stops being dirty so the proposal is not re-sent every sync. */
        if (rev["kind"].syncStr() == "sub") {
            val asked = (rev["requests"] as? SyncArray).orEmpty()
                .mapNotNull { it as? SyncObject }
                .map { it["targetUuid"].syncStr() + "|" + it["kind"].syncStr() }
                .toSet()
            dao.getTombstones().forEach { tombstone ->
                if (tombstone.seq != 0L) return@forEach
                if (tombstone.kind == "order" || tombstone.kind == "saleLine") return@forEach
                if ((tombstone.uuid + "|" + tombstone.kind) in asked) {
                    dao.insertTombstone(tombstone.copy(seq = seq, dirty = 0))
                }
            }
        }

        val hashes = (rev["images"] as? SyncArray).orEmpty()
            .mapNotNull { (it as? SyncObject)?.get("hash")?.syncStr() }
        if (hashes.isNotEmpty()) dao.clearSyncImagesDirty(hashes, seq)
    }

    /**
     * Clears the flags of a v2 op rev (docs/SYNC.md §4.3).
     *
     * Only what the commit carried is cleared: a `set` clears its row, a `stock` op clears that
     * product's stock flag, a `request`/`image` clears the stored row, and `del`/`rem` clears the
     * tombstone. A sub's catalogue delete left as a request, so its tombstone stops being dirty
     * once the proposal is in the rev.
     */
    private suspend fun clearDirtyOps(ops: SyncArray, rev: SyncObject, seq: Long) {
        val tableOf = mapOf(
            "category" to "categories",
            "tag" to "tags",
            "product" to "products",
            "promo" to "promos",
            "provider" to "providers",
            "material" to "materials",
            "materialEntry" to "material_entries",
            "materialEntryLine" to "material_entry_lines",
            "productMaterial" to "product_materials",
        )
        val storedRequests = dao.getRequests().associateBy { it.uuid }
        val tombstones = dao.getTombstones().associateBy { it.kind + "|" + it.uuid }
        ops.forEach { item ->
            val op = item as? SyncObject ?: return@forEach
            val kind = op["kind"].syncStr()
            val uuid = op["uuid"].syncStr()
            when (op["op"].syncStr()) {
                "set", "add" -> {
                    when {
                        kind == "order" -> if (uuid.isNotEmpty()) dao.clearSaleOrdersDirty(listOf(uuid))
                        kind == "line" -> if (uuid.isNotEmpty()) dao.clearSalesDirty(listOf(uuid))
                        kind == "stockEvent" -> if (uuid.isNotEmpty()) dao.clearStockEventsDirty(listOf(uuid), seq)
                        else -> tableOf[kind]?.let { table ->
                            if (uuid.isNotEmpty()) dao.clearDirty(table, listOf(uuid))
                        }
                    }
                }
                "stock" -> if (uuid.isNotEmpty()) dao.clearProductsStockDirty(listOf(uuid), seq)
                "request" -> {
                    val row = op["row"] as? SyncObject ?: return@forEach
                    storedRequests[row["uuid"].syncStr()]?.let {
                        dao.upsertRequest(it.copy(seq = seq, dirty = 0))
                    }
                }
                "del", "rem" -> {
                    tombstones[kind + "|" + uuid]?.let {
                        dao.insertTombstone(it.copy(seq = seq, dirty = 0))
                    }
                }
                "image" -> {
                    val row = op["row"] as? SyncObject ?: return@forEach
                    val hash = row["hash"].syncStr()
                    if (hash.isNotEmpty()) dao.clearSyncImagesDirty(listOf(hash), seq)
                }
            }
        }
        if (rev["kind"].syncStr() == "sub") {
            val asked = ops.mapNotNull { it as? SyncObject }
                .filter { it["op"].syncStr() == "request" }
                .mapNotNull { op ->
                    (op["row"] as? SyncObject)?.let {
                        it["targetUuid"].syncStr() + "|" + it["kind"].syncStr()
                    }
                }
                .toSet()
            dao.getTombstones().forEach { tombstone ->
                if (tombstone.seq != 0L) return@forEach
                if (tombstone.kind == "order" || tombstone.kind == "saleLine") return@forEach
                if ((tombstone.uuid + "|" + tombstone.kind) in asked) {
                    dao.insertTombstone(tombstone.copy(seq = seq, dirty = 0))
                }
            }
        }
    }

    private fun summary(pulled: Pulled, sent: Int): String {        val parts = ArrayList<String>()
        if (pulled.revs > 0) parts.add("${pulled.revs} revisions read")
        if (pulled.photos > 0) parts.add("${pulled.photos} photos downloaded")
        if (sent > 0) parts.add("$sent changes sent")
        if (parts.isEmpty()) parts.add("Already up to date")
        return parts.joinToString(" · ")
    }
}

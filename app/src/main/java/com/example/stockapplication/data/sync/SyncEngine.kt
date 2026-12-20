package com.example.stockapplication.data.sync

import com.example.stockapplication.data.StockEventKind
import java.util.UUID

/**
 * The sync hub engine, ported line for line from the desktop block marked
 * `SYNC-ENGINE-START`…`SYNC-ENGINE-END` in `release/index.html`.
 *
 * It is pure on purpose: no Room, no network, no clock, no file system. The fixtures in
 * `sync-vectors JSON files` grade this file and the desktop block against each other, so a change to
 * one without the other fails `SyncVectorTest`. The contract is docs/SYNC.md; if the two
 * implementations ever disagree, the fixtures win.
 *
 * State shape (mirrors the desktop):
 * ```
 * catalog: categories, materials, materialEntries, materialEntryLines, productMaterials,
 *          productTags, promos, providers, tags, products
 * stock: [{productUuid, locationId, quantity, at, seq, reason}]
 * sales: {orders: [...], lines: [...]}
 * requests, images, tombstones: [...]
 * ```
 * Records carry `uuid`, `at`, `seq` and `dirty`; `seq` is the rev that authored the row and is the
 * sole merge authority. The merged state deliberately has **no** top-level `seq` (docs/SYNC.md
 * §6.12); position lives in the file envelope and in [MergeResult.lastAppliedSeq].
 */
object SyncEngine {

    const val VERSION = 2

    /**
     * Hub metadata version. Rev and snapshot files stay on [VERSION] until the web companion
     * catches up; the hub version is what tells an older app that the shared-pool format is newer
     * than it can read, so it refuses before touching any stock.
     */
    const val HUB_VERSION = 3
    const val FMT_HUB = "crummystock.hub"
    const val FMT_REV = "crummystock.rev"
    const val FMT_SNAPSHOT = "crummystock.snapshot"
    const val TOMBSTONE_AGE_MS = 400L * 86400000L
    const val MAX_REVS = 200
    const val PUSH_TRIES = 6
    const val LOCK_AGE_MS = 60000L

    /** The ten collections a main rev can publish, each with the delete-kind name it answers to. */
    val CATALOG: List<Pair<String, String>> = listOf(
        "categories" to "category",
        "materials" to "material",
        "materialEntries" to "materialEntry",
        "materialEntryLines" to "materialEntryLine",
        "productMaterials" to "productMaterial",
        "productTags" to "productTag",
        "promos" to "promo",
        "events" to "event",
        "eventCosts" to "eventCost",
        "providers" to "provider",
        "tags" to "tag",
        "products" to "product",
    )
    val CATALOG_KEYS: List<String> = CATALOG.map { it.first }
    private val KIND_OF: Map<String, String> = CATALOG.toMap()
    private val KIND_NAME: Map<String, String> = CATALOG.associate { (key, kind) -> kind to key }

    fun kindOf(key: String): String = KIND_OF[key] ?: key

    fun kindName(kind: String): String? = KIND_NAME[kind]

    // ---------------------------------------------------------------- primitives

    fun pad6(value: Long): String = value.coerceAtLeast(0).toString().padStart(6, '0')

    fun revName(seq: Long, deviceId: String): String =
        "r" + pad6(seq) + "-" + deviceId.replace(Regex("[^0-9A-Za-z._-]"), "")

    fun revPath(seq: Long, deviceId: String): String = "revs/" + revName(seq, deviceId) + ".json"

    fun snapshotPath(seq: Long, deviceId: String): String =
        "snapshots/" + revName(seq, deviceId) + ".json"

    fun blobPath(hash: String, ext: String): String {
        val cleanExt = ext.lowercase().replace(Regex("[^a-z0-9]"), "").ifEmpty { "jpg" }
        return "blobs/" + hash.lowercase().replace(Regex("[^0-9a-f]"), "") + "." + cleanExt
    }

    fun prefix(value: String?): String {
        val trimmed = (value ?: "stock-sync").replace(Regex("[\\\\/]+$"), "").replace(Regex("^[\\\\/]+"), "")
        return (trimmed.ifEmpty { "stock-sync" }) + "/"
    }

    fun join(prefix: String?, rel: String): String = prefix(prefix) + rel

    // ---------------------------------------------------------------- state

    fun emptyState(): SyncObject = syncObjectOf(
        "catalog" to syncObject().apply {
            CATALOG_KEYS.forEach { put(it, syncArray()) }
        },
        "stock" to syncArray(),
        "sales" to syncObjectOf("orders" to syncArray(), "lines" to syncArray()),
        "requests" to syncArray(),
        "images" to syncArray(),
        "tombstones" to syncArray(),
    )

    fun list(state: SyncObject, key: String): SyncArray = when (key) {
        "stock" -> state.syncRows("stock")
        "stockEvents" -> state.syncRows("stockEvents")
        "requests" -> state.syncRows("requests")
        "images" -> state.syncRows("images")
        "tombstones" -> state.syncRows("tombstones")
        "orders" -> state.salesBlock().syncRows("orders")
        "lines" -> state.salesBlock().syncRows("lines")
        else -> state.catalogBlock().syncRows(key)
    }

    private fun SyncObject.catalogBlock(): SyncObject {
        var catalog = this["catalog"] as? SyncObject
        if (catalog == null) {
            catalog = syncObject()
            this["catalog"] = catalog
        }
        return catalog
    }

    private fun SyncObject.salesBlock(): SyncObject {
        var sales = this["sales"] as? SyncObject
        if (sales == null) {
            sales = syncObjectOf("orders" to syncArray(), "lines" to syncArray())
            this["sales"] = sales
        }
        return sales
    }

    private fun allLists(state: SyncObject): List<Pair<String, SyncArray>> {
        val out = ArrayList<Pair<String, SyncArray>>(16)
        CATALOG_KEYS.forEach { out.add(it to list(state, it)) }
        out.add("stock" to list(state, "stock"))
        out.add("stockEvents" to state.syncRows("stockEvents"))
        out.add("requests" to list(state, "requests"))
        out.add("images" to list(state, "images"))
        out.add("tombstones" to list(state, "tombstones"))
        out.add("orders" to list(state, "orders"))
        out.add("lines" to list(state, "lines"))
        return out
    }

    fun listKind(key: String): String = when (key) {
        "stock" -> "stock"
        "stockEvents" -> "stockEvent"
        "orders" -> "order"
        "lines" -> "saleLine"
        "requests" -> "request"
        "images" -> "image"
        "tombstones" -> "tombstone"
        else -> KIND_OF[key] ?: key
    }

    /** One key per row: uuid for records, (product, location) for stock, (kind, uuid) for tombstones. */
    fun rowKey(key: String, row: SyncObject): String = when (key) {
        "stock" -> row["productUuid"].syncStr() + "|" + row["locationId"].syncStr()
        "tombstones" -> row["kind"].syncStr() + "|" + row["uuid"].syncStr()
        "images" -> row["hash"].syncStr()
        else -> row["uuid"].syncStr()
    }

    fun find(list: SyncArray, key: String, rowKey: String): SyncObject? {
        for (item in list) {
            val row = item as? SyncObject ?: continue
            if (rowKey(key, row) == rowKey) return row
        }
        return null
    }

    private fun normaliseRow(row: SyncObject, at: Long): SyncObject {
        row["at"] = if (row["at"] == null) at else row["at"].syncNum()
        row["seq"] = row["seq"].syncNum()
        row["dirty"] = if (row["dirty"].syncTruthy()) 1L else 0L
        return row
    }

    fun normaliseState(state: SyncObject): SyncObject {
        state["sales"] = state.salesBlock()
        allLists(state).forEach { (key, rows) ->
            val keep = ArrayList<Any?>(rows.size)
            for (item in rows) {
                val row = item as? SyncObject ?: continue
                if (key != "stock" && key != "images" && key != "tombstones" && row["uuid"].syncStr().isEmpty()) continue
                if (key == "tombstones" && !(row["kind"].syncStr().isNotEmpty() && row["uuid"].syncStr().isNotEmpty())) continue
                if (key == "images" && row["hash"].syncStr().isEmpty()) continue
                if (key == "stock" && !(row["productUuid"].syncStr().isNotEmpty() && row["locationId"].syncStr().isNotEmpty())) continue
                if (key == "stockEvents" && !(
                        row["productUuid"].syncStr().isNotEmpty() &&
                            row["poolId"].syncStr().isNotEmpty()
                        )
                ) {
                    continue
                }
                keep.add(normaliseRow(row, 0L))
            }
            rows.clear()
            rows.addAll(keep)
        }
        (state["stockEvents"] as? SyncArray)?.let { if (it.isEmpty()) state.remove("stockEvents") }
        return state
    }

    fun cloneState(state: SyncObject?): SyncObject {
        val out = emptyState()
        if (state == null) return out
        CATALOG_KEYS.forEach { key -> out.catalogBlock()[key] = syncClone(list(state, key)) ?: syncArray() }
        out["stock"] = syncClone(list(state, "stock"))
        (state["stockEvents"] as? SyncArray)?.let { out["stockEvents"] = syncClone(it) }
        out["requests"] = syncClone(list(state, "requests"))
        out["images"] = syncClone(list(state, "images"))
        out["tombstones"] = syncClone(list(state, "tombstones"))
        out["sales"] = syncObjectOf(
            "orders" to syncClone(list(state, "orders")),
            "lines" to syncClone(list(state, "lines")),
        )
        return normaliseState(out)
    }

    /**
     * Order comes from the data, never from arrival: two devices replaying the same revs end up
     * with identical JSON. Display order (name, date) is a view concern.
     */
    fun rowOrder(a: SyncObject, b: SyncObject): Int {
        val ka = firstNonEmpty(a["uuid"], a["productUuid"], a["hash"], a["kind"]).syncStr()
        val kb = firstNonEmpty(b["uuid"], b["productUuid"], b["hash"], b["kind"]).syncStr()
        if (ka < kb) return -1
        if (ka > kb) return 1
        val la = firstNonEmpty(a["locationId"], a["orderUuid"]).syncStr()
        val lb = firstNonEmpty(b["locationId"], b["orderUuid"]).syncStr()
        if (la < lb) return -1
        if (la > lb) return 1
        val sa = syncStableStringify(a)
        val sb = syncStableStringify(b)
        return sa.compareTo(sb)
    }

    private fun firstNonEmpty(vararg values: Any?): Any? = values.firstOrNull { it != null && it.syncStr().isNotEmpty() }

    fun sortState(state: SyncObject): SyncObject {
        allLists(state).forEach { (_, rows) ->
            rows.sortWith { a, b -> rowOrder(a as SyncObject, b as SyncObject) }
        }
        (state["stockEvents"] as? SyncArray)?.let { if (it.isEmpty()) state.remove("stockEvents") }
        return state
    }

    // ---------------------------------------------------------------- visibility

    private fun tombFor(state: SyncObject, kind: String, uuid: String): SyncObject? {
        var best: SyncObject? = null
        list(state, "tombstones").forEach { item ->
            val tomb = item as? SyncObject ?: return@forEach
            if (tomb["kind"].syncStr() != kind || tomb["uuid"].syncStr() != uuid) return@forEach
            if (best == null || tomb["seq"].syncNum() > best!!["seq"].syncNum()) best = tomb
        }
        return best
    }

    private fun hidden(state: SyncObject, key: String, row: SyncObject): SyncObject? {
        if (key == "stock" || key == "images" || key == "requests" || key == "tombstones") return null
        if (key == "lines") {
            /* A single line can be tombstoned (duplicate cleanup); a cancelled order takes all its
               lines with it through one order tombstone. */
            val own = tombFor(state, "saleLine", row["uuid"].syncStr())
            if (own != null && own["seq"].syncNum() >= row["seq"].syncNum()) return own
            val byOrder = tombFor(state, "order", row["orderUuid"].syncStr())
            return if (byOrder != null && byOrder["seq"].syncNum() >= row["seq"].syncNum()) byOrder else null
        }
        val tomb = tombFor(state, listKind(key), row["uuid"].syncStr())
        return if (tomb != null && tomb["seq"].syncNum() >= row["seq"].syncNum()) tomb else null
    }

    private fun dropHidden(state: SyncObject): SyncObject {
        /* One tombstone index per pass: a cleanup revision can carry thousands of deletes, and
           scanning the tombstone list once per row made applying it quadratic. */
        val tombs = HashMap<String, SyncObject>()
        list(state, "tombstones").forEach { item ->
            val tomb = item as? SyncObject ?: return@forEach
            val key = tomb["kind"].syncStr() + "|" + tomb["uuid"].syncStr()
            val current = tombs[key]
            if (current == null || tomb["seq"].syncNum() > current["seq"].syncNum()) tombs[key] = tomb
        }
        allLists(state).forEach { (key, rows) ->
            if (key == "stock" || key == "images" || key == "requests" || key == "tombstones") return@forEach
            val keep = ArrayList<Any?>(rows.size)
            rows.forEach { item ->
                val row = item as? SyncObject ?: return@forEach
                val tomb = if (key == "lines") {
                    val own = tombs["saleLine|" + row["uuid"].syncStr()]
                    if (own != null && own["seq"].syncNum() >= row["seq"].syncNum()) own
                    else tombs["order|" + row["orderUuid"].syncStr()]
                } else {
                    tombs[listKind(key) + "|" + row["uuid"].syncStr()]
                }
                if (tomb == null || tomb["seq"].syncNum() < row["seq"].syncNum()) keep.add(row)
            }
            rows.clear()
            rows.addAll(keep)
        }
        return state
    }

    // ---------------------------------------------------------------- applying one rev

    private fun applyCatalog(state: SyncObject, catalog: Any?, rev: SyncObject, fromSub: Boolean) {
        /* A sub cannot rewrite the catalog: its edits leave in the same rev as requests, so dropping
           a catalog block from a sub is not data loss — it is the hub-and-spoke rule. */
        if (fromSub) return
        val cat = catalog as? SyncObject ?: return
        val seq = rev["seq"].syncNum()
        CATALOG_KEYS.forEach { key ->
            val incoming = cat[key] as? SyncArray ?: return@forEach
            val target = list(state, key)
            incoming.forEach { item ->
                val raw = item as? SyncObject ?: return@forEach
                if (raw["uuid"].syncStr().isEmpty()) return@forEach
                val row = normaliseRow(syncClone(raw) as SyncObject, rev["at"].syncNum())
                row["seq"] = seq
                row["dirty"] = 0L
                val found = find(target, key, rowKey(key, row))
                if (found == null) target.add(row)
                else if (found["seq"].syncNum() < seq) target[target.indexOf(found)] = row
            }
        }
        dropHidden(state)
    }

    private fun applyDeletes(state: SyncObject, deletes: Any?, rev: SyncObject, dropAfter: Boolean = true) {
        val list = deletes as? SyncArray ?: return
        val seq = rev["seq"].syncNum()
        val at = rev["at"].syncNum()
        list.forEach { item ->
            val delete = item as? SyncObject ?: return@forEach
            if (delete["uuid"].syncStr().isEmpty() || delete["kind"].syncStr().isEmpty()) return@forEach
            val kind = delete["kind"].syncStr()
            val uuid = delete["uuid"].syncStr()
            val current = tombFor(state, kind, uuid)
            if (current != null) {
                if (current["seq"].syncNum() < seq) {
                    current["at"] = at
                    current["seq"] = seq
                    current["reason"] = delete["reason"].syncStr()
                    current["dirty"] = 0L
                }
            } else {
                list(state, "tombstones").add(
                    syncObjectOf(
                        "kind" to kind,
                        "uuid" to uuid,
                        "at" to at,
                        "seq" to seq,
                        "reason" to delete["reason"].syncStr(),
                        "dirty" to 0L,
                    )
                )
            }
        }
        if (dropAfter) dropHidden(state)
    }

    /**
     * A request is settled when the catalog actually says what was asked for — not merely when main
     * pushed something at it. Otherwise accepting a rename would also silently close a price
     * request main chose to ignore. Kinds the rule cannot judge (transfers) keep whatever the last
     * device that touched the row said, so an ack is never recomputed away.
     */
    fun requestIsCatalog(kind: String): Boolean = KIND_NAME.containsKey(kind) || kind == "order"

    private fun requestFulfilled(state: SyncObject, request: SyncObject): Boolean {
        val kind = request["kind"].syncStr()
        if (!requestIsCatalog(kind)) return request["resolved"].syncTruthy()
        val rows = if (kind == "order") list(state, "orders") else list(state, KIND_NAME.getValue(kind))
        var row: SyncObject? = null
        for (item in rows) {
            val candidate = item as? SyncObject ?: continue
            if (candidate["uuid"].syncStr() == request["targetUuid"].syncStr()) {
                row = candidate
                break
            }
        }
        val fields = request["fields"] as? SyncObject ?: syncObject()
        /* A delete request is fulfilled by the record being gone under a fresh-enough tombstone,
           not by a row that matches — there is no row to match once main applied it. */
        if (fields["deleted"] == true) {
            if (row != null) return false
            val tomb = tombFor(state, kind, request["targetUuid"].syncStr())
            return tomb != null && tomb["seq"].syncNum() >= request["seq"].syncNum()
        }
        if (row == null || row["seq"].syncNum() < request["seq"].syncNum()) return false
        val names = fields.keys
        if (names.isEmpty()) return false
        names.forEach { name ->
            if (syncStableStringify(row!![name]) != syncStableStringify(fields[name])) return false
        }
        return true
    }

    private fun applyRequests(state: SyncObject, requests: Any?, rev: SyncObject) {
        val incoming = requests as? SyncArray ?: return
        incoming.forEach { item ->
            val raw = item as? SyncObject ?: return@forEach
            if (raw["uuid"].syncStr().isEmpty()) return@forEach
            val row = syncObjectOf(
                "uuid" to raw["uuid"].syncStr(),
                "kind" to raw["kind"].syncStr().ifEmpty { "product" },
                "targetUuid" to raw["targetUuid"].syncStr(),
                "fields" to ((raw["fields"] as? SyncObject)?.let { syncClone(it) } ?: syncObject()),
                "note" to raw["note"].syncStr(),
                "at" to (if (raw["at"].syncNum() != 0L) raw["at"].syncNum() else rev["at"].syncNum()),
                "seq" to rev["seq"].syncNum(),
                "deviceId" to (raw["deviceId"].syncStr().ifEmpty { rev["deviceId"].syncStr() }),
                "locationId" to (raw["locationId"].syncStr().ifEmpty { rev["locationId"].syncStr() }),
                /* A consumer acks a transfer by re-publishing the same request row with resolved 1,
                   so the flag has to survive the round trip instead of being recomputed away. */
                "resolved" to (if (raw["resolved"].syncTruthy()) 1L else 0L),
                "dirty" to 0L,
            )
            val current = find(list(state, "requests"), "requests", row["uuid"].syncStr())
            if (current == null) list(state, "requests").add(row)
            else if (current["seq"].syncNum() < row["seq"].syncNum()) {
                val target = list(state, "requests")
                target[target.indexOf(current)] = row
            }
        }
    }

    private fun resolveRequests(state: SyncObject) {
        list(state, "requests").forEach { item ->
            val request = item as? SyncObject ?: return@forEach
            request["resolved"] = if (requestFulfilled(state, request)) 1L else 0L
        }
    }

    private fun applyStock(state: SyncObject, stock: Any?, rev: SyncObject) {
        val rows = stock as? SyncArray ?: return
        rows.forEach { item ->
            val raw = item as? SyncObject ?: return@forEach
            if (raw["productUuid"].syncStr().isEmpty()) return@forEach
            val row = syncObjectOf(
                "productUuid" to raw["productUuid"].syncStr(),
                "locationId" to raw["locationId"].syncStr().ifEmpty { rev["locationId"].syncStr() },
                "quantity" to raw["quantity"].syncNum(),
                "at" to (if (raw["at"].syncNum() != 0L) raw["at"].syncNum() else rev["at"].syncNum()),
                "seq" to rev["seq"].syncNum(),
                "reason" to raw["reason"].syncStr(),
                "dirty" to 0L,
            )
            if (row["locationId"].syncStr().isEmpty()) return@forEach
            val target = list(state, "stock")
            val key = row["productUuid"].syncStr() + "|" + row["locationId"].syncStr()
            val current = find(target, "stock", key)
            if (current == null) target.add(row)
            else if (current["seq"].syncNum() < row["seq"].syncNum()) target[target.indexOf(current)] = row
        }
    }

    /**
     * Sales are events, not registers: the first rev to carry an order uuid owns it. A device that
     * pushed an order and then lost its dirty flag (crash, half-finished sync) can publish it again
     * without doubling the day's takings.
     */
    private fun applySales(state: SyncObject, sales: Any?, rev: SyncObject) {
        val block = sales as? SyncObject ?: return
        listOf("orders" to block["orders"], "lines" to block["lines"]).forEach { (key, value) ->
            val rows = value as? SyncArray ?: return@forEach
            val target = list(state, key)
            rows.forEach { item ->
                val raw = item as? SyncObject ?: return@forEach
                if (raw["uuid"].syncStr().isEmpty()) return@forEach
                val row = normaliseRow(syncClone(raw) as SyncObject, rev["at"].syncNum())
                row["seq"] = rev["seq"].syncNum()
                row["at"] = if (raw["at"].syncNum() != 0L) raw["at"].syncNum() else rev["at"].syncNum()
                row["dirty"] = 0L
                if (key == "orders" && row["locationId"].syncStr().isEmpty()) {
                    row["locationId"] = rev["locationId"].syncStr()
                }
                if (find(target, key, row["uuid"].syncStr()) == null) target.add(row)
            }
        }
        dropHidden(state)
    }

    private fun applyImages(state: SyncObject, images: Any?, rev: SyncObject) {
        val rows = images as? SyncArray ?: return
        rows.forEach { item ->
            val raw = item as? SyncObject ?: return@forEach
            if (raw["hash"].syncStr().isEmpty()) return@forEach
            val row = syncObjectOf(
                "hash" to raw["hash"].syncStr().lowercase(),
                "ext" to (raw["ext"].syncStr().ifEmpty { "jpg" }),
                "bytes" to raw["bytes"].syncNum(),
                "at" to (if (raw["at"].syncNum() != 0L) raw["at"].syncNum() else rev["at"].syncNum()),
                "seq" to rev["seq"].syncNum(),
                "dirty" to 0L,
            )
            if (find(list(state, "images"), "images", row["hash"].syncStr()) == null) {
                list(state, "images").add(row)
            }
        }
    }

    // ---------------------------------------------------------------- v2 operations

    /**
     * Applies a rev's operations in seq order (docs/SYNC.md §4.3).
     *
     * `set` overwrites only the fields it names, `add` is insert-if-absent, `rem`/`del` subtract,
     * and `stock` is the owning location's absolute count. Because the rev seq already orders
     * every operation, there is nothing to reconcile: two devices editing different fields of one
     * record both survive.
     */
    private fun applyOps(state: SyncObject, ops: SyncArray, rev: SyncObject) {
        val seq = rev["seq"].syncNum()
        ops.forEach { item ->
            val op = item as? SyncObject ?: return@forEach
            val at = if (op["at"] == null) rev["at"].syncNum() else op["at"].syncNum()
            val kind = op["kind"].syncStr()
            val uuid = op["uuid"].syncStr()
            when (op["op"].syncStr()) {
                "set", "add" -> {
                    /* Stock events are append-only and are emitted by every role, including a
                       branch. Their uuid is the idempotence key: a replayed rev must not subtract
                       the same sale twice. */
                    if (kind == "stockEvent") {
                        val rows = state.syncRows("stockEvents")
                        if (uuid.isEmpty()) return@forEach
                        val fields = op["fields"] as? SyncObject ?: syncObject()
                        val existing = find(rows, "stockEvents", uuid)
                        /* Events are immutable except for the conflict marker. A retried push can
                           therefore update an already-known stale stocktake so every device agrees
                           it was rejected. */
                        if (existing != null) {
                            if (fields["conflicted"].syncTruthy() && !existing["conflicted"].syncTruthy()) {
                                existing["conflicted"] = 1L
                            }
                            return@forEach
                        }
                        val row = normaliseRow(syncClone(fields) as SyncObject, at)
                        if (row["productUuid"].syncStr().isEmpty() || row["poolId"].syncStr().isEmpty()) {
                            return@forEach
                        }
                        row["conflicted"] = if (row["conflicted"].syncTruthy()) 1L else 0L
                        row["uuid"] = uuid
                        row["seq"] = seq
                        row["at"] = at
                        row["dirty"] = 0L
                        rows.add(row)
                        return@forEach
                    }
                    if (kind == "order" || kind == "line") {
                        val key = if (kind == "order") "orders" else "lines"
                        val rows = list(state, key)
                        if (find(rows, key, uuid) != null) return@forEach
                        val row = normaliseRow(syncClone(op["fields"] ?: syncObject()) as SyncObject, at)
                        row["uuid"] = uuid
                        row["seq"] = seq
                        row["at"] = at
                        row["dirty"] = 0L
                        if (kind == "order" && row["locationId"].syncStr().isEmpty()) {
                            row["locationId"] = rev["locationId"].syncStr()
                        }
                        rows.add(row)
                        return@forEach
                    }
                    /* A sub cannot rewrite the catalogue, even if a malformed rev tries: its
                       edits are requests (§6.7). */
                    if (rev["kind"].syncStr() == "sub" && kind != "eventCost") return@forEach
                    val key = if (kind == "productTag") "productTags" else KIND_NAME[kind] ?: return@forEach
                    val fields = op["fields"] as? SyncObject ?: syncObject()
                    val rows = list(state, key)
                    val current = find(rows, key, uuid)
                    if (key == "productTags") {
                        if (current == null) {
                            rows.add(
                                syncObjectOf(
                                    "uuid" to uuid,
                                    "productUuid" to fields["productUuid"].syncStr(),
                                    "tagUuid" to fields["tagUuid"].syncStr(),
                                    "at" to at,
                                    "seq" to seq,
                                    "dirty" to 0L,
                                )
                            )
                        }
                        return@forEach
                    }
                    if (current == null) {
                        val made = syncObjectOf("uuid" to uuid, "at" to at, "seq" to seq, "dirty" to 0L)
                        fields.forEach { (field, value) -> made[field] = value }
                        rows.add(made)
                    } else if (current["seq"].syncNum() <= seq) {
                        fields.forEach { (field, value) -> current[field] = value }
                        current["at"] = maxOf(current["at"].syncNum(), at)
                        current["seq"] = seq
                    }
                }

                "rem" -> {
                    val links = list(state, "productTags")
                    val current = find(links, "productTags", uuid)
                    if (current != null) links.remove(current)
                    /* The tombstone keeps later snapshots and v1 readers agreeing it is gone. */
                    val tombs = list(state, "tombstones")
                    val existing = find(tombs, "tombstones", "productTag|" + uuid)
                    val row = syncObjectOf(
                        "kind" to "productTag",
                        "uuid" to uuid,
                        "at" to at,
                        "seq" to seq,
                        "reason" to op["reason"].syncStr(),
                        "dirty" to 0L,
                    )
                    if (existing == null) tombs.add(row)
                    else if (existing["seq"].syncNum() <= seq) tombs[tombs.indexOf(existing)] = row
                }

                "del" -> applyDeletes(
                    state,
                    syncArray().apply {
                        add(syncObjectOf("kind" to kind, "uuid" to uuid, "reason" to op["reason"]))
                    },
                    rev,
                    dropAfter = false,
                )

                "stock" -> {
                    val location = op["locationId"].syncStr().ifEmpty { rev["locationId"].syncStr() }
                    if (uuid.isEmpty() || location.isEmpty()) return@forEach
                    val rows = list(state, "stock")
                    val current = find(rows, "stock", uuid + "|" + location)
                    if (current != null && current["seq"].syncNum() > seq) return@forEach
                    var value = current?.get("quantity").syncNum() ?: 0L
                    if (op["value"] != null) value = op["value"].syncNum()
                    else if (op["delta"] != null) value += op["delta"].syncNum()
                    val row = syncObjectOf(
                        "productUuid" to uuid,
                        "locationId" to location,
                        "quantity" to value,
                        "at" to at,
                        "seq" to seq,
                        "reason" to op["reason"].syncStr(),
                        "dirty" to 0L,
                    )
                    if (current == null) rows.add(row) else rows[rows.indexOf(current)] = row
                }

                "request" -> applyRequests(state, syncArray().apply { add(op["row"]) }, rev)

                "image" -> applyImages(state, syncArray().apply { add(op["row"]) }, rev)
            }
        }
        dropHidden(state)
    }

    // ---------------------------------------------------------------- local unpushed work

    /**
     * An edit that has not been pushed yet is the one thing the hub has no claim on: it is the
     * shopkeeper's latest word. It survives the merge, gets reported, and becomes the truth for
     * everybody as soon as it is pushed with the next seq.
     */
    private fun mergeLocal(state: SyncObject, local: SyncObject, base: SyncObject?, conflicts: SyncArray) {
        val mine = cloneState(local)
        allLists(state).forEach { (key, target) ->
            allLists(mine).forEach inner@{ (mineKey, rows) ->
                if (mineKey != key) return@inner
                rows.forEach { item ->
                    val row = item as? SyncObject ?: return@forEach
                    val current = find(target, key, rowKey(key, row))
                    if (current == null) {
                        target.add(syncClone(row))
                        return@forEach
                    }
                    if (row["dirty"].syncTruthy()) {
                        if (current["seq"].syncNum() > row["seq"].syncNum()) {
                            conflicts.add(
                                syncObjectOf(
                                    "kind" to listKind(key),
                                    "uuid" to rowKey(key, row),
                                    "localSeq" to row["seq"].syncNum(),
                                    "hubSeq" to current["seq"].syncNum(),
                                    "reason" to "local-unpushed",
                                )
                            )
                        }
                        val baseRow = base?.let { find(list(it, key), key, rowKey(key, row)) }
                        if (baseRow == null) {
                            target[target.indexOf(current)] = syncClone(row) as SyncObject
                            return@forEach
                        }
                        /* Three-way merge: only the fields this device changed since its base
                           travel. A remote change to a different field survives instead of being
                           overwritten by the stale copy the edit was made on top of (§6.11). */
                        row.forEach { (field, value) ->
                            if (field in BOOKKEEPING) return@forEach
                            if (syncStableStringify(baseRow[field]) != syncStableStringify(value)) {
                                current[field] = value
                            }
                        }
                        current["at"] = row["at"]
                        current["seq"] = row["seq"]
                        current["dirty"] = row["dirty"]
                        return@forEach
                    }
                    if (row["seq"].syncNum() > current["seq"].syncNum()) {
                        target[target.indexOf(current)] = syncClone(row) as SyncObject
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- entry point

    data class MergeInput(
        val local: SyncObject? = null,
        val hub: SyncObject? = null,
        val snapshot: SyncObject? = null,
        val revs: List<Any?> = emptyList(),
        val ctx: SyncObject? = null,
        val base: SyncObject? = null,
    )

    data class MergeResult(
        val state: SyncObject,
        val conflicts: SyncArray,
        val lastAppliedSeq: Long,
        val appliedRevCount: Int,
        val isMeMain: Boolean,
    )

    fun merge(input: MergeInput): MergeResult {
        val hub = input.hub ?: syncObject()
        val ctx = input.ctx ?: syncObject()
        val me = ctx["me"] as? SyncObject ?: syncObject()
        val revs = input.revs.toMutableList()
        val snapshot = input.snapshot
        val floor = maxOf(ctx["lastAppliedSeq"].syncNum(), snapshot?.get("seq").syncNum() ?: 0L)
        val state = cloneState(snapshot)
        revs.sortBy { (it as? SyncObject)?.get("seq").syncNum() ?: 0L }
        val seen = HashSet<String>()
        var highest = floor
        revs.forEach { item ->
            val rev = item as? SyncObject ?: return@forEach
            val seq = rev["seq"].syncNum()
            if (seq <= floor) return@forEach
            val id = rev["revId"].syncStr().ifEmpty { "seq-$seq" }
            if (!seen.add(id)) return@forEach
            val fromSub = rev["kind"].syncStr() == "sub"
            val ops = rev["ops"]
            if (ops is List<*>) {
                applyOps(state, ops as SyncArray, rev)
            } else {
                applyCatalog(state, rev["catalog"], rev, fromSub)
                applyDeletes(state, rev["deletes"], rev)
                applyRequests(state, rev["requests"], rev)
                applyStock(state, rev["stock"], rev)
                applySales(state, rev["sales"], rev)
                applyImages(state, rev["images"], rev)
            }
            if (seq > highest) highest = seq
        }
        val conflicts = syncArray()
        input.local?.let { mergeLocal(state, it, input.base, conflicts) }
        dropHidden(state)
        resolveRequests(state)
        val age = ctx["nowMs"].syncNum() - TOMBSTONE_AGE_MS
        if (age > 0) {
            val keep = list(state, "tombstones").filter { item ->
                (item as? SyncObject)?.get("at").syncNum()?.let { it >= age } ?: false
            }
            val tombs = list(state, "tombstones")
            tombs.clear()
            tombs.addAll(keep)
        }
        conflicts.sortWith { a, b ->
            val left = a as SyncObject
            val right = b as SyncObject
            val kindCompare = left["kind"].syncStr().compareTo(right["kind"].syncStr())
            if (kindCompare != 0) kindCompare
            else left["uuid"].syncStr().compareTo(right["uuid"].syncStr())
        }
        return MergeResult(
            state = sortState(state),
            conflicts = conflicts,
            lastAppliedSeq = maxOf(floor, hub["seq"].syncNum(), highest),
            appliedRevCount = seen.size,
            isMeMain = me["role"].syncStr() == "main",
        )
    }

    // ---------------------------------------------------------------- stock views

    fun stockFor(state: SyncObject?, locationId: String): SyncArray {
        val out = syncArray()
        list(state ?: emptyState(), "stock").forEach { item ->
            val row = item as? SyncObject ?: return@forEach
            if (row["locationId"].syncStr() == locationId) out.add(row)
        }
        out.sortWith { a, b -> rowOrder(a as SyncObject, b as SyncObject) }
        return out
    }

    fun stockByProduct(state: SyncObject?, productUuid: String): SyncArray {
        val out = syncArray()
        list(state ?: emptyState(), "stock").forEach { item ->
            val row = item as? SyncObject ?: return@forEach
            if (row["productUuid"].syncStr() == productUuid) out.add(row)
        }
        out.sortWith { a, b -> rowOrder(a as SyncObject, b as SyncObject) }
        return out
    }

    fun stockTotal(state: SyncObject?, productUuid: String): Long =
        stockByProduct(state, productUuid).sumOf { (it as SyncObject)["quantity"].syncNum() }

    // ---------------------------------------------------------------- building a rev

    data class Me(val deviceId: String, val locationId: String, val role: String)

    private val BOOKKEEPING = setOf("uuid", "at", "dirty", "seq", "syncSeq")

    /** The payload of a row: everything that is not this device's bookkeeping. */
    private fun opFields(row: SyncObject): SyncObject {
        val out = syncObject()
        row.forEach { (key, value) -> if (key !in BOOKKEEPING) out[key] = value }
        return out
    }

    /** A payload row without local bookkeeping; `uuid` and `at` stay. */
    private fun cleanRow(row: SyncObject): SyncObject {
        val out = syncClone(row) as SyncObject
        out.remove("dirty")
        out.remove("seq")
        out.remove("syncSeq")
        return out
    }

    /**
     * Turns this device's dirty rows into exactly one rev of **operations**, or null when there is
     * nothing to send (docs/SYNC.md §4.3).
     *
     * A v2 rev is not a list of records. A main diffs each dirty catalogue row against what the hub
     * already has and emits a `set` op naming only the fields that changed — so two devices editing
     * different fields of one record both survive. Stock is one absolute `stock` op for this
     * location. Sales, requests and images are insert/upsert ops. Tombstones become `del`, `rem`
     * or, for a sub's catalogue delete, a `request`.
     *
     * `hubState` is the hub's state without this device's unpushed work (the merge of the pulled
     * revs with `local = null`). Without it every field of a dirty row is sent, which is the
     * correct (if wider) statement for a device that has never pulled.
     */
    fun collectRev(
        state: SyncObject,
        me: Me,
        hubSeq: Long,
        now: Long,
        full: Boolean,
        appVersion: String,
        hubState: SyncObject? = null,
        baseState: SyncObject? = null,
    ): SyncObject? {
        val isMain = me.role == "main"
        val seq = hubSeq + 1
        val rev = syncObjectOf(
            "format" to FMT_REV,
            "version" to VERSION.toLong(),
            "revId" to revName(seq, me.deviceId),
            "seq" to seq,
            "prevSeq" to hubSeq,
            "at" to now,
            "deviceId" to me.deviceId,
            "locationId" to me.locationId,
            "kind" to if (isMain) "main" else "sub",
            "appVersion" to appVersion,
            "full" to if (full) 1L else 0L,
        )
        val counts = LinkedHashMap<String, Long>()
        val ops = syncArray()
        fun push(op: SyncObject, bucket: String) {
            ops.add(op)
            counts[bucket] = (counts[bucket] ?: 0L) + 1
        }

        fun priorRow(key: String, row: SyncObject): SyncObject? {
            /* The base is what this device last saw on the hub. Diffing against it — not against
               the hub's current state — keeps a stale unpushed field out of the rev. A device with
               no stored base falls back to the hub state, which is v1's wider behaviour. */
            val prior = baseState ?: hubState ?: return null
            return find(list(prior, key), key, rowKey(key, row))
        }

        /* Catalogue: a sub never publishes one — its edits leave as requests (§6.7). */
        if (isMain) {
            CATALOG_KEYS.forEach { key ->
                if (key == "eventCosts") return@forEach
                list(state, key).forEach { item ->
                    val row = item as? SyncObject ?: return@forEach
                    if (!full && !row["dirty"].syncTruthy()) return@forEach
                    if (key == "productTags") {
                        push(
                            syncObjectOf(
                                "op" to "add",
                                "kind" to "productTag",
                                "uuid" to row["uuid"].syncStr(),
                                "at" to row["at"].syncNum(),
                                "fields" to syncObjectOf(
                                    "productUuid" to row["productUuid"].syncStr(),
                                    "tagUuid" to row["tagUuid"].syncStr(),
                                ),
                            ),
                            "catalog",
                        )
                        return@forEach
                    }
                    val prior = priorRow(key, row)
                    val fields = syncObject()
                    row.forEach { (field, value) ->
                        if (field in BOOKKEEPING) return@forEach
                        if (full || prior == null || syncStableStringify(prior[field]) != syncStableStringify(value)) {
                            fields[field] = value
                        }
                    }
                    /* An empty `fields` is deliberate: a tag or recipe change marks the product
                       dirty without changing a catalogue field, and the reader must still
                       acknowledge the row so the local flag can be cleared. An empty set is a
                       no-op on the reader. */
                    push(
                        syncObjectOf(
                            "op" to "set",
                            "kind" to listKind(key),
                            "uuid" to row["uuid"].syncStr(),
                            "at" to row["at"].syncNum(),
                            "fields" to fields,
                        ),
                        "catalog",
                    )
                }
            }
        }

        /* Shared-stock ledger: every dirty event is one insert-if-absent op. The uuid makes a
           retried push safe; the delta is never re-applied by a replay. */
        list(state, "stockEvents").forEach { item ->
            val row = item as? SyncObject ?: return@forEach
            if (!full && !row["dirty"].syncTruthy()) return@forEach
            if (row["uuid"].syncStr().isEmpty()) return@forEach
            push(
                syncObjectOf(
                    "op" to "add",
                    "kind" to "stockEvent",
                    "uuid" to row["uuid"].syncStr(),
                    "at" to row["at"].syncNum(),
                    "fields" to syncObjectOf(
                        "productUuid" to row["productUuid"].syncStr(),
                        "poolId" to row["poolId"].syncStr(),
                        "delta" to row["delta"].syncNum(),
                        "reason" to row["reason"].syncStr(),
                        "kind" to row["kind"].syncStr().ifEmpty { StockEventKind.DELTA },
                        "baseSeq" to row["baseSeq"].syncNum(),
                        "baseAt" to row["baseAt"].syncNum(),
                        "deviceId" to row["deviceId"].syncStr(),
                        "sourceUuid" to row["sourceUuid"].syncStr(),
                        "at" to row["at"].syncNum(),
                        "conflicted" to if (row["conflicted"].syncTruthy()) 1L else 0L,
                    ),
                ),
                "stock",
            )
        }

        /* Stock: an absolute count, and only ever this location's own (§6.11). */
        list(state, "stock").forEach { item ->
            val row = item as? SyncObject ?: return@forEach
            if (row["locationId"].syncStr() != me.locationId) return@forEach
            if (!full && !row["dirty"].syncTruthy()) return@forEach
            push(
                syncObjectOf(
                    "op" to "stock",
                    "uuid" to row["productUuid"].syncStr(),
                    "locationId" to me.locationId,
                    "value" to row["quantity"].syncNum(),
                    "at" to row["at"].syncNum(),
                    "reason" to row["reason"].syncStr(),
                ),
                "stock",
            )
        }

        /* Sales are events: `add` is insert-if-absent, so a replay cannot double the takings. */
        listOf("orders" to "order", "lines" to "line").forEach { (key, kind) ->
            list(state, key).forEach { item ->
                val row = item as? SyncObject ?: return@forEach
                if (!full && !row["dirty"].syncTruthy()) return@forEach
                push(
                    syncObjectOf(
                        "op" to "add",
                        "kind" to kind,
                        "uuid" to row["uuid"].syncStr(),
                        "at" to row["at"].syncNum(),
                        "fields" to opFields(row),
                    ),
                    "sales",
                )
            }
        }

        /* Event costs are append-only and every role can add one; the uuid is the idempotence key. */
        list(state, "eventCosts").forEach { item ->
            val row = item as? SyncObject ?: return@forEach
            if (!full && !row["dirty"].syncTruthy()) return@forEach
            if (row["uuid"].syncStr().isEmpty()) return@forEach
            push(
                syncObjectOf(
                    "op" to "add",
                    "kind" to "eventCost",
                    "uuid" to row["uuid"].syncStr(),
                    "at" to row["at"].syncNum(),
                    "fields" to opFields(row),
                ),
                "catalog",
            )
        }

        list(state, "requests").forEach { item ->
            val row = item as? SyncObject ?: return@forEach
            if (!full && !row["dirty"].syncTruthy()) return@forEach
            push(syncObjectOf("op" to "request", "row" to cleanRow(row)), "requests")
        }

        list(state, "tombstones").forEach { item ->
            val tomb = item as? SyncObject ?: return@forEach
            if (!full && !tomb["dirty"].syncTruthy()) return@forEach
            val kind = tomb["kind"].syncStr()
            when {
                kind == "productTag" && isMain -> push(
                    syncObjectOf(
                        "op" to "rem",
                        "kind" to "productTag",
                        "uuid" to tomb["uuid"].syncStr(),
                        "at" to tomb["at"].syncNum(),
                    ),
                    "deletes",
                )
                isMain || kind == "order" || kind == "saleLine" || kind == "eventCost" -> push(
                    syncObjectOf(
                        "op" to "del",
                        "kind" to kind,
                        "uuid" to tomb["uuid"].syncStr(),
                        "reason" to tomb["reason"].syncStr(),
                        "at" to tomb["at"].syncNum(),
                    ),
                    "deletes",
                )
                /* A sub's catalogue delete is a proposal, not a delete (§6.14). */
                else -> push(
                    syncObjectOf(
                        "op" to "request",
                        "row" to syncObjectOf(
                            "uuid" to tomb["uuid"].syncStr() + ":del",
                            "kind" to kind,
                            "targetUuid" to tomb["uuid"].syncStr(),
                            "fields" to syncObjectOf("deleted" to true),
                            "note" to tomb["reason"].syncStr(),
                            "at" to tomb["at"].syncNum(),
                            "resolved" to 0L,
                            "deviceId" to me.deviceId,
                            "locationId" to me.locationId,
                        ),
                    ),
                    "requests",
                )
            }
        }

        list(state, "images").forEach { item ->
            val row = item as? SyncObject ?: return@forEach
            if (!full && !row["dirty"].syncTruthy()) return@forEach
            push(syncObjectOf("op" to "image", "row" to cleanRow(row)), "images")
        }

        if (ops.isNotEmpty()) rev["ops"] = ops
        rev["changes"] = syncObjectOf(
            "catalog" to (counts["catalog"] ?: 0L),
            "stock" to (counts["stock"] ?: 0L),
            "sales" to (counts["sales"] ?: 0L),
            "requests" to (counts["requests"] ?: 0L),
            "deletes" to (counts["deletes"] ?: 0L),
            "images" to (counts["images"] ?: 0L),
        )
        val any = counts.values.sum()
        return if (any > 0) rev else null
    }

    /** Blobs this device needs in order to show a photo it does not have. */
    fun missingBlobs(state: SyncObject?, haveHashes: Set<String>): SyncArray {
        val want = syncArray()
        val seen = HashSet<String>()
        fun push(hash: Any?, ext: Any?, bytes: Any?) {
            val clean = hash.syncStr().lowercase()
            if (clean.isEmpty() || !seen.add(clean) || haveHashes.contains(clean)) return
            want.add(
                syncObjectOf(
                    "hash" to clean,
                    "ext" to ext.syncStr().ifEmpty { "jpg" },
                    "bytes" to bytes.syncNum(),
                )
            )
        }
        state ?: return want
        list(state, "images").forEach { item ->
            val row = item as? SyncObject ?: return@forEach
            push(row["hash"], row["ext"], row["bytes"])
        }
        (state["catalog"] as? SyncObject)?.let { catalog ->
            (catalog["products"] as? SyncArray)?.forEach { item ->
                val row = item as? SyncObject ?: return@forEach
                push(row["imageHash"], "jpg", 0L)
            }
        }
        return want
    }

    // ---------------------------------------------------------------- identity

    private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")

    fun isUuid(value: String?): Boolean = UUID_RE.matches(value ?: "")

    fun randomUuid(): String = UUID.randomUUID().toString()

    /**
     * Gives every legacy row an identity once. Idempotent: the shop is never renumbered, and a
     * record that already has a uuid keeps it until the day it is deleted.
     */
    fun assignIds(db: SyncObject, now: Long, generator: () -> String = ::randomUuid): Int {
        var added = 0
        fun rowsOf(key: String): SyncArray = (db[key] as? SyncArray) ?: syncArray().also { db[key] = it }

        fun stamp(row: SyncObject) {
            if (!isUuid(row["uuid"] as? String)) {
                row["uuid"] = generator()
                added++
            }
            if (row["at"].syncNum() <= 0) row["at"] = now
            if (row["dirty"] == null) row["dirty"] = 1L
            if (row["syncSeq"] == null) row["syncSeq"] = row["seq"].syncNum()
            row["seq"] = if (row["seq"] == null) row["syncSeq"].syncNum() else row["seq"].syncNum()
            row["dirty"] = if (row["dirty"].syncTruthy()) 1L else 0L
        }

        val arrays = listOf(
            "categories", "tags", "products", "promos", "providers", "materials",
            "materialEntries", "materialEntryLines", "productMaterials",
        )
        arrays.forEach { key -> rowsOf(key).forEach { (it as? SyncObject)?.let(::stamp) } }
        listOf("syncTombstones", "locationStock", "syncRequests", "syncLocations").forEach { key ->
            if (db[key] !is List<*>) db[key] = syncArray()
        }
        fun byId(key: String, primary: String): Map<String, SyncObject> {
            val map = HashMap<String, SyncObject>()
            rowsOf(key).forEach { item ->
                val row = item as? SyncObject ?: return@forEach
                map[row[primary].syncStr()] = row
            }
            return map
        }

        val products = byId("products", "id")
        val categories = byId("categories", "id")
        val tags = byId("tags", "id")
        val materials = byId("materials", "id")
        val entries = byId("materialEntries", "entryId")
        val orders = rowsOf("orders")
        val legacy = rowsOf("legacySales")
        val sales = rowsOf("sales")
        val saleLines = rowsOf("saleLines")
        orders.forEach { (it as? SyncObject)?.let(::stamp) }
        val byOrderId = HashMap<String, SyncObject>()
        orders.forEach { item -> (item as? SyncObject)?.let { byOrderId[it["orderId"].syncStr()] = it } }

        fun stampLine(line: SyncObject) {
            stamp(line)
            line["productUuid"] = products[line["productId"].syncStr()]?.get("uuid") ?: ""
            byOrderId[line["orderId"].syncStr()]?.let { line["orderUuid"] = it["uuid"] }
        }
        listOf(sales, saleLines, legacy).forEach { list ->
            list.forEach { (it as? SyncObject)?.let(::stampLine) }
        }
        rowsOf("productTags").forEach { item ->
            val link = item as? SyncObject ?: return@forEach
            val product = products[link["productId"].syncStr()]
            val tag = tags[link["tagId"].syncStr()]
            /* The link's identity is the pair it joins, so it needs no uuid of its own and survives
               a restore onto different integer ids. */
            link["uuid"] = (product?.get("uuid") ?: "").syncStr() + "|" + (tag?.get("uuid") ?: "").syncStr()
            if (link["at"].syncNum() <= 0) link["at"] = now
            if (link["dirty"] == null) link["dirty"] = 1L
            if (link["seq"] == null) link["seq"] = 0L
            if (link["syncSeq"] == null) link["syncSeq"] = link["seq"].syncNum()
            link["dirty"] = if (link["dirty"].syncTruthy()) 1L else 0L
        }
        rowsOf("promos").forEach { item ->
            val promo = item as? SyncObject ?: return@forEach
            promo["categoryUuid"] = categories[promo["categoryId"].syncStr()]?.get("uuid") ?: ""
            val ids = (promo["productIds"] as? SyncArray) ?: syncArray()
            promo["productUuids"] = syncArray().apply {
                ids.forEach { productId ->
                    val uuid = products[productId.syncStr()]?.get("uuid")
                    if (uuid != null && uuid.syncStr().isNotEmpty()) add(uuid)
                }
            }
        }
        rowsOf("products").forEach { item ->
            val product = item as? SyncObject ?: return@forEach
            product["categoryUuid"] = categories[product["categoryId"].syncStr()]?.get("uuid") ?: ""
        }
        rowsOf("materialEntryLines").forEach { item ->
            val line = item as? SyncObject ?: return@forEach
            line["entryUuid"] = entries[line["entryId"].syncStr()]?.get("uuid") ?: ""
            line["materialUuid"] = materials[line["materialId"].syncStr()]?.get("uuid") ?: ""
        }
        val providers = byId("providers", "id")
        rowsOf("materialEntries").forEach { item ->
            val entry = item as? SyncObject ?: return@forEach
            entry["providerUuid"] = providers[entry["providerId"].syncStr()]?.get("uuid") ?: ""
        }
        rowsOf("productMaterials").forEach { item ->
            val line = item as? SyncObject ?: return@forEach
            line["productUuid"] = products[line["productId"].syncStr()]?.get("uuid") ?: ""
            line["materialUuid"] = materials[line["materialId"].syncStr()]?.get("uuid") ?: ""
        }
        return added
    }
}

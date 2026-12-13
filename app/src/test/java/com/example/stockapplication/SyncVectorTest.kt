package com.example.stockapplication

import com.example.stockapplication.data.sync.SyncEngine
import com.example.stockapplication.data.sync.SyncObject
import com.example.stockapplication.data.sync.syncArray
import com.example.stockapplication.data.sync.syncClone
import com.example.stockapplication.data.sync.syncNum
import com.example.stockapplication.data.sync.syncObjectOrNull
import com.example.stockapplication.data.sync.syncParseJson
import com.example.stockapplication.data.sync.syncStableStringify
import com.example.stockapplication.data.sync.syncStr
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The Android engine graded against the same fixtures as the desktop engine
 * (`sync-vectors JSON files`, copied verbatim into `test/resources/sync`).
 *
 * If this test fails, the two apps would disagree about the shop's data; the fixture is the
 * tie-breaker (docs/SYNC.md). The assertions mirror `sync-vectors/harness.mjs` exactly, including
 * the deterministic uuid generator and the "replay changes nothing" check, so a passing web
 * harness and a passing run here mean the engines agree.
 */
class SyncVectorTest {

    @Test
    fun `all sync vectors pass`() {
        val dir = File("src/test/resources/sync")
        check(dir.isDirectory) { "sync fixtures not found at ${dir.absolutePath}" }
        val files = dir.listFiles { file -> file.extension == "json" }?.sortedBy { it.name }.orEmpty()
        check(files.isNotEmpty()) { "no sync fixtures in ${dir.absolutePath}" }

        val failures = ArrayList<String>()
        fun ok(vector: String, label: String, condition: Boolean, got: Any?, want: Any?) {
            if (condition) return
            failures.add("$vector :: $label\n  expected ${brief(want)}\n  got      ${brief(got)}")
        }
        fun same(vector: String, label: String, got: Any?, want: Any?) =
            ok(vector, label, syncStableStringify(got) == syncStableStringify(want), got, want)

        var ran = 0
        files.forEach { file ->
            val vector = syncParseJson(file.readText()) as SyncObject
            val name = vector["name"].syncStr()
            ran++
            when (vector["check"].syncStr()) {
                "ids" -> runIds(vector, name, ::ok, ::same)
                "collect" -> runCollect(vector, name, ::same)
                else -> runMerge(vector, name, ::same)
            }
        }
        if (failures.isNotEmpty()) {
            fail(failures.size.toString() + " assertion(s) failed over " + ran + " vector(s):\n\n" +
                failures.joinToString("\n"))
        }
    }

    private fun runIds(
        vector: SyncObject,
        name: String,
        ok: (String, String, Boolean, Any?, Any?) -> Unit,
        same: (String, String, Any?, Any?) -> Unit,
    ) {
        val db = syncClone(vector["dbIn"]) as SyncObject
        val generator = uuidGenerator()
        val result = SyncEngine.assignIds(db, vector["nowMs"].syncNum(), generator)
        ok(name, "assignIds returns an added count", result >= 0, result, "{added:n}")
        val pattern = Regex(vector["uuidPattern"].syncStr())
        val expect = vector["expect"] as SyncObject
        val counts = expect["counts"] as SyncObject
        counts.forEach { (key, count) ->
            val rows = db[key] as? List<*> ?: emptyList<Any?>()
            ok(name, "ids $key count", rows.size.toLong() == count.syncNum(), rows.size, count)
            rows.forEachIndexed { index, item ->
                val row = item as? SyncObject ?: return@forEachIndexed
                val label = "ids $key[$index]"
                ok(name, "$label uuid present", row["uuid"].syncStr().isNotEmpty(), row["uuid"], "a uuid")
                if (key != "productTags") {
                    ok(name, "$label uuid shape", pattern.matches(row["uuid"].syncStr()), row["uuid"], "lowercase v4")
                }
                ok(name, "$label at stamped", row["at"].syncNum() > 0, row["at"], "> 0")
                ok(name, "$label dirty stamped", isNumeric(row["dirty"]), row["dirty"], "0 or 1")
                ok(name, "$label syncSeq stamped", isNumeric(row["syncSeq"]), row["syncSeq"], "a number")
            }
        }
        (expect["preservedUuids"] as? List<*>)?.forEach { item ->
            val preserved = item as SyncObject
            val where = preserved["where"].syncStr()
            val index = preserved["index"].syncNum().toInt()
            val rows = db[where] as? List<*> ?: emptyList<Any?>()
            same(name, "ids keeps the uuid of $where[$index]", (rows[index] as SyncObject)["uuid"], preserved["uuid"])
        }
        (expect["preservedAt"] as? List<*>)?.forEach { item ->
            val preserved = item as SyncObject
            val where = preserved["where"].syncStr()
            val index = preserved["index"].syncNum().toInt()
            val rows = db[where] as? List<*> ?: emptyList<Any?>()
            same(name, "ids keeps at on $where[$index]", (rows[index] as SyncObject)["at"], preserved["at"])
        }
        (expect["newlyStamped"] as? SyncObject)?.let { stamped ->
            val where = stamped["where"].syncStr()
            val index = stamped["index"].syncNum().toInt()
            val rows = db[where] as? List<*> ?: emptyList<Any?>()
            val row = rows[index] as SyncObject
            listOf("at", "dirty", "syncSeq").forEach { key ->
                same(name, "ids stamps $where[$index].$key", row[key], stamped[key])
            }
        }
        (expect["preservedFields"] as? List<*>)?.forEach { item ->
            val preserved = item as SyncObject
            val where = preserved["where"].syncStr()
            val index = preserved["index"].syncNum().toInt()
            val rows = db[where] as? List<*> ?: emptyList<Any?>()
            val row = rows[index] as SyncObject
            preserved.forEach { (key, want) ->
                if (key == "where" || key == "index") return@forEach
                same(name, "ids leaves $where[$index].$key alone", row[key], want)
            }
        }
        if (expect["linesLinkToOrders"] == true) {
            val byOrderId = HashMap<String, Any?>()
            (db["orders"] as? List<*>)?.forEach { order ->
                order as SyncObject
                byOrderId[order["orderId"].syncStr()] = order["uuid"]
            }
            val byProductId = HashMap<String, Any?>()
            (db["products"] as? List<*>)?.forEach { product ->
                product as SyncObject
                byProductId[product["id"].syncStr()] = product["uuid"]
            }
            (db["sales"] as? List<*>)?.forEachIndexed { index, item ->
                val line = item as SyncObject
                same(name, "ids sales[$index] productUuid follows productId", line["productUuid"], byProductId[line["productId"].syncStr()])
                same(name, "ids sales[$index] orderUuid follows orderId", line["orderUuid"], byOrderId[line["orderId"].syncStr()])
            }
            (db["legacySales"] as? List<*>)?.forEachIndexed { index, item ->
                val line = item as SyncObject
                same(name, "ids legacySales[$index] productUuid follows productId", line["productUuid"], byProductId[line["productId"].syncStr()])
            }
            (db["promos"] as? List<*>)?.forEachIndexed { index, item ->
                val promo = item as SyncObject
                val category = (db["categories"] as? List<*>)?.firstOrNull {
                    (it as SyncObject)["id"].syncStr() == promo["categoryId"].syncStr()
                } as SyncObject?
                same(name, "ids promos[$index] categoryUuid follows categoryId", promo["categoryUuid"], category?.get("uuid") ?: "")
            }
        }
        if (expect["productTagsGetCompositeUuid"] == true) {
            val product = (db["products"] as List<*>)[0] as SyncObject
            val tag = (db["tags"] as List<*>)[0] as SyncObject
            val link = (db["productTags"] as List<*>).firstOrNull {
                (it as SyncObject)["productId"].syncStr() == product["id"].syncStr() &&
                    it["tagId"].syncStr() == tag["id"].syncStr()
            } as SyncObject?
            ok(name, "ids productTags link exists", link != null, link, "the link row")
            if (link != null) {
                same(name, "ids productTags uuid is product|tag", link["uuid"], product["uuid"].syncStr() + "|" + tag["uuid"].syncStr())
            }
        }
        if (expect["stableOnSecondRun"] == true) {
            val before = syncStableStringify(db)
            val again = SyncEngine.assignIds(db, vector["nowMs"].syncNum() + 999999L, uuidGenerator())
            ok(name, "ids second run adds nothing", again == 0, again, "{added:0}")
            same(name, "ids is idempotent — a second run must not renumber the shop", db, syncParseJson(before))
        }
    }

    private fun runCollect(
        vector: SyncObject,
        name: String,
        same: (String, String, Any?, Any?) -> Unit,
    ) {
        val state = syncClone(vector["state"]) as SyncObject
        val ctx = syncClone(vector["ctx"]) as SyncObject
        val hub = syncClone(vector["hub"]) as SyncObject
        val me = ctx["me"] as SyncObject
        val made = SyncEngine.collectRev(
            state = state,
            me = SyncEngine.Me(
                deviceId = me["deviceId"].syncStr(),
                locationId = me["locationId"].syncStr(),
                role = me["role"].syncStr(),
            ),
            hubSeq = hub["seq"].syncNum(),
            now = vector["nowMs"].syncNum(),
            full = vector["full"] == true,
            appVersion = ctx["appVersion"].syncStr(),
            hubState = syncObjectOrNull(syncClone(vector["hubState"])),
            baseState = syncObjectOrNull(syncClone(vector["baseState"])),
        )
        val expect = vector["expect"] as SyncObject
        if (expect["rev"] == null) {
            same(name, "collect returns null when nothing is dirty", made, null)
            return
        }
        same(name, "collect rev", made, expect["rev"])
    }

    private fun runMerge(
        vector: SyncObject,
        name: String,
        same: (String, String, Any?, Any?) -> Unit,
    ) {
        val local = syncObjectOrNull(syncClone(vector["local"]))
        val base = syncObjectOrNull(syncClone(vector["base"]))
        val hub = syncClone(vector["hub"]) as SyncObject
        val snapshot = syncObjectOrNull(syncClone(vector["snapshot"]))
        val revs = syncClone(vector["revs"]) as List<Any?>
        val ctx = syncClone(vector["ctx"]) as SyncObject
        val out = SyncEngine.merge(
            SyncEngine.MergeInput(
                local = local,
                hub = hub,
                snapshot = snapshot,
                revs = revs,
                ctx = ctx,
                base = base,
            )
        )
        val expect = vector["expect"] as SyncObject
        same(name, "lastAppliedSeq", out.lastAppliedSeq, expect["lastAppliedSeq"])
        same(name, "state", out.state, expect["state"])
        same(name, "conflicts", out.conflicts, expect["conflicts"] ?: syncArray())
        val me = (ctx["me"] as SyncObject)["locationId"].syncStr()
        same(name, "myStock", SyncEngine.stockFor(out.state, me), expect["myStock"])

        /* Idempotence is the property that makes a retried sync safe: replaying the same revs the
           second time must be a no-op, because lastAppliedSeq has moved past them. The seq lives
           on the snapshot file, not inside the state, so the replay reads it from the envelope. */
        val replaySnapshot = syncClone(out.state) as SyncObject
        replaySnapshot["seq"] = out.lastAppliedSeq
        val replayCtx = syncClone(ctx) as SyncObject
        replayCtx["lastAppliedSeq"] = out.lastAppliedSeq
        val twice = SyncEngine.merge(
            SyncEngine.MergeInput(
                local = null,
                hub = hub,
                snapshot = replaySnapshot,
                revs = revs,
                ctx = replayCtx,
            )
        )
        same(name, "replaying from the merged state changes nothing", twice.state, expect["state"])
    }

    /** The harness's deterministic v4 source, so the ids vector is reproducible. */
    private fun uuidGenerator(): () -> String {
        var n = 0
        fun hex(text: String, length: Int): String = text.padStart(length, '0').take(length)
        return {
            n++
            val b = hex(n.toString(16), 12)
            hex("a" + b, 8) + "-" + hex(b.take(4), 4) + "-4" + b.substring(4, 7) +
                "-8" + b.substring(7, 10) + "-" + hex(b + b + b, 12)
        }
    }

    /** JavaScript's `typeof v === 'number'`: the parser keeps numbers as [JsonParser.JsonNumber]. */
    private fun isNumeric(value: Any?): Boolean =
        value is Number || value is com.example.stockapplication.data.JsonParser.JsonNumber

    private fun brief(value: Any?): String {
        val text = if (value is String) value else syncStableStringify(value)
        return if (text.length > 1200) text.take(1200) + "…" else text
    }
}

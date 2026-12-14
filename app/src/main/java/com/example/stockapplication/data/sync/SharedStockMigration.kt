package com.example.stockapplication.data.sync

/**
 * Pure calculations for the one-time v2 -> shared-pool migration.
 *
 * Kept out of [SyncRunner] so the awkward case — Main has a local sale that is not on the hub yet —
 * can be tested without a transport, a database or a clock.
 */
internal object SharedStockMigration {

    fun poolIdFor(hubId: String): String =
        "pool-" + hubId.take(8).ifBlank { "shared" }

    /**
     * Sums the hub's per-location rows into one opening balance.
     *
     * Main's own hub row is ignored when the live local row exists: its unsynced sales are already
     * reflected in [local], and using the stale hub row would lose them. Other locations keep the
     * hub's last known count.
     */
    fun openingBalances(
        hubOnly: SyncObject,
        local: SyncObject,
        ownLocationId: String,
    ): Map<String, Int> {
        val sums = LinkedHashMap<String, Int>()
        val localOwn = HashMap<String, Int>()
        SyncEngine.list(local, "stock").mapNotNull { it as? SyncObject }.forEach { row ->
            if (row["locationId"].syncStr() != ownLocationId) return@forEach
            val product = row["productUuid"].syncStr()
            if (product.isEmpty()) return@forEach
            localOwn[product] = row["quantity"].syncNum().toInt()
        }
        fun add(product: String, quantity: Int) {
            if (product.isEmpty()) return
            sums[product] = (sums[product] ?: 0) + quantity
        }
        SyncEngine.list(hubOnly, "stock").mapNotNull { it as? SyncObject }.forEach { row ->
            val product = row["productUuid"].syncStr()
            val location = row["locationId"].syncStr()
            if (location == ownLocationId && localOwn.containsKey(product)) return@forEach
            add(product, row["quantity"].syncNum().toInt())
        }
        localOwn.forEach { (product, quantity) -> add(product, quantity) }
        return sums
    }

    /**
     * How far a branch's live count has drifted from the row the hub last published for it.
     *
     * Main's opening sum already includes that published row, so these are the only quantities a
     * branch must add to the pool when it first joins an already-migrated hub.
     */
    fun branchAdjustments(
        hubOnly: SyncObject,
        local: SyncObject,
        ownLocationId: String,
    ): Map<String, Int> {
        val published = HashMap<String, Int>()
        SyncEngine.list(hubOnly, "stock").mapNotNull { it as? SyncObject }.forEach { row ->
            if (row["locationId"].syncStr() != ownLocationId) return@forEach
            val product = row["productUuid"].syncStr()
            if (product.isEmpty()) return@forEach
            published[product] = row["quantity"].syncNum().toInt()
        }
        val out = LinkedHashMap<String, Int>()
        SyncEngine.list(local, "stock").mapNotNull { it as? SyncObject }.forEach { row ->
            if (row["locationId"].syncStr() != ownLocationId) return@forEach
            val product = row["productUuid"].syncStr()
            if (product.isEmpty()) return@forEach
            val delta = row["quantity"].syncNum().toInt() - (published[product] ?: 0)
            if (delta != 0) out[product] = delta
        }
        return out
    }
}

package com.example.stockapplication.data

import android.content.Context
import java.util.UUID

/**
 * Identity of the stock pool this device writes to.
 *
 * A standalone install gets one stable local pool. When the shop joins a hub, the device adopts the
 * hub's pool id so every device writes to the same ledger. Events keep the pool id they were
 * authored under; the join flow decides whether those events are added to the hub pool, replaced
 * by it, or discarded.
 */
object StockPool {
    @Volatile
    var id: String = "local"
        private set

    private const val PREFS = "stock_pool"
    private const val KEY_POOL = "pool_id"
    private const val KEY_SEED_DISABLED = "seed_disabled"

    /** Loads the install's pool id once. Safe to call more than once. */
    fun initialize(context: Context) {
        if (id != "local") return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_POOL, null)
        val pool = stored?.takeIf { it.isNotBlank() }
            ?: ("pool-" + UUID.randomUUID().toString().take(8)).also {
                prefs.edit().putString(KEY_POOL, it).apply()
            }
        id = pool
    }

    /** Adopts a hub's pool after the join prompt has decided what happens to local events. */
    fun adopt(context: Context, poolId: String) {
        val clean = poolId.trim()
        if (clean.isEmpty()) return
        id = clean
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_POOL, clean)
            .apply()
    }

    /**
     * A device that has explicitly joined a pool (Add or Replace) must never seed its old local
     * counts as a fresh baseline on a later pull: the join choice already settled that stock.
     * The same applies after a legacy branch seeds its one-time drift.
     */
    fun markSeedDisabled(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SEED_DISABLED, true)
            .apply()
    }

    fun isSeedDisabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SEED_DISABLED, false)
}

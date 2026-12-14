package com.example.stockapplication

import android.app.Application
import com.example.stockapplication.data.SettingsRepository
import com.example.stockapplication.data.StockDatabase
import com.example.stockapplication.data.StockPool
import com.example.stockapplication.data.StockRepository
import com.example.stockapplication.data.SuppliesRepository
import com.example.stockapplication.data.update.ChangelogManager
import com.example.stockapplication.data.update.UpdateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Holds the singletons for the app. A hand-rolled container is enough here; swap it for Hilt
 * once the graph grows.
 */
class StockApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        /* The pool id has to exist before the first stock event can be written, including events
           created before the sync manager is opened for the first time. */
        StockPool.initialize(this)
    }

    /**
     * Lives as long as the process, so work that must finish even if the first screen is destroyed
     * by a rotation still runs. A [SupervisorJob] means one failed child cannot cancel the others.
     */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * The one place `stock.db` is reached at start-up, and therefore the place the sync backfill
     * hangs off: on the first repository touch of the process, `assignMissingUuids` runs once
     * (idempotent, and cheap once every row has a uuid — docs/SYNC.md §3). Not in `onCreate`
     * because nothing else needs the database that early; opening it lazily keeps start-up exactly
     * as fast as it was.
     */
    val repository: StockRepository by lazy {
        StockRepository(StockDatabase.get(this).stockDao()).also { repository ->
            appScope.launch {
                val now = System.currentTimeMillis()
                repository.assignMissingUuids(now)
                repository.ensureOpeningStockEvents(now)
            }
        }
    }

    /**
     * Supplies share [StockDao] with inventory: an entry and the stock it adds must commit in one
     * Room transaction, and the JSON backup/restore path must see both tables at one instant.
     */
    val suppliesRepository: SuppliesRepository by lazy {
        SuppliesRepository(StockDatabase.get(this).stockDao())
    }

    val settingsRepository: SettingsRepository by lazy { SettingsRepository(this) }

    /**
     * In-app updates from the project's GitHub releases.
     *
     * Process-scoped so a download survives a rotation, and handed the same [appScope] as the
     * repositories so it is not tied to the first activity. It starts nothing on construction:
     * `StockApp` calls `checkIfDue()` when the main screen is actually shown.
     */
    val updateManager: UpdateManager by lazy { UpdateManager(this, appScope) }

    /**
     * Shows the release notes once after the app has moved to a new version. Process-scoped for
     * the same reason as [updateManager]: the state survives a rotation and the dialog is not
     * restarted by an activity recreation.
     */
    val changelogManager: ChangelogManager by lazy {
        ChangelogManager(this, appScope)
    }

    /**
     * Multi-device sync. One instance per process so the panel and the launch-time prompt share a
     * single settings object; it owns no thread and starts nothing by itself.
     */
    val syncManager: com.example.stockapplication.data.sync.SyncManager by lazy {
        val database = StockDatabase.get(this)
        com.example.stockapplication.data.sync.SyncManager(this, database, database.stockDao())
    }
}

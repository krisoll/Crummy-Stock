package com.example.stockapplication.data.sync

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The catalogue as this device last saw it on the hub — the base of the three-way edit diff.
 *
 * Without it, a dirty row can only be compared with the hub's *current* state, so a field main
 * changed while this device was offline looks like a local edit and is sent back, overwriting the
 * newer value (docs/SYNC.md §4.3). With it, `collect` sends only fields that differ from the base,
 * and the merge applies only those fields on top of the hub's row.
 *
 * It is a **disposable cache**, not shop data: losing it (a cleared app, a restored backup) only
 * makes the next diff wider — "every field that differs" — which is safe, never lossy. It is
 * therefore a plain file, excluded from Android's backup, and rewritten after every successful
 * pull/push rather than migrated with the database.
 */
internal class SyncBaseStore(context: Context) {

    private val file = File(context.filesDir, "sync-base.json")

    /** The full hub state: the replay base for a device that is already up to date. */
    suspend fun load(): SyncObject? = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext null
        runCatching { syncParseJson(file.readText()) as? SyncObject }
            .getOrNull()
            ?.takeIf { it["catalog"] is Map<*, *> }
    }

    suspend fun save(state: SyncObject?) = withContext(Dispatchers.IO) {
        if (state == null) {
            file.delete()
            return@withContext
        }
        val base = syncClone(state) as SyncObject
        val tmp = File(file.parentFile, file.name + ".tmp")
        runCatching {
            tmp.writeText(syncPrettyJson(base))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }.onFailure {
            tmp.delete()
        }
    }
}

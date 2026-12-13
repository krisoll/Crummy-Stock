package com.example.stockapplication.data.sync

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * This installation's sync settings, mirroring the desktop `syncCfg` object (docs/SYNC.md §9).
 *
 * The identity fields are created once on first use and then kept forever: [deviceId] names this
 * installation, [locationId] names the shop it belongs to, and neither is ever backed up or
 * minted again. Everything else is a choice the user can change between syncs.
 */
data class SyncConfig(
    val enabled: Boolean = false,
    /** "github" or "folder" — [SyncTransportKind]. */
    val transport: String = SyncTransportKind.GITHUB,
    val repo: String = "",
    val branch: String = "main",
    val prefix: String = "stock-sync",
    val token: String = "",
    /** The picked SAF tree uri, persisted so a folder hub survives a restart. */
    val folderUri: String = "",
    val deviceId: String = "",
    val locationId: String = "",
    val hubId: String = "",
    /** "main" or "sub" — [com.example.stockapplication.data.SyncRoleMain] / [SyncRoleSub]. */
    val role: String = "main",
    val locationName: String = "",
    val deviceName: String = "",
    val photos: Boolean = true,
    /** Ask before the first sync after launch. The prompt never syncs on its own. */
    val checkOnOpen: Boolean = true,
    val lastSeq: Long = 0L,
    val lastSyncAt: Long = 0L,
) {
    val hasHub: Boolean
        get() = if (transport == SyncTransportKind.FOLDER) folderUri.isNotEmpty() else repo.isNotBlank()
}

object SyncTransportKind {
    const val GITHUB = "github"
    const val FOLDER = "folder"
}

/**
 * Reads and writes [SyncConfig] in two private preference files.
 *
 * The personal access token lives in `sync_secrets`, which is excluded from Android's cloud and
 * device-transfer backup (see `res/xml/backup_rules.xml` and `data_extraction_rules.xml`). It is
 * never part of the app's own JSON backup either — that file contains only database rows — and it
 * is never logged. Keeping it out of the same file as the rest of the config means forgetting the
 * hub or clearing the folder does not also destroy the token.
 */
class SyncConfigStore(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val secrets = context.getSharedPreferences(SECRETS, Context.MODE_PRIVATE)

    suspend fun load(): SyncConfig = withContext(Dispatchers.IO) {
        SyncConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            transport = prefs.getString(KEY_TRANSPORT, SyncTransportKind.GITHUB)!!,
            repo = prefs.getString(KEY_REPO, "")!!,
            branch = prefs.getString(KEY_BRANCH, "main")!!,
            prefix = prefs.getString(KEY_PREFIX, "stock-sync")!!,
            token = secrets.getString(KEY_TOKEN, "")!!,
            folderUri = prefs.getString(KEY_FOLDER, "")!!,
            deviceId = prefs.getString(KEY_DEVICE, "")!!,
            locationId = prefs.getString(KEY_LOCATION, "")!!,
            hubId = prefs.getString(KEY_HUB, "")!!,
            role = prefs.getString(KEY_ROLE, "main")!!,
            locationName = prefs.getString(KEY_LOCATION_NAME, "")!!,
            deviceName = prefs.getString(KEY_DEVICE_NAME, "")!!,
            photos = prefs.getBoolean(KEY_PHOTOS, true),
            checkOnOpen = prefs.getBoolean(KEY_CHECK, true),
            lastSeq = prefs.getLong(KEY_LAST_SEQ, 0L),
            lastSyncAt = prefs.getLong(KEY_LAST_SYNC, 0L),
        )
    }

    suspend fun save(config: SyncConfig) = withContext(Dispatchers.IO) {
        prefs.edit {
            putBoolean(KEY_ENABLED, config.enabled)
            putString(KEY_TRANSPORT, config.transport)
            putString(KEY_REPO, config.repo)
            putString(KEY_BRANCH, config.branch)
            putString(KEY_PREFIX, config.prefix)
            putString(KEY_FOLDER, config.folderUri)
            putString(KEY_DEVICE, config.deviceId)
            putString(KEY_LOCATION, config.locationId)
            putString(KEY_HUB, config.hubId)
            putString(KEY_ROLE, config.role)
            putString(KEY_LOCATION_NAME, config.locationName)
            putString(KEY_DEVICE_NAME, config.deviceName)
            putBoolean(KEY_PHOTOS, config.photos)
            putBoolean(KEY_CHECK, config.checkOnOpen)
            putLong(KEY_LAST_SEQ, config.lastSeq)
            putLong(KEY_LAST_SYNC, config.lastSyncAt)
        }
        secrets.edit { putString(KEY_TOKEN, config.token) }
    }

    /**
     * Returns [config] with an identity, minting only what is missing. Idempotent, so calling it
     * on every sync never renumbers the shop (§2, §10).
     */
    fun ensureIdentity(config: SyncConfig, defaultLocation: String, defaultDevice: String): SyncConfig {
        var out = config
        if (!isIdentityId(out.deviceId, "dev")) out = out.copy(deviceId = "dev-" + randomHex(12))
        if (!isIdentityId(out.locationId, "loc")) out = out.copy(locationId = "loc-" + randomHex(8))
        if (out.locationName.isBlank()) out = out.copy(locationName = defaultLocation)
        if (out.deviceName.isBlank()) out = out.copy(deviceName = defaultDevice)
        return out
    }

    private fun isIdentityId(value: String, prefix: String): Boolean =
        Regex("^" + prefix + "-[0-9a-f]{8,12}$").matches(value)

    private fun randomHex(chars: Int): String {
        val uuid = UUID.randomUUID().toString().replace("-", "")
        return (uuid + uuid).take(chars)
    }

    companion object {
        private const val PREFS = "sync_cfg"
        private const val SECRETS = "sync_secrets"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_TRANSPORT = "transport"
        private const val KEY_REPO = "repo"
        private const val KEY_BRANCH = "branch"
        private const val KEY_PREFIX = "prefix"
        private const val KEY_TOKEN = "token"
        private const val KEY_FOLDER = "folderUri"
        private const val KEY_DEVICE = "deviceId"
        private const val KEY_LOCATION = "locationId"
        private const val KEY_HUB = "hubId"
        private const val KEY_ROLE = "role"
        private const val KEY_LOCATION_NAME = "locationName"
        private const val KEY_DEVICE_NAME = "deviceName"
        private const val KEY_PHOTOS = "photos"
        private const val KEY_CHECK = "checkOnOpen"
        private const val KEY_LAST_SEQ = "lastSeq"
        private const val KEY_LAST_SYNC = "lastSyncAt"
    }
}

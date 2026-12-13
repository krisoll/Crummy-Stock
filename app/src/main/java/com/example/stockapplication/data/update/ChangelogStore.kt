package com.example.stockapplication.data.update

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/** A release note set saved by the updater, waiting for the new build to start. */
internal data class PendingChangelog(
    val versionName: String,
    val notes: String,
    val releaseUrl: String?,
)

private val Context.changelogDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "changelog"
)

/**
 * Remembers which version the user has already seen the notes for, and carries the notes for an
 * in-app update across the process restart that installing an APK causes.
 *
 * The store is separate from `UpdatePreferences`: one is updater bookkeeping, the other is the
 * "what's new" history, and mixing them would make clearing one accidentally clear the other.
 */
internal class ChangelogStore(context: Context) {

    private val dataStore = context.applicationContext.changelogDataStore

    private object Keys {
        val lastSeen = stringPreferencesKey("last_seen_version")
        val pendingVersion = stringPreferencesKey("pending_version")
        val pendingNotes = stringPreferencesKey("pending_notes")
        val pendingUrl = stringPreferencesKey("pending_release_url")
    }

    suspend fun lastSeenVersion(): String? =
        dataStore.data.map { prefs -> prefs[Keys.lastSeen] }.first()

    suspend fun setLastSeenVersion(value: String) {
        dataStore.edit { prefs -> prefs[Keys.lastSeen] = value }
    }

    /**
     * Saves the release notes just before the installer opens.
     *
     * [previousVersionKey] is the version that is currently running. Writing it explicitly means
     * the next build sees an upgrade even when this is the first version that has the changelog
     * feature and therefore never recorded a "last seen" version of its own.
     */
    suspend fun rememberPending(
        versionName: String,
        notes: String,
        releaseUrl: String?,
        previousVersionKey: String,
    ) {
        dataStore.edit { prefs ->
            prefs[Keys.lastSeen] = previousVersionKey
            prefs[Keys.pendingVersion] = versionName
            prefs[Keys.pendingNotes] = notes
            if (releaseUrl == null) prefs.remove(Keys.pendingUrl)
            else prefs[Keys.pendingUrl] = releaseUrl
        }
    }

    /** The saved notes for [versionName], or null if they belong to a different release. */
    suspend fun pendingFor(versionName: String): PendingChangelog? {
        val prefs = dataStore.data.first()
        val pendingVersion = prefs[Keys.pendingVersion] ?: return null
        if (pendingVersion != versionName) return null
        return PendingChangelog(
            versionName = pendingVersion,
            notes = prefs[Keys.pendingNotes].orEmpty(),
            releaseUrl = prefs[Keys.pendingUrl],
        )
    }

    suspend fun clearPending() {
        dataStore.edit { prefs ->
            prefs.remove(Keys.pendingVersion)
            prefs.remove(Keys.pendingNotes)
            prefs.remove(Keys.pendingUrl)
        }
    }
}

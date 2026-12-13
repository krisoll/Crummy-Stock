package com.example.stockapplication.data.update

import android.content.Context
import android.content.pm.PackageManager
import com.example.stockapplication.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChangelogUiState(
    val visible: Boolean = false,
    val versionName: String = BuildConfig.VERSION_NAME,
    val notes: String = "",
    val releaseUrl: String? = null,
    val loading: Boolean = false,
)

/**
 * Shows the release notes once after the app moves to a new version.
 *
 * Notes take one of three routes, in order:
 *  1. the in-app updater saved them before launching the installer (works offline);
 *  2. the version tag's release body is fetched from GitHub;
 *  3. the dialog shows a generic "updated to …" message.
 *
 * A fresh install is not an update and stays quiet. A build that predates this feature has no
 * stored "last seen" version, so the install/update timestamps distinguish the first update from
 * a first install.
 */
class ChangelogManager(context: Context, private val scope: CoroutineScope) {

    private val appContext = context.applicationContext
    private val store = ChangelogStore(appContext)
    private val checker = UpdateChecker(appContext)

    private val _state = MutableStateFlow(ChangelogUiState())
    val state: StateFlow<ChangelogUiState> = _state.asStateFlow()

    private var checkJob: Job? = null
    private var checked = false

    fun checkForChangelog() {
        if (checked || checkJob?.isActive == true) return
        checked = true
        checkJob = scope.launch {
            var updateDetected = false
            try {
                val currentKey = currentVersionKey()
                val lastSeen = store.lastSeenVersion()

                if (lastSeen == null) {
                    if (!wasInstalledOverAnEarlierBuild()) {
                        store.setLastSeenVersion(currentKey)
                        return@launch
                    }
                    updateDetected = true
                } else {
                    if (lastSeen == currentKey) {
                        store.clearPending()
                        return@launch
                    }
                    val lastSeenName = lastSeen.substringBefore(':')
                    if (!isVersionNewer(BuildConfig.VERSION_NAME, lastSeenName)) {
                        // A downgrade or a rebuild with the same name is not a "what's new".
                        store.setLastSeenVersion(currentKey)
                        store.clearPending()
                        return@launch
                    }
                    updateDetected = true
                }

                // The updater writes these just before the installer opens, so the common case
                // needs no network at all on the first launch of the new build.
                val pending = store.pendingFor(BuildConfig.VERSION_NAME)
                if (pending != null && pending.notes.isNotBlank()) {
                    show(pending.notes, pending.releaseUrl)
                    return@launch
                }

                _state.update {
                    it.copy(visible = true, versionName = BuildConfig.VERSION_NAME, loading = true)
                }
                val info = checker.releaseInfoFor(BuildConfig.VERSION_NAME)
                _state.update {
                    it.copy(
                        loading = false,
                        notes = cleanReleaseNotes(info?.notes.orEmpty()),
                        releaseUrl = info?.htmlUrl,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The notes are a nicety. Only show the generic message when this launch really
                // is an update; a storage failure on a fresh install should stay quiet.
                if (updateDetected) {
                    _state.update { it.copy(visible = true, loading = false, notes = "") }
                }
            }
        }
    }

    /** Marks the current version as seen and hides the dialog. */
    fun dismiss() {
        checkJob?.cancel()
        checkJob = null
        _state.update { it.copy(visible = false) }
        scope.launch {
            try {
                store.setLastSeenVersion(currentVersionKey())
                store.clearPending()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed write can make the notes appear again next launch; harmless.
            }
        }
    }

    private fun show(notes: String, releaseUrl: String?) {
        _state.value = ChangelogUiState(
            visible = true,
            versionName = BuildConfig.VERSION_NAME,
            notes = cleanReleaseNotes(notes),
            releaseUrl = releaseUrl,
        )
    }

    private fun currentVersionKey(): String =
        "${BuildConfig.VERSION_NAME}:${BuildConfig.VERSION_CODE}"

    /**
     * Fallback for installs that predate this feature and therefore never stored a version.
     *
     * `lastUpdateTime` moves forward when an APK is installed over an existing one, while a
     * fresh install has both timestamps (nearly) equal. Debug builds are excluded because every
     * `installDebug` would otherwise pop a release-notes dialog during development.
     */
    private fun wasInstalledOverAnEarlierBuild(): Boolean {
        if (BuildConfig.DEBUG) return false
        return try {
            @Suppress("DEPRECATION")
            val info = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            info.lastUpdateTime > info.firstInstallTime + 60_000L
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }
}

/**
 * Turns GitHub's Markdown release body into readable dialog text.
 *
 * The dialog intentionally does not render Markdown: a release body is untrusted text and a
 * full Markdown renderer is a lot of surface for a once-per-update popup. Stripping the markers
 * and keeping the headings and bullets gives the same information without links or images.
 */
internal fun cleanReleaseNotes(raw: String): String {
    if (raw.isBlank()) return ""

    val lines = raw.lineSequence()
        .map { line ->
            var text = line.trim()
            while (text.startsWith("#")) text = text.removePrefix("#").trimStart()
            text
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
                .replace(Regex("__(.+?)__"), "$1")
                .replace(Regex("(?<!\\*)\\*([^*]+)\\*(?!\\*)"), "$1")
                .replace(Regex("`([^`]+)`"), "$1")
                .replace(Regex("\\[([^]]+)]\\(([^)]+)\\)"), "$1")
                .let { cleaned ->
                    when {
                        cleaned.startsWith("* ") -> "• " + cleaned.removePrefix("* ").trim()
                        cleaned.startsWith("- ") -> "• " + cleaned.removePrefix("- ").trim()
                        else -> cleaned
                    }
                }
        }
        .filterNot { line ->
            line.equals("What's Changed", ignoreCase = true) ||
                line.equals("Changes", ignoreCase = true) ||
                line.startsWith("Full Changelog", ignoreCase = true)
        }
        .joinToString("\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    return lines
}

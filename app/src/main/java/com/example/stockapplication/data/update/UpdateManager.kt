package com.example.stockapplication.data.update

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.stockapplication.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** How long the automatic check waits between launches. */
private const val AutoCheckIntervalMillis = 24L * 60L * 60L * 1000L

enum class UpdatePhase {
    IDLE,
    CHECKING,
    AVAILABLE,
    DOWNLOADING,
    READY,
    UP_TO_DATE,
    ERROR,
}

/**
 * Everything the update dialog needs to draw itself.
 *
 * [dialogVisible] is separate from [phase] because an automatic check is silent while it runs and
 * when it finds nothing: only a manual check should say "you're up to date".
 */
data class UpdateUiState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val release: UpdateRelease? = null,
    /** 0..1 while downloading, or null when the size is unknown. */
    val progress: Float? = null,
    val failure: UpdateFailure? = null,
    val dialogVisible: Boolean = false,
    val downloadedApk: File? = null,
    /** Set after Android sends the user to the "install unknown apps" screen. */
    val installPermissionMissing: Boolean = false,
)

/**
 * Owns the update check, the download, and the hand-off to Android's package installer.
 *
 * One instance lives for the whole process (see `StockApplication`), so a download survives a
 * rotation and the dialog does not restart from scratch every time the activity is recreated.
 * It never checks on its own at construction: `checkIfDue` is called when the main screen opens.
 */
class UpdateManager(context: Context, private val scope: CoroutineScope) {

    private val appContext = context.applicationContext
    private val checker = UpdateChecker(appContext)
    private val preferences = UpdatePreferences(appContext)
    private val changelog = ChangelogStore(appContext)

    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    val autoCheckEnabled: StateFlow<Boolean> = preferences.autoCheckEnabled.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = true,
    )

    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    /**
     * Runs the daily check if the user allows it and a day has passed.
     *
     * Called when the app's main screen enters composition. A process that is started and closed
     * repeatedly does not hammer GitHub: the timestamp is persisted, not held in memory.
     */
    fun checkIfDue() {
        scope.launch {
            try {
                if (!preferences.autoCheckEnabled.first()) return@launch
                val lastCheck = preferences.lastCheckMillis()
                if (System.currentTimeMillis() - lastCheck < AutoCheckIntervalMillis) return@launch
                check(manual = false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // An unreadable preference file should disable the automatic check for this
                // launch, not crash the app. The manual button still works.
            }
        }
    }

    fun check(manual: Boolean) {
        if (checkJob?.isActive == true || downloadJob?.isActive == true) {
            // A manual tap while the automatic check is already in flight should make its result
            // visible rather than do nothing.
            if (manual) _state.update { it.copy(dialogVisible = true) }
            return
        }

        checkJob = scope.launch {
            _state.update {
                it.copy(
                    phase = UpdatePhase.CHECKING,
                    release = null,
                    progress = null,
                    failure = null,
                    dialogVisible = manual,
                )
            }
            val result = checker.checkForUpdate()
            if (!isActive) return@launch
            // A failed timestamp write only means the next launch may check again; it must not
            // leave the dialog stuck on "checking". Cancellation still has to propagate.
            try {
                preferences.setLastCheckMillis(System.currentTimeMillis())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nothing useful to show for this one; the check itself succeeded or failed
                // with a result that is handled below.
            }

            when (result) {
                is UpdateCheck.Available -> _state.update {
                    it.copy(
                        phase = UpdatePhase.AVAILABLE,
                        release = result.release,
                        failure = null,
                        dialogVisible = true,
                    )
                }

                UpdateCheck.UpToDate -> _state.update {
                    it.copy(
                        phase = if (manual) UpdatePhase.UP_TO_DATE else UpdatePhase.IDLE,
                        release = null,
                        failure = null,
                        dialogVisible = manual,
                    )
                }

                is UpdateCheck.Failed -> _state.update {
                    it.copy(
                        phase = if (manual) UpdatePhase.ERROR else UpdatePhase.IDLE,
                        release = null,
                        failure = result.failure,
                        dialogVisible = manual,
                    )
                }
            }
        }
    }

    fun download() {
        val release = _state.value.release ?: return
        if (downloadJob?.isActive == true || checkJob?.isActive == true) return

        downloadJob = scope.launch {
            _state.update {
                it.copy(
                    phase = UpdatePhase.DOWNLOADING,
                    progress = 0f,
                    failure = null,
                    downloadedApk = null,
                    installPermissionMissing = false,
                    dialogVisible = true,
                )
            }

            val result = checker.download(release) { downloaded, total ->
                val ratio = if (total > 0) {
                    (downloaded.toFloat() / total).coerceIn(0f, 1f)
                } else {
                    null
                }
                _state.update { it.copy(progress = ratio) }
            }

            when (result) {
                is UpdateDownload.Ready -> _state.update {
                    it.copy(
                        phase = UpdatePhase.READY,
                        downloadedApk = result.apk,
                        progress = 1f,
                        failure = null,
                    )
                }

                is UpdateDownload.Failed -> _state.update {
                    it.copy(
                        phase = UpdatePhase.ERROR,
                        progress = null,
                        failure = result.failure,
                    )
                }
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _state.update {
            it.copy(
                phase = UpdatePhase.AVAILABLE,
                progress = null,
                downloadedApk = null,
            )
        }
    }

    /** Hides the dialog and forgets anything downloaded, unless a download is still running. */
    fun dismiss() {
        if (_state.value.phase == UpdatePhase.DOWNLOADING) return
        checkJob?.cancel()
        checkJob = null
        downloadJob?.cancel()
        downloadJob = null
        _state.value.downloadedApk?.delete()
        _state.value = UpdateUiState()
    }

    fun retry() {
        val current = _state.value
        when {
            // A valid APK that only failed at the installer (for example, a missing permission)
            // should be retried in place rather than downloaded again.
            current.downloadedApk?.exists() == true -> install()
            current.release != null -> download()
            else -> check(manual = true)
        }
    }

    /**
     * Hands the downloaded APK to Android's package installer.
     *
     * Android 8+ additionally requires the user to allow this app to install unknown apps. When
     * that grant is missing the manager opens the right settings page instead of launching an
     * installer that would immediately fail; the dialog stays open so the next tap can install.
     */
    fun install() {
        scope.launch {
            val apk = _state.value.downloadedApk ?: return@launch
            if (!apk.exists()) {
                _state.update {
                    it.copy(
                        phase = UpdatePhase.ERROR,
                        failure = UpdateFailure(UpdateFailureKind.DOWNLOAD),
                    )
                }
                return@launch
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !appContext.packageManager.canRequestPackageInstalls()
            ) {
                _state.update { it.copy(installPermissionMissing = true) }
                withContext(Dispatchers.Main) { openUnknownSourcesSettings() }
                return@launch
            }

            // Save the notes before the installer replaces the process. The new build reads
            // them on its first launch and shows them as "what's new"; the write has to happen
            // before the install intent, not after, because Android may kill us as it installs.
            val release = _state.value.release
            if (release != null) {
                try {
                    changelog.rememberPending(
                        versionName = release.versionName,
                        notes = release.notes,
                        releaseUrl = releaseUrl(release),
                        previousVersionKey = currentVersionKey(),
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The new build can still fetch the notes from GitHub; an install must not
                    // be blocked because a preference write failed.
                }
            }

            withContext(Dispatchers.Main) {
                try {
                    val uri = FileProvider.getUriForFile(
                        appContext,
                        "${appContext.packageName}.fileprovider",
                        apk,
                    )
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        // Some OEM installers look at the clip data rather than the intent data
                        // alone when deciding whether the read grant applies.
                        clipData = android.content.ClipData.newRawUri(apk.name, uri)
                    }
                    appContext.startActivity(intent)
                    _state.update { it.copy(installPermissionMissing = false) }
                } catch (e: Exception) {
                    _state.update {
                        it.copy(
                            phase = UpdatePhase.ERROR,
                            failure = UpdateFailure(UpdateFailureKind.UNKNOWN),
                        )
                    }
                }
            }
        }
    }

    private fun currentVersionKey(): String =
        "${BuildConfig.VERSION_NAME}:${BuildConfig.VERSION_CODE}"

    private fun releaseUrl(release: UpdateRelease): String =
        "https://github.com/${BuildConfig.UPDATE_REPOSITORY}/releases/tag/${release.tagName}"

    fun setAutoCheckEnabled(enabled: Boolean) {
        scope.launch {
            try {
                preferences.setAutoCheckEnabled(enabled)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The switch is a convenience; a failed write must not take the app down. The
                // next launch simply sees the previous value.
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun openUnknownSourcesSettings() {
        val packageUri = "package:${appContext.packageName}".toUri()
        try {
            appContext.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            // Not every OEM exposes the per-app page; the app details page always exists and is
            // one tap away from the same switch on those devices. If even that is missing, the
            // dialog still explains what to enable, so there is nothing useful to crash over.
            runCatching {
                appContext.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }
}

private val Context.updateDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "updates"
)

/**
 * The small amount of state that must survive a process death: the user's preference and when
 * the last automatic check ran. Kept in its own DataStore rather than `AppSettings` because it
 * is updater bookkeeping, not a setting the rest of the app should observe.
 */
private class UpdatePreferences(private val context: Context) {

    private object Keys {
        val autoCheck = booleanPreferencesKey("auto_check_enabled")
        val lastCheck = longPreferencesKey("last_check_millis")
    }

    val autoCheckEnabled: Flow<Boolean> = context.updateDataStore.data.map { prefs ->
        prefs[Keys.autoCheck] ?: true
    }

    suspend fun setAutoCheckEnabled(enabled: Boolean) {
        context.updateDataStore.edit { prefs -> prefs[Keys.autoCheck] = enabled }
    }

    suspend fun lastCheckMillis(): Long =
        context.updateDataStore.data.map { prefs -> prefs[Keys.lastCheck] ?: 0L }.first()

    suspend fun setLastCheckMillis(millis: Long) {
        context.updateDataStore.edit { prefs -> prefs[Keys.lastCheck] = millis }
    }
}

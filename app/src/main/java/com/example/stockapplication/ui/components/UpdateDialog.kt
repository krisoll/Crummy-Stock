package com.example.stockapplication.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.stockapplication.BuildConfig
import com.example.stockapplication.R
import com.example.stockapplication.data.update.UpdateFailure
import com.example.stockapplication.data.update.UpdateFailureKind
import com.example.stockapplication.data.update.UpdateManager
import com.example.stockapplication.data.update.UpdatePhase
import com.example.stockapplication.data.update.UpdateUiState
import com.example.stockapplication.data.update.cleanReleaseNotes
import kotlin.math.roundToInt

/**
 * The one modal the updater shows: a newer release, download progress, or the install prompt.
 *
 * Rendered from the process-scoped [UpdateManager], so rotating the phone does not lose an
 * in-flight download or forget which release was found.
 */
@Composable
fun UpdateDialog(manager: UpdateManager) {
    val state by manager.state.collectAsStateWithLifecycle()
    if (!state.dialogVisible) return

    // Checking and downloading are not cancellable by tapping outside: the buttons inside the
    // dialog are the explicit way out, and a stray tap on the scrim should not abandon a download.
    val dismissible = state.phase != UpdatePhase.CHECKING &&
        state.phase != UpdatePhase.DOWNLOADING

    AlertDialog(
        onDismissRequest = { if (dismissible) manager.dismiss() },
        title = { Text(titleFor(state)) },
        text = { BodyFor(state) },
        confirmButton = { ConfirmButtonFor(state, manager) },
        dismissButton = { DismissButtonFor(state, manager) },
    )
}

@Composable
private fun titleFor(state: UpdateUiState): String = when (state.phase) {
    UpdatePhase.CHECKING -> stringResource(R.string.update_checking_title)
    UpdatePhase.DOWNLOADING -> stringResource(R.string.update_downloading_title)
    UpdatePhase.READY -> stringResource(R.string.update_ready_title)
    UpdatePhase.UP_TO_DATE -> stringResource(R.string.update_up_to_date_title)
    UpdatePhase.ERROR -> stringResource(R.string.update_failed_title)
    else -> stringResource(R.string.update_available_title)
}

@Composable
private fun BodyFor(state: UpdateUiState) {
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when (state.phase) {
            UpdatePhase.CHECKING -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = stringResource(R.string.update_checking_body),
                    modifier = Modifier.padding(start = 10.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            UpdatePhase.AVAILABLE -> {
                val release = state.release
                if (release != null) {
                    Text(
                        text = stringResource(
                            R.string.update_available_body,
                            release.versionName,
                            BuildConfig.VERSION_NAME,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    val notes = remember(release.notes) { cleanReleaseNotes(release.notes) }
                    if (notes.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.update_release_notes),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Text(
                            text = notes,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            UpdatePhase.DOWNLOADING -> {
                val progress = state.progress
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                    text = if (progress != null) {
                        stringResource(
                            R.string.update_downloading_percent,
                            (progress * 100).roundToInt(),
                        )
                    } else {
                        stringResource(R.string.update_downloading)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            UpdatePhase.READY -> {
                Text(
                    text = stringResource(R.string.update_ready_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (state.installPermissionMissing) {
                    Text(
                        text = stringResource(R.string.update_install_permission),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            UpdatePhase.UP_TO_DATE -> Text(
                text = stringResource(R.string.update_up_to_date_body, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.bodyMedium,
            )

            UpdatePhase.ERROR -> Text(
                text = failureText(state.failure),
                style = MaterialTheme.typography.bodyMedium,
            )

            UpdatePhase.IDLE -> Unit
        }
    }
}

@Composable
private fun failureText(failure: UpdateFailure?): String = when (failure?.kind) {
    UpdateFailureKind.NETWORK -> stringResource(R.string.update_error_network)
    UpdateFailureKind.RATE_LIMITED -> stringResource(R.string.update_error_rate_limit)
    UpdateFailureKind.NOT_FOUND -> stringResource(R.string.update_error_not_found)
    UpdateFailureKind.HTTP -> stringResource(R.string.update_error_http, failure.httpStatus ?: 0)
    UpdateFailureKind.DOWNLOAD -> stringResource(R.string.update_error_download)
    UpdateFailureKind.CHECKSUM -> stringResource(R.string.update_error_checksum)
    UpdateFailureKind.NOT_AN_APK -> stringResource(R.string.update_error_not_apk)
    UpdateFailureKind.WRONG_PACKAGE -> stringResource(R.string.update_error_wrong_package)
    UpdateFailureKind.OLD_VERSION -> stringResource(R.string.update_error_old_version)
    UpdateFailureKind.SIGNING_KEY -> stringResource(R.string.update_error_signing)
    UpdateFailureKind.UNKNOWN, null -> stringResource(R.string.update_error_unknown)
}

@Composable
private fun ConfirmButtonFor(state: UpdateUiState, manager: UpdateManager) {
    when (state.phase) {
        UpdatePhase.CHECKING -> TextButton(onClick = manager::dismiss) {
            Text(stringResource(R.string.update_close))
        }

        UpdatePhase.AVAILABLE -> TextButton(onClick = manager::download) {
            Text(stringResource(R.string.update_now))
        }

        UpdatePhase.DOWNLOADING -> TextButton(onClick = manager::cancelDownload) {
            Text(stringResource(R.string.update_cancel))
        }

        UpdatePhase.READY -> TextButton(onClick = manager::install) {
            Text(stringResource(R.string.update_install))
        }

        UpdatePhase.UP_TO_DATE -> TextButton(onClick = manager::dismiss) {
            Text(stringResource(R.string.update_close))
        }

        UpdatePhase.ERROR -> TextButton(onClick = manager::retry) {
            Text(stringResource(R.string.update_retry))
        }

        UpdatePhase.IDLE -> Unit
    }
}

@Composable
private fun DismissButtonFor(state: UpdateUiState, manager: UpdateManager) {
    when (state.phase) {
        UpdatePhase.AVAILABLE, UpdatePhase.READY -> TextButton(onClick = manager::dismiss) {
            Text(stringResource(R.string.update_later))
        }

        UpdatePhase.ERROR -> TextButton(onClick = manager::dismiss) {
            Text(stringResource(R.string.update_close))
        }

        else -> Unit
    }
}

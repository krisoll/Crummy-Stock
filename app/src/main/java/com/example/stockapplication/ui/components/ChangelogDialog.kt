package com.example.stockapplication.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.stockapplication.R
import com.example.stockapplication.data.update.ChangelogManager

/**
 * The once-per-version "what's new" dialog.
 *
 * It is deliberately quieter than the updater dialog: a single "Got it" button, no update
 * decisions, and a link to the GitHub release for the full notes. The body is already stripped
 * of Markdown by the manager, so it is drawn as plain readable text.
 */
@Composable
fun ChangelogDialog(manager: ChangelogManager) {
    val state by manager.state.collectAsStateWithLifecycle()
    if (!state.visible) return

    val releaseUrl = state.releaseUrl
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = manager::dismiss,
        title = { Text(stringResource(R.string.changelog_title, state.versionName)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when {
                    state.loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = stringResource(R.string.changelog_loading),
                            modifier = Modifier.padding(start = 10.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    state.notes.isBlank() -> Text(
                        text = stringResource(R.string.changelog_fallback, state.versionName),
                        style = MaterialTheme.typography.bodyMedium,
                    )

                    else -> {
                        Text(
                            text = stringResource(R.string.changelog_notes_label),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Text(
                            text = state.notes,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = manager::dismiss) {
                Text(stringResource(R.string.changelog_close))
            }
        },
        dismissButton = {
            if (!state.loading && !releaseUrl.isNullOrBlank()) {
                TextButton(
                    onClick = { releaseUrl?.let { runCatching { uriHandler.openUri(it) } } }
                ) {
                    Text(stringResource(R.string.changelog_view_release))
                }
            }
        },
    )
}

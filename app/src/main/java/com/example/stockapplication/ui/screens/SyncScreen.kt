package com.example.stockapplication.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.stockapplication.R
import com.example.stockapplication.StockApplication
import com.example.stockapplication.data.SyncRoleMain
import com.example.stockapplication.data.SyncRoleSub
import com.example.stockapplication.data.sync.SyncConfig
import com.example.stockapplication.data.sync.SyncMode
import com.example.stockapplication.data.sync.SyncStatus
import com.example.stockapplication.data.sync.SyncTransportKind
import com.example.stockapplication.ui.components.SyncStatusBanner
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The Sync panel.
 *
 * It is a form, not a wizard: the hub is one of two transports and the rest is a handful of
 * settings. Nothing is written to the hub by opening this screen, and "Save" only stores what the
 * form says — the buttons at the top are the only things that talk to the network.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SyncScreen(
    manager: com.example.stockapplication.data.sync.SyncManager,
    syncStatus: SyncStatus,
    oversoldCount: Int = 0,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ui by manager.state.collectAsStateWithLifecycle()
    var draft by remember(ui.config) { mutableStateOf(ui.config) }
    var showResetDialog by remember { mutableStateOf(false) }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            draft = draft.copy(folderUri = uri.toString(), transport = SyncTransportKind.FOLDER)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.sync_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- status and actions
            SyncCard {
                Text(stringResource(R.string.sync_status), style = MaterialTheme.typography.titleMedium)
                SyncStatusBanner(
                    status = syncStatus,
                    detailOverride = when {
                        ui.busy -> ui.progress
                        ui.error.isNotBlank() -> ui.error
                        else -> null
                    },
                )
                Text(
                    stringResource(
                        R.string.sync_last_time,
                        if (ui.config.lastSyncAt > 0L) formatTime(ui.config.lastSyncAt) else stringResource(R.string.sync_never),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (ui.config.lastSeq > 0L) {
                    Text(
                        stringResource(R.string.sync_position, ui.config.lastSeq),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (ui.error.isBlank() && ui.lastMessage.isNotBlank()) {
                    Text(ui.lastMessage, style = MaterialTheme.typography.bodyMedium)
                }
                if (ui.conflictedStockEvents.isNotEmpty()) {
                    Text(
                        stringResource(
                            R.string.sync_stocktake_conflicts,
                            ui.conflictedStockEvents.size,
                        ),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (oversoldCount > 0) {
                    Text(
                        stringResource(R.string.sync_oversold, oversoldCount),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (ui.busy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { manager.startSync(SyncMode.SYNC, draft) },
                        enabled = !ui.busy && draft.enabled && draft.hasHub,
                    ) {
                        Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.sync_now))
                    }
                    OutlinedButton(
                        onClick = { manager.startSync(SyncMode.PULL, draft) },
                        enabled = !ui.busy && draft.enabled && draft.hasHub,
                    ) { Text(stringResource(R.string.sync_pull)) }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextButton(
                        onClick = { manager.startSync(SyncMode.FULL, draft) },
                        enabled = !ui.busy && draft.enabled && draft.hasHub,
                    ) { Text(stringResource(R.string.sync_full)) }
                    TextButton(
                        onClick = {
                            scope.launch {
                                manager.saveConfig(draft)
                                manager.forgetHub()
                            }
                        },
                        enabled = !ui.busy,
                    ) { Text(stringResource(R.string.sync_forget)) }
                    TextButton(
                        onClick = { showResetDialog = true },
                        enabled = !ui.busy && draft.enabled && draft.hasHub,
                    ) {
                        Text(
                            stringResource(R.string.sync_reset_hub),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            // ---- connection
            SyncCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.sync_enabled), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Switch(checked = draft.enabled, onCheckedChange = { draft = draft.copy(enabled = it) })
                }
                Text(
                    stringResource(R.string.sync_enabled_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(stringResource(R.string.sync_transport), style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = draft.transport == SyncTransportKind.GITHUB,
                        onClick = { draft = draft.copy(transport = SyncTransportKind.GITHUB) },
                        label = { Text(stringResource(R.string.sync_transport_github)) },
                    )
                    FilterChip(
                        selected = draft.transport == SyncTransportKind.FOLDER,
                        onClick = { draft = draft.copy(transport = SyncTransportKind.FOLDER) },
                        label = { Text(stringResource(R.string.sync_transport_folder)) },
                    )
                }
                if (draft.transport == SyncTransportKind.GITHUB) {
                    OutlinedTextField(
                        value = draft.repo,
                        onValueChange = { draft = draft.copy(repo = it) },
                        label = { Text(stringResource(R.string.sync_repo)) },
                        placeholder = { Text("owner/name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = draft.branch,
                            onValueChange = { draft = draft.copy(branch = it) },
                            label = { Text(stringResource(R.string.sync_branch)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = draft.prefix,
                            onValueChange = { draft = draft.copy(prefix = it) },
                            label = { Text(stringResource(R.string.sync_prefix)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedTextField(
                        value = draft.token,
                        onValueChange = { draft = draft.copy(token = it) },
                        label = { Text(stringResource(R.string.sync_token)) },
                        supportingText = { Text(stringResource(R.string.sync_token_hint)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        if (draft.folderUri.isBlank()) stringResource(R.string.sync_folder_none)
                        else manager.folderDisplayName(draft.folderUri),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedButton(onClick = { folderPicker.launch(null) }) {
                        Text(stringResource(R.string.sync_folder_choose))
                    }
                }
            }

            // ---- this shop
            SyncCard {
                Text(stringResource(R.string.sync_this_shop), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.sync_role), style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = draft.role == SyncRoleMain,
                        onClick = { draft = draft.copy(role = SyncRoleMain) },
                        label = { Text(stringResource(R.string.sync_role_main)) },
                    )
                    FilterChip(
                        selected = draft.role == SyncRoleSub,
                        onClick = { draft = draft.copy(role = SyncRoleSub) },
                        label = { Text(stringResource(R.string.sync_role_sub)) },
                    )
                }
                Text(
                    stringResource(R.string.sync_role_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = draft.locationName,
                    onValueChange = { draft = draft.copy(locationName = it) },
                    label = { Text(stringResource(R.string.sync_location_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.deviceName,
                    onValueChange = { draft = draft.copy(deviceName = it) },
                    label = { Text(stringResource(R.string.sync_device_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.sync_identity, draft.locationId.ifBlank { "—" }, draft.deviceId.ifBlank { "—" }),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // ---- options
            SyncCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.sync_photos), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Switch(checked = draft.photos, onCheckedChange = { draft = draft.copy(photos = it) })
                }
                Text(
                    stringResource(R.string.sync_photos_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { scope.launch { manager.saveConfig(draft) } },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.sync_save)) }
            }

            // ---- locations
            if (ui.locations.isNotEmpty()) {
                SyncCard {
                    Text(stringResource(R.string.sync_locations), style = MaterialTheme.typography.titleMedium)
                    ui.locations.forEach { location ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(location.name, modifier = Modifier.weight(1f))
                            Text(
                                if (location.role == SyncRoleMain) stringResource(R.string.sync_role_main)
                                else stringResource(R.string.sync_role_sub),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // ---- pending proposals
            if (ui.requests.isNotEmpty()) {
                SyncCard {
                    Text(stringResource(R.string.sync_requests), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.sync_requests_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ui.requests.forEach { request ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(request.kind, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    request.targetUuid.take(18),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (request.kind == "transfer") {
                                TextButton(
                                    onClick = { scope.launch { manager.receiveTransfer(request.uuid) } },
                                ) { Text(stringResource(R.string.sync_receive)) }
                            } else if (ui.config.role == SyncRoleMain) {
                                TextButton(
                                    onClick = { scope.launch { manager.applyRequest(request.uuid) } },
                                ) { Text(stringResource(R.string.sync_apply)) }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.size(24.dp))
        }
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.sync_reset_hub_title)) },
            text = { Text(stringResource(R.string.sync_reset_hub_warning)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        manager.startResetFromHub(draft)
                    },
                ) {
                    Text(
                        stringResource(R.string.sync_reset_hub_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.sync_reset_hub_cancel))
                }
            },
        )
    }

    ui.poolJoin?.let {
        AlertDialog(
            onDismissRequest = manager::cancelPoolJoin,
            title = { Text(stringResource(R.string.sync_pool_join_title)) },
            text = { Text(stringResource(R.string.sync_pool_join_body)) },
            confirmButton = {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextButton(
                        onClick = { manager.startPoolJoinResolution(addLocalStock = true) },
                    ) { Text(stringResource(R.string.sync_pool_join_add)) }
                    TextButton(
                        onClick = { manager.startPoolJoinResolution(addLocalStock = false) },
                    ) { Text(stringResource(R.string.sync_pool_join_replace)) }
                }
            },
            dismissButton = {
                TextButton(onClick = manager::cancelPoolJoin) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun SyncCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            content()
        }
    }
}

private fun formatTime(at: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(at))

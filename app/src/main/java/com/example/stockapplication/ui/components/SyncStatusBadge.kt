package com.example.stockapplication.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.stockapplication.R
import com.example.stockapplication.data.sync.SyncHealth
import com.example.stockapplication.data.sync.SyncStatus
import com.example.stockapplication.ui.theme.isDark

/**
 * The large colour-coded state card used at the top of the Sync screen.
 *
 * [detailOverride] lets the caller replace the generic sentence with the live progress or the
 * actual error text. The icon and accent still come from [status], so the colour never disagrees
 * with the headline.
 */
@Composable
fun SyncStatusBanner(
    status: SyncStatus,
    modifier: Modifier = Modifier,
    detailOverride: String? = null,
) {
    val accent = syncStatusAccent(status.health)
    val container = accent.copy(alpha = if (MaterialTheme.colorScheme.surface.isDark()) 0.24f else 0.12f)
    val detail = detailOverride?.takeIf { it.isNotBlank() } ?: syncStatusDetail(status)
    Surface(
        color = container,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SyncStatusIcon(status.health, accent, 26.dp)
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = syncStatusTitle(status.health),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                )
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** A compact version for the Config page, where a full card would dominate the section. */
@Composable
fun SyncStatusChip(
    status: SyncStatus,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val accent = syncStatusAccent(status.health)
    val container = accent.copy(alpha = if (MaterialTheme.colorScheme.surface.isDark()) 0.24f else 0.12f)
    val openSyncLabel = stringResource(R.string.sync_title)
    val clickableModifier = if (onClick != null) {
        modifier.clickable(
            onClickLabel = openSyncLabel,
            role = Role.Button,
            onClick = onClick,
        )
    } else {
        modifier
    }
    Surface(
        color = container,
        shape = CircleShape,
        modifier = clickableModifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SyncStatusIcon(status.health, accent, 16.dp)
            Spacer(Modifier.width(6.dp))
            Text(
                text = syncStatusTitle(status.health),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = accent,
            )
        }
    }
}

@Composable
private fun SyncStatusIcon(health: SyncHealth, tint: Color, size: Dp) {
    val icon = syncStatusIcon(health)
    if (health == SyncHealth.SYNCING) {
        // A frame clock only while the state is actually in flight: an idle screen does not keep
        // animating an invisible rotation.
        val transition = rememberInfiniteTransition(label = "sync-status")
        val rotation by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1400, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "sync-status-rotation",
        )
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .size(size)
                .graphicsLayer { rotationZ = rotation },
        )
    } else {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(size),
        )
    }
}

private fun syncStatusIcon(health: SyncHealth): ImageVector = when (health) {
    SyncHealth.UP_TO_DATE -> Icons.Default.CheckCircle
    SyncHealth.PENDING -> Icons.Default.CloudUpload
    SyncHealth.STALE -> Icons.Default.Schedule
    SyncHealth.SYNCING -> Icons.Default.Sync
    SyncHealth.ERROR -> Icons.Default.Error
    SyncHealth.NEVER_SYNCED -> Icons.Default.CloudOff
    SyncHealth.SETUP -> Icons.Default.Settings
    SyncHealth.OFF -> Icons.Default.CloudOff
}

@Composable
private fun syncStatusAccent(health: SyncHealth): Color {
    val dark = MaterialTheme.colorScheme.surface.isDark()
    return when (health) {
        SyncHealth.UP_TO_DATE -> if (dark) Color(0xFF81C784) else Color(0xFF2E7D32)
        SyncHealth.PENDING, SyncHealth.STALE, SyncHealth.SETUP ->
            if (dark) Color(0xFFFFB74D) else Color(0xFFB26A00)
        SyncHealth.SYNCING -> if (dark) Color(0xFF90CAF9) else Color(0xFF1565C0)
        SyncHealth.ERROR -> MaterialTheme.colorScheme.error
        SyncHealth.NEVER_SYNCED, SyncHealth.OFF -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

@Composable
private fun syncStatusTitle(health: SyncHealth): String = stringResource(
    when (health) {
        SyncHealth.UP_TO_DATE -> R.string.sync_state_up_to_date
        SyncHealth.PENDING -> R.string.sync_state_pending
        SyncHealth.STALE -> R.string.sync_state_stale
        SyncHealth.SYNCING -> R.string.sync_state_syncing
        SyncHealth.ERROR -> R.string.sync_state_error
        SyncHealth.NEVER_SYNCED -> R.string.sync_state_never
        SyncHealth.SETUP -> R.string.sync_state_setup
        SyncHealth.OFF -> R.string.sync_state_off
    }
)

@Composable
private fun syncStatusDetail(status: SyncStatus): String = when (status.health) {
    SyncHealth.UP_TO_DATE -> stringResource(R.string.sync_state_up_to_date_detail)
    SyncHealth.PENDING -> stringResource(R.string.sync_state_pending_detail)
    SyncHealth.STALE -> stringResource(R.string.sync_state_stale_detail)
    SyncHealth.SYNCING -> stringResource(R.string.sync_state_syncing_detail)
    SyncHealth.ERROR -> stringResource(R.string.sync_state_error_detail)
    SyncHealth.NEVER_SYNCED -> stringResource(R.string.sync_state_never_detail)
    SyncHealth.SETUP -> stringResource(R.string.sync_state_setup_detail)
    SyncHealth.OFF -> stringResource(R.string.sync_state_off_detail)
}

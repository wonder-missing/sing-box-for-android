package io.nekohasekai.sfa.compose.screen.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.vfs.relay.VfsRelayRuntime
import io.nekohasekai.sfa.vfs.relay.VfsRelayState

@Composable
fun VfsCard(
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    VfsRelayRuntime.ensure(context)
    val state by VfsRelayRuntime.state.collectAsState()
    val shares by VfsRelayRuntime.shares.collectAsState()
    val servers by VfsRelayRuntime.servers.collectAsState()
    val server = servers.firstOrNull { it.selected }
    val activeShares = shares.count { it.status != "revoked" && it.status != "stopped" }
    val hasShares = shares.any { it.status != "revoked" }
    val allStopped = hasShares && activeShares == 0
    val connected = state as? VfsRelayState.Connected
    val serving = connected != null && activeShares > 0
    val status =
        when {
            server == null -> stringResource(R.string.vfs_card_no_server)
            !hasShares -> stringResource(R.string.vfs_card_no_shares)
            allStopped -> stringResource(R.string.vfs_all_links_stopped)
            connected != null ->
                pluralStringResource(
                    R.plurals.vfs_relay_notification_text,
                    activeShares,
                    activeShares,
                )
            state is VfsRelayState.Connecting -> stringResource(R.string.share_files_connecting)
            state is VfsRelayState.Backoff -> stringResource(R.string.share_files_backoff)
            state is VfsRelayState.Error -> (state as VfsRelayState.Error).message
            else -> stringResource(R.string.vfs_starting)
        }
    val statusColor =
        when {
            state is VfsRelayState.Error -> MaterialTheme.colorScheme.error
            serving -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }

    Card(
        modifier = modifier.fillMaxWidth().clickable(onClick = onOpen),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier =
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.share_files_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = statusColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (connected != null && activeShares > 0) {
                Text(
                    text =
                        stringResource(
                            R.string.vfs_traffic_rate,
                            Libbox.formatBytes(connected.uplinkBps),
                            Libbox.formatBytes(connected.downlinkBps),
                        ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text =
                        stringResource(
                            R.string.vfs_traffic_total,
                            Libbox.formatBytes(connected.totalBytesSent),
                            Libbox.formatBytes(connected.totalBytesReceived),
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            server?.let {
                Text(
                    text = stringResource(R.string.vfs_server_label, it.name),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

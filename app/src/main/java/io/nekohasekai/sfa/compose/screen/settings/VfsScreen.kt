package io.nekohasekai.sfa.compose.screen.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.navigation.NavController
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.topbar.LocalScaffoldPadding
import io.nekohasekai.sfa.compose.topbar.OverrideTopBar
import io.nekohasekai.sfa.compose.util.ReadableNames
import io.nekohasekai.sfa.vfs.relay.RelayScope
import io.nekohasekai.sfa.vfs.relay.VfsPairingUi
import io.nekohasekai.sfa.vfs.relay.VfsRelayRuntime
import io.nekohasekai.sfa.vfs.relay.VfsRelayShareView
import io.nekohasekai.sfa.vfs.relay.VfsRelayState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private enum class SharePreset {
    RECOMMENDED,
    EVERYTHING,
    CUSTOMIZE,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VfsScreen(navController: NavController) {
    OverrideTopBar {
        TopAppBar(
            title = { Text(stringResource(R.string.vfs_links_title)) },
            navigationIcon = {
                IconButton(onClick = { navController.navigateUp() }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.content_description_back),
                    )
                }
            },
        )
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scaffoldPadding = LocalScaffoldPadding.current
    val supported = android.os.Build.VERSION.SDK_INT >= 24

    if (!supported) {
        Column(
            modifier = Modifier.fillMaxSize().padding(scaffoldPadding).padding(16.dp),
        ) {
            Text(stringResource(R.string.share_files_unsupported), style = MaterialTheme.typography.bodyLarge)
        }
        return
    }

    VfsRelayRuntime.ensure(context)
    val relayState by VfsRelayRuntime.state.collectAsState()
    val relayError = relayState as? VfsRelayState.Error
    val shares by VfsRelayRuntime.shares.collectAsState()
    val serverViews by VfsRelayRuntime.servers.collectAsState()
    val selectedServerId by VfsRelayRuntime.selectedServerId.collectAsState()
    val selectedServer = serverViews.firstOrNull { it.selected }

    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var showCreate by remember { mutableStateOf(false) }
    var preset by remember { mutableStateOf(SharePreset.RECOMMENDED) }
    var selectedScopes by remember { mutableStateOf(RelayScope.recommended()) }
    var selectedUris by remember { mutableStateOf<List<String>>(emptyList()) }
    var label by remember { mutableStateOf("") }
    var recentNames by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pairingShareId by remember { mutableStateOf<String?>(null) }
    var pairingLoading by remember { mutableStateOf(false) }
    var pairingError by remember { mutableStateOf<String?>(null) }
    var refilling by remember { mutableStateOf(false) }
    var revokeShareId by remember { mutableStateOf<String?>(null) }
    var filesShareId by remember { mutableStateOf<String?>(null) }
    var pickShareId by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(pairingShareId, shares) {
        while (pairingShareId != null || shares.any { it.pairExpiresAt != null }) {
            delay(1_000L)
            tick = System.currentTimeMillis()
        }
    }
    LaunchedEffect(tick, pairingShareId, pairingLoading, pairingError, shares) {
        val id = pairingShareId ?: return@LaunchedEffect
        if (pairingLoading || pairingError != null) return@LaunchedEffect
        val share = shares.firstOrNull { it.shareId == id }
        val endedWithoutPair =
            share == null ||
                share.status in setOf("revoked", "paused", "stopped", "failed", "pending", "offline") ||
                (share.status == "expired" && share.pairedAt == null)
        if (VfsRelayRuntime.pairingUi(id) == null && endedWithoutPair) {
            pairingShareId = null
        }
    }
    LaunchedEffect(Unit) {
        VfsRelayRuntime.syncServing(context)
    }
    LaunchedEffect(selectedServerId) {
        if (selectedServerId.isNotBlank()) {
            VfsRelayRuntime.syncServing(context)
        }
    }

    val openPairing: (String) -> Unit = { shareId ->
        pairingShareId = shareId
        pairingError = null
        message = null
        pairingLoading = VfsRelayRuntime.pairingUi(shareId) == null
        if (pairingLoading) {
            scope.launch {
                VfsRelayRuntime.newCode(context, shareId)
                    .onSuccess { if (pairingShareId == shareId) pairingLoading = false }
                    .onFailure {
                        if (pairingShareId == shareId) {
                            pairingError = it.message
                            pairingLoading = false
                        }
                    }
            }
        }
    }

    val addPickedUris: (List<Uri>) -> Unit = { uris ->
        val target = pickShareId
        pickShareId = null
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            val added = uris.map { it.toString() }
            if (target == null) {
                selectedUris = (selectedUris + added).distinct()
            } else {
                scope.launch {
                    busy = true
                    message = null
                    val current =
                        VfsRelayRuntime.sharesForDisplay()
                            .firstOrNull { it.shareId == target }
                            ?.selectedUris
                            .orEmpty()
                    VfsRelayRuntime
                        .setSelectedUris(context, target, (current + added).distinct())
                        .onFailure { message = it.message }
                    busy = false
                }
            }
        }
    }

    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            addPickedUris(uris)
        }

    val folderPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            addPickedUris(listOfNotNull(uri))
        }

    val resetCreateForm = {
        showCreate = false
        label = ""
        selectedUris = emptyList()
        preset = SharePreset.RECOMMENDED
        selectedScopes = RelayScope.recommended()
    }

    Column(
        modifier =
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(rememberScrollState())
            .padding(
                top = scaffoldPadding.calculateTopPadding() + 8.dp,
                bottom = scaffoldPadding.calculateBottomPadding() + 32.dp,
                start = 16.dp,
                end = 16.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (selectedServer == null) {
            Text(
                text = stringResource(R.string.vfs_no_server),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Button(onClick = { navController.navigate("settings/vfs_servers") }) {
                Text(stringResource(R.string.vfs_configure_server))
            }
            return@Column
        }

        if (relayError != null) {
            Text(
                text = relayError.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            relayError.actionable?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(onClick = { navController.navigate("settings/vfs_servers") }) {
                Text(stringResource(R.string.vfs_check_relay_servers))
            }
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        if (shares.isEmpty()) {
            Text(
                text = stringResource(R.string.vfs_card_no_shares),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        shares.forEach { share ->
            val relayName =
                serverViews.firstOrNull { it.id == share.serverId }?.name
                    ?: selectedServer.name
            ShareCard(
                share = share,
                relayName = relayName,
                now = tick,
                onPairing = { openPairing(share.shareId) },
                onStop = {
                    scope.launch {
                        busy = true
                        message = null
                        VfsRelayRuntime.setShareStopped(
                            context,
                            share.shareId,
                            stopped = true,
                        ).onFailure { message = it.message }
                        busy = false
                    }
                },
                onRevoke = { revokeShareId = share.shareId },
                onFiles = { filesShareId = share.shareId },
                enabled = !busy,
            )
        }
        Button(
            onClick = {
                message = null
                showCreate = true
            },
            enabled = !busy,
        ) {
            Text(stringResource(R.string.share_files_new))
        }
    }

    if (showCreate) {
        val createSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { if (!busy) resetCreateForm() },
            sheetState = createSheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(
                modifier =
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f)
                    .verticalScroll(rememberScrollState())
                    .imePadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.share_files_new),
                    style = MaterialTheme.typography.headlineSmall,
                )
                CreateShareForm(
                    label = label,
                    onLabel = { label = it },
                    onRandomName = {
                        val name =
                            ReadableNames.next(
                                excluding = recentNames + shares.map { it.label }.filter { it.isNotBlank() },
                            )
                        recentNames = recentNames + name
                        label = name
                    },
                    preset = preset,
                    onPreset = { chosen ->
                        preset = chosen
                        selectedScopes =
                            when (chosen) {
                                SharePreset.RECOMMENDED -> RelayScope.recommended()
                                SharePreset.EVERYTHING -> RelayScope.everything()
                                SharePreset.CUSTOMIZE -> selectedScopes.ifEmpty { RelayScope.recommended() }
                            }
                    },
                    selectedScopes = selectedScopes,
                    onToggleScope = { relayScope, checked ->
                        preset = SharePreset.CUSTOMIZE
                        selectedScopes =
                            if (checked) selectedScopes + relayScope else selectedScopes - relayScope
                    },
                    selectedUris = selectedUris,
                    onPickFiles = {
                        pickShareId = null
                        picker.launch(arrayOf("*/*"))
                    },
                    onPickFolder = {
                        pickShareId = null
                        folderPicker.launch(null)
                    },
                    onCancel = resetCreateForm,
                    busy = busy,
                    error = message,
                    onCreate = {
                        if (RelayScope.USER_SELECTED in selectedScopes && selectedUris.isEmpty()) {
                            message = context.getString(R.string.share_files_pick_files_required)
                        } else {
                            scope.launch {
                                busy = true
                                message = null
                                VfsRelayRuntime
                                    .createShare(context, label, selectedScopes, selectedUris)
                                    .onSuccess { created ->
                                        resetCreateForm()
                                        busy = false
                                        openPairing(created.shareId)
                                    }
                                    .onFailure {
                                        message = it.message
                                        busy = false
                                    }
                            }
                        }
                    },
                )
            }
        }
    }

    pairingShareId?.let { shareId ->
        val pairingShare = shares.firstOrNull { it.shareId == shareId }
        PairingDialog(
            pairing = VfsRelayRuntime.pairingUi(shareId),
            paired = pairingShare?.status == "paired",
            pairedBefore = pairingShare?.pairedAt != null,
            now = tick,
            loading = pairingLoading,
            error = pairingError,
            refilling = refilling,
            onCopy = { command ->
                copyToClipboard(context, command)
                scope.launch {
                    delay(60_000L)
                    clearClipboardIfMatches(context, command)
                }
            },
            onRefill = {
                scope.launch {
                    refilling = true
                    pairingError = null
                    VfsRelayRuntime.refillPairing(context, shareId)
                        .onSuccess { tick = System.currentTimeMillis() }
                        .onFailure { pairingError = it.message }
                    refilling = false
                }
            },
            onDismiss = {
                pairingShareId = null
                pairingLoading = false
            },
        )
    }

    revokeShareId?.let { shareId ->
        AlertDialog(
            onDismissRequest = { revokeShareId = null },
            title = { Text(stringResource(R.string.share_files_revoke_title)) },
            text = { Text(stringResource(R.string.share_files_revoke_help)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        revokeShareId = null
                        scope.launch {
                            busy = true
                            VfsRelayRuntime.revokeShare(context, shareId)
                            if (pairingShareId == shareId) pairingShareId = null
                            busy = false
                        }
                    },
                ) {
                    Text(stringResource(R.string.share_files_revoke))
                }
            },
            dismissButton = {
                TextButton(onClick = { revokeShareId = null }) {
                    Text(stringResource(R.string.share_files_cancel))
                }
            },
        )
    }

    filesShareId?.let { shareId ->
        val share = shares.firstOrNull { it.shareId == shareId && it.status != "revoked" }
        if (share != null) {
            val filesSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = { if (!busy) filesShareId = null },
                sheetState = filesSheetState,
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Column(
                    modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.share_files_manage),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    Text(
                        text = stringResource(R.string.share_files_manage_help),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (RelayScope.USER_SELECTED.wire !in share.scopes) {
                        Text(
                            text = stringResource(R.string.share_files_manage_new_scope),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (share.selectedUris.isEmpty()) {
                        Text(
                            text = stringResource(R.string.share_files_manage_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    share.selectedUris.forEach { uri ->
                        Row(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Text(
                                text = selectedFileLabel(context, uri),
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        message = null
                                        VfsRelayRuntime
                                            .setSelectedUris(
                                                context,
                                                shareId,
                                                share.selectedUris.filter { it != uri },
                                            )
                                            .onFailure { message = it.message }
                                        busy = false
                                    }
                                },
                                enabled = !busy,
                                modifier = Modifier.heightIn(min = 48.dp),
                                colors =
                                ButtonDefaults.textButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                            ) {
                                Text(
                                    text = stringResource(R.string.share_files_remove_file),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Button(
                            onClick = {
                                pickShareId = shareId
                                picker.launch(arrayOf("*/*"))
                            },
                            enabled = !busy,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.share_files_add_files),
                                maxLines = 1,
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                pickShareId = shareId
                                folderPicker.launch(null)
                            },
                            enabled = !busy,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.share_files_add_folder),
                                maxLines = 1,
                            )
                        }
                    }
                    message?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

private fun selectedFileLabel(
    context: Context,
    uri: String,
): String {
    val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return uri
    val isTree = runCatching { DocumentsContract.isTreeUri(parsed) }.getOrDefault(false)
    val queryUri =
        if (isTree) {
            runCatching {
                val id = DocumentsContract.getTreeDocumentId(parsed)
                DocumentsContract.buildDocumentUriUsingTree(parsed, id)
            }.getOrNull() ?: parsed
        } else {
            parsed
        }
    val column =
        if (isTree) DocumentsContract.Document.COLUMN_DISPLAY_NAME else OpenableColumns.DISPLAY_NAME
    val name =
        runCatching {
            context.contentResolver
                .query(queryUri, arrayOf(column), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
    return name?.takeIf { it.isNotBlank() } ?: parsed.lastPathSegment ?: uri
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShareCard(
    share: VfsRelayShareView,
    relayName: String,
    now: Long,
    onPairing: () -> Unit,
    onStop: () -> Unit,
    onRevoke: () -> Unit,
    onFiles: () -> Unit,
    enabled: Boolean,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = share.label.ifBlank { share.shareId.take(8) },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        PairingStatusText(share = share, now = now)
                    }
                    Text(
                        text = stringResource(R.string.vfs_share_relay, relayName.ifBlank { "—" }),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (share.scopes.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            share.scopes.forEach { wire ->
                                ScopeChip(wire = wire)
                            }
                        }
                    }
                    share.lastUsedAt?.let { lastUsed ->
                        Text(
                            text = stringResource(
                                R.string.share_files_last_read,
                                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(lastUsed)),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    share.error?.let { error ->
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
            if (share.status != "revoked") {
                TextButton(
                    onClick = onFiles,
                    enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 0.dp),
                ) {
                    Text(
                        text =
                            if (share.selectedUris.isEmpty()) {
                                stringResource(R.string.share_files_manage)
                            } else {
                                stringResource(
                                    R.string.share_files_manage_count,
                                    share.selectedUris.size,
                                )
                            },
                        maxLines = 1,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onPairing,
                        enabled = enabled,
                        contentPadding = PaddingValues(horizontal = 0.dp),
                    ) {
                        Text(stringResource(R.string.share_files_show_pairing))
                    }
                    TextButton(
                        onClick = onStop,
                        enabled = enabled && !share.stopped,
                        contentPadding = PaddingValues(horizontal = 0.dp),
                    ) {
                        Text(stringResource(R.string.share_files_stop))
                    }
                    TextButton(
                        onClick = onRevoke,
                        enabled = enabled,
                        contentPadding = PaddingValues(horizontal = 0.dp),
                        colors =
                        ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Text(stringResource(R.string.share_files_revoke))
                    }
                }
            }
        }
    }
}

@Composable
private fun PairingStatusText(
    share: VfsRelayShareView,
    now: Long,
) {
    val remaining = share.pairExpiresAt?.let { (it - now).coerceAtLeast(0) }
    val countdown =
        remaining?.let { String.format(Locale.US, "%d:%02d", it / 60_000, (it / 1_000) % 60) }
    val text =
        when {
            share.pairedAt != null && share.status == "active" ->
                if (countdown == null) {
                    stringResource(R.string.share_files_status_paired)
                } else {
                    stringResource(R.string.share_files_pairing_paired_active, countdown.orEmpty())
                }

            share.pairedAt != null && share.status == "expired" ->
                stringResource(R.string.share_files_pairing_paired_expired)

            else ->
                when (share.status) {
                    "active" ->
                        if (remaining == null) {
                            stringResource(R.string.share_files_status_active)
                        } else if (remaining > 0) {
                            stringResource(R.string.share_files_pairing_expires, countdown.orEmpty())
                        } else {
                            stringResource(R.string.share_files_status_expired)
                        }

                    "waiting" -> stringResource(R.string.share_files_status_waiting)
                    "paired" -> stringResource(R.string.share_files_status_paired)
                    "paused" -> stringResource(R.string.share_files_status_paused)
                    "stopped" -> stringResource(R.string.share_files_status_stopped)
                    "expired" -> stringResource(R.string.share_files_status_expired)
                    "pending" -> stringResource(R.string.share_files_status_pending)
                    "failed" -> stringResource(R.string.share_files_status_failed)
                    "offline" -> stringResource(R.string.share_files_status_offline)
                    "revoked" -> stringResource(R.string.share_files_status_revoked)
                    else -> shareStatusLabel(share.status)
                }
        }
    val color =
        when {
            share.pairedAt != null && share.status == "active" -> MaterialTheme.colorScheme.primary
            share.pairedAt != null && share.status == "expired" -> MaterialTheme.colorScheme.onSurfaceVariant
            share.status == "active" -> MaterialTheme.colorScheme.primary
            share.status in setOf("expired", "failed", "revoked") -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun ScopeChip(wire: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = scopeLabel(wire),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CreateShareForm(
    label: String,
    onLabel: (String) -> Unit,
    onRandomName: () -> Unit,
    preset: SharePreset,
    onPreset: (SharePreset) -> Unit,
    selectedScopes: Set<RelayScope>,
    onToggleScope: (RelayScope, Boolean) -> Unit,
    selectedUris: List<String>,
    onPickFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onCancel: () -> Unit,
    busy: Boolean,
    error: String?,
    onCreate: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = label,
            onValueChange = { onLabel(it.take(64)) },
            label = { Text(stringResource(R.string.share_files_label)) },
            supportingText = {
                Text(
                    text = stringResource(R.string.share_files_name_help),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            singleLine = true,
            trailingIcon = {
                IconButton(onClick = onRandomName, enabled = !busy) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = stringResource(R.string.share_files_random_name),
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        val presets = SharePreset.entries
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            presets.forEachIndexed { index, item ->
                SegmentedButton(
                    selected = preset == item,
                    onClick = { onPreset(item) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = presets.size),
                    modifier = Modifier.weight(1f),
                    icon = {},
                    contentPadding = PaddingValues(horizontal = 4.dp),
                    label = {
                        Text(
                            text =
                                stringResource(
                                    when (item) {
                                        SharePreset.RECOMMENDED -> R.string.share_files_preset_recommended
                                        SharePreset.EVERYTHING -> R.string.share_files_preset_everything
                                        SharePreset.CUSTOMIZE -> R.string.share_files_preset_customize
                                    },
                                ),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }
        }
        Text(
            text =
                stringResource(
                    when (preset) {
                        SharePreset.RECOMMENDED -> R.string.share_files_preset_recommended_help
                        SharePreset.EVERYTHING -> R.string.share_files_preset_everything_help
                        SharePreset.CUSTOMIZE -> R.string.share_files_customize_help
                    },
                ),
            style = MaterialTheme.typography.bodySmall,
            color =
                if (preset == SharePreset.EVERYTHING) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
        )
        Text(
            text = stringResource(R.string.share_files_scope_heading),
            style = MaterialTheme.typography.titleSmall,
        )
        val scopes = RelayScope.fixed + RelayScope.USER_SELECTED
        scopes.forEach { relayScope ->
            val checked = relayScope in selectedScopes
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = { onToggleScope(relayScope, it) },
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(scopeLabel(relayScope.wire), style = MaterialTheme.typography.bodyMedium)
                    val warning =
                        when (relayScope.warning) {
                            io.nekohasekai.sfa.vfs.relay.RelayWarning.AMBER ->
                                R.string.share_files_warning_amber_short
                            io.nekohasekai.sfa.vfs.relay.RelayWarning.RED ->
                                R.string.share_files_warning_red_short
                            io.nekohasekai.sfa.vfs.relay.RelayWarning.PICKER ->
                                R.string.share_files_warning_picker_short
                        }
                    Text(
                        text = stringResource(warning),
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            if (relayScope.warning == io.nekohasekai.sfa.vfs.relay.RelayWarning.AMBER) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                    )
                }
            }
        }
        if (RelayScope.USER_SELECTED in selectedScopes) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = onPickFiles) {
                        Text(stringResource(R.string.share_files_pick_files))
                    }
                    OutlinedButton(onClick = onPickFolder) {
                        Text(stringResource(R.string.share_files_pick_folder))
                    }
                }
                Text(
                    text = pluralStringResource(R.plurals.share_files_selected_count, selectedUris.size, selectedUris.size),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (selectedScopes.isEmpty()) {
            Text(
                text = stringResource(R.string.share_files_scope_required),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        error?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onCreate,
                enabled = !busy && label.isNotBlank() && selectedScopes.isNotEmpty(),
            ) {
                Text(stringResource(R.string.share_files_create))
            }
            TextButton(onClick = onCancel, enabled = !busy) {
                Text(stringResource(R.string.share_files_cancel))
            }
        }
    }
}

@Composable
private fun PairingDialog(
    pairing: VfsPairingUi?,
    paired: Boolean,
    pairedBefore: Boolean,
    now: Long,
    loading: Boolean,
    error: String?,
    refilling: Boolean,
    onCopy: (String) -> Unit,
    onRefill: () -> Unit,
    onDismiss: () -> Unit,
) {
    var copied by remember(pairing?.code) { mutableStateOf(false) }
    val remaining = pairing?.let { (it.expiresAt - now).coerceAtLeast(0) }
    val countdown =
        remaining?.let { String.format(Locale.US, "%d:%02d", it / 60_000, (it / 1_000) % 60) }
    val statusText =
        when {
            loading -> stringResource(R.string.share_files_pairing_preparing)
            paired -> stringResource(R.string.share_files_status_paired)
            pairedBefore && countdown != null && remaining > 0 ->
                stringResource(R.string.share_files_pairing_paired_active, countdown.orEmpty())
            pairedBefore && (pairing == null || remaining == 0L) ->
                stringResource(R.string.share_files_pairing_paired_expired)
            pairing == null -> stringResource(R.string.share_files_status_expired)
            remaining != null && remaining > 0 ->
                stringResource(R.string.share_files_pairing_expires, countdown.orEmpty())
            else -> stringResource(R.string.share_files_status_expired)
        }
    val statusColor =
        when {
            loading -> MaterialTheme.colorScheme.onSurfaceVariant
            paired -> MaterialTheme.colorScheme.primary
            pairing == null || remaining == 0L -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.primary
        }
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = stringResource(R.string.share_files_pairing_title),
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelMedium,
                        color = statusColor,
                        maxLines = 1,
                    )
                }
                when {
                    loading -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Text(
                                text = stringResource(R.string.share_files_pairing_preparing),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    paired -> {
                        Text(
                            text = stringResource(R.string.share_files_pairing_paired),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    pairedBefore && (pairing == null || remaining == 0L) -> {
                        Text(
                            text = stringResource(R.string.share_files_pairing_paired_expired_help),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    pairing == null -> {
                        Text(
                            text = stringResource(R.string.share_files_pairing_expired),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    else -> {
                        val pairingLine =
                            stringResource(
                                R.string.share_files_pairing_line,
                                pairing.linkId,
                                pairing.code,
                            )
                        SelectionContainer {
                            Text(
                                text = pairingLine,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        if (pairedBefore) {
                            Text(
                                text = stringResource(R.string.share_files_pairing_keeps_access),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = {
                                    onCopy(pairingLine)
                                    copied = true
                                },
                                modifier = Modifier.weight(1f),
                                contentPadding = PaddingValues(horizontal = 12.dp),
                            ) {
                                Text(
                                    text =
                                        stringResource(
                                            if (copied) R.string.share_files_copied else R.string.share_files_copy_pairing,
                                        ),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            OutlinedButton(
                                onClick = onRefill,
                                enabled = !refilling,
                                contentPadding = PaddingValues(horizontal = 12.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.share_files_refill),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                    }
                }
                error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

private fun copyToClipboard(
    context: Context,
    text: String,
) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("vfsc pair", text))
}

private fun clearClipboardIfMatches(
    context: Context,
    text: String,
) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val current = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
    if (current == text) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                clipboard.clearPrimaryClip()
            } else {
                clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }
}

@Composable
private fun shareStatusLabel(status: String): String =
    stringResource(
        when (status) {
            "waiting" -> R.string.share_files_status_waiting
            "active" -> R.string.share_files_status_active
            "paired" -> R.string.share_files_status_paired
            "paused" -> R.string.share_files_status_paused
            "stopped" -> R.string.share_files_status_stopped
            "expired" -> R.string.share_files_status_expired
            "pending" -> R.string.share_files_status_pending
            "failed" -> R.string.share_files_status_failed
            "revoked" -> R.string.share_files_status_revoked
            "offline" -> R.string.share_files_status_offline
            else -> R.string.share_files_status_pending
        },
    )

@Composable
private fun scopeLabel(wire: String): String =
    stringResource(
        when (wire) {
            "app.data.activity" -> R.string.share_files_scope_activity
            "app.data.proxy_groups" -> R.string.share_files_scope_proxy_groups
            "app.data.logs" -> R.string.share_files_scope_logs
            "app.data.telemetry" -> R.string.share_files_scope_telemetry
            "app.data.diagnostics" -> R.string.share_files_scope_diagnostics
            "app.files" -> R.string.share_files_scope_app_files
            "app.workspace" -> R.string.share_files_scope_workspace
            "user.selected" -> R.string.share_files_scope_selected
            else -> R.string.share_files_scope_diagnostics
        },
    )

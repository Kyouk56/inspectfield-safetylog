package com.safetylog.app.ui.settings

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.safetylog.app.data.auth.CompanyOAuthConfig
import com.safetylog.app.data.auth.SecureTokenStorage
import com.safetylog.app.data.sync.TeamSyncEngine
import com.safetylog.app.ui.dashboard.DashboardUiState
import com.safetylog.app.ui.dashboard.DashboardViewModel
import com.safetylog.app.ui.theme.*
import com.safetylog.app.util.CrashLogVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SettingsTeamSyncCard(
    uiState: DashboardUiState,
    dashboardViewModel: DashboardViewModel,
    teamSyncEngine: TeamSyncEngine,
    oauthDraft: CompanyOAuthConfig,
    onSaveOAuthConfig: (CompanyOAuthConfig) -> Boolean,
    cloudDriveUriInput: String,
    cloudDriveNameInput: String,
    cloudDriveAutoInput: Boolean,
    onCloudDriveAutoChange: (Boolean) -> Unit,
    isBackingUpDrive: Boolean,
    onIsBackingUpDriveChange: (Boolean) -> Unit,
    webhookUrlInput: String,
    onWebhookUrlChange: (String) -> Unit,
    webhookSecretInput: String,
    onWebhookSecretChange: (String) -> Unit,
    webhookAutoInput: Boolean,
    onWebhookAutoChange: (Boolean) -> Unit,
    isTestingWebhook: Boolean,
    onIsTestingWebhookChange: (Boolean) -> Unit,
    onLaunchDocumentTree: () -> Unit,
    packagePassphrase: String,
    onPackagePassphraseChange: (String) -> Unit,
    onImportPackage: () -> Unit,
    onShowEndpointDialog: () -> Unit,
    onShowPaywall: () -> Unit,
    syncStatusKey: Int = 0,
    onSyncStatusChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    // SharedPreferences reads are resolved on IO instead of during composition. Keyed on a
    // caller-owned refresh counter so saved endpoint/token and completed syncs refresh here.
    val customRestEndpoint by produceState(initialValue = "", key1 = teamSyncEngine, key2 = syncStatusKey) {
        value = withContext(Dispatchers.IO) { teamSyncEngine.getCustomRestEndpoint() }
    }
    val lastSyncDate by produceState(initialValue = "Never", key1 = teamSyncEngine, key2 = syncStatusKey) {
        value = withContext(Dispatchers.IO) { teamSyncEngine.getLastSyncDateFormatted() }
    }
    val hasSyncToken by produceState(initialValue = false, key1 = teamSyncEngine, key2 = syncStatusKey) {
        value = withContext(Dispatchers.IO) { teamSyncEngine.hasEnterpriseSyncToken() }
    }
    // Write-only draft: the stored token is never displayed, only whether one is stored.
    var syncTokenInput by remember { mutableStateOf("") }
    var isSavingSyncToken by remember { mutableStateOf(false) }

    // 5. Team Synchronization & Cloud Interop
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(2.dp, RoundedCornerShape(16.dp)),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(TechBlueContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.CloudSync,
                            contentDescription = null,
                            tint = TechBlue,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "Enterprise Team Sync",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Cross-account sharing & encrypted team packages",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (uiState.canShareBetweenAccounts)
                        Color(0xFF10B981).copy(alpha = 0.15f)
                    else
                        SafetyOrange.copy(alpha = 0.15f)
                ) {
                    Text(
                        text = if (uiState.canShareBetweenAccounts) "UNLOCKED" else "LOCKED (PRO)",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = if (uiState.canShareBetweenAccounts) Color(0xFF10B981) else SafetyOrange,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            if (!uiState.canShareBetweenAccounts) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Lock, contentDescription = null, tint = SafetyOrange, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Cross-account sync is locked to Free use. Individual Pro ($0.99/mo) or Enterprise ($0.50/seat/mo) subscription required.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 11.sp
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "Sync REST Endpoint:",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = customRestEndpoint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                TextButton(onClick = {
                    if (!uiState.canShareBetweenAccounts) {
                        onShowPaywall()
                    } else if (!uiState.userRole.canManageSettings) {
                        Toast.makeText(
                            context,
                            "Permission Denied: Only Admins and Managers can edit the sync endpoint",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        onShowEndpointDialog()
                    }
                }) {
                    Text(
                        text = when {
                            !uiState.canShareBetweenAccounts -> "Unlock"
                            !uiState.userRole.canManageSettings -> "Restricted"
                            else -> "Edit"
                        },
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Dedicated Enterprise REST sync token (write-only; stored encrypted on-device).
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = syncTokenInput,
                    onValueChange = { syncTokenInput = it },
                    label = { Text("Enterprise Sync Token (write-only)") },
                    placeholder = {
                        Text(if (hasSyncToken) "Token stored on this device — enter a new token to replace" else "Not set")
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    enabled = uiState.canShareBetweenAccounts && uiState.userRole.canManageSettings && !isSavingSyncToken
                )
                Text(
                    text = if (hasSyncToken) {
                        "A sync token is stored for Enterprise REST sync. The stored value is never shown."
                    } else {
                        "Used to authenticate Enterprise REST sync requests (sent as Bearer + HMAC signature)."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (!uiState.canShareBetweenAccounts) {
                                onShowPaywall()
                                return@Button
                            }
                            if (!uiState.userRole.canManageSettings) {
                                Toast.makeText(
                                    context,
                                    "Permission Denied: Only Admins and Managers can edit the sync token",
                                    Toast.LENGTH_SHORT
                                ).show()
                                return@Button
                            }
                            val token = syncTokenInput.trim()
                            if (token.isEmpty()) {
                                Toast.makeText(context, "Enter a sync token first", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            if (isSavingSyncToken) return@Button
                            isSavingSyncToken = true
                            coroutineScope.launch {
                                var saved = false
                                try {
                                    withContext(Dispatchers.IO) { teamSyncEngine.setEnterpriseSyncToken(token) }
                                    saved = true
                                } catch (_: Exception) {
                                    // Reported below; the previous token (if any) is unchanged.
                                }
                                isSavingSyncToken = false
                                if (saved) {
                                    syncTokenInput = ""
                                    onSyncStatusChanged()
                                    Toast.makeText(context, "Enterprise sync token saved", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, "Could not save the sync token", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        enabled = !isSavingSyncToken,
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = if (isSavingSyncToken) "Saving..." else "Save Token",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (hasSyncToken) {
                        OutlinedButton(
                            onClick = {
                                if (!uiState.userRole.canManageSettings) {
                                    Toast.makeText(
                                        context,
                                        "Permission Denied: Only Admins and Managers can edit the sync token",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    return@OutlinedButton
                                }
                                if (isSavingSyncToken) return@OutlinedButton
                                isSavingSyncToken = true
                                coroutineScope.launch {
                                    var cleared = false
                                    try {
                                        withContext(Dispatchers.IO) { teamSyncEngine.setEnterpriseSyncToken(null) }
                                        cleared = true
                                    } catch (_: Exception) {
                                        // Reported below.
                                    }
                                    isSavingSyncToken = false
                                    if (cleared) {
                                        onSyncStatusChanged()
                                        Toast.makeText(context, "Enterprise sync token removed", Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, "Could not remove the sync token", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            enabled = !isSavingSyncToken,
                            modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusDeficient),
                            border = BorderStroke(1.dp, StatusDeficient.copy(alpha = 0.5f))
                        ) {
                            Text(
                                text = "Remove Token",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // 5A. Zero-Cost Company Cloud Drive Sync (Google Drive / OneDrive)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CloudQueue, contentDescription = null, tint = TechBlue, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Company Cloud Drive Sync ($0 Server Cost)",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = "Save encrypted compliance backups directly into your company's Google Drive or OneDrive folder via Storage Access Framework.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp
                )

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(
                                imageVector = if (cloudDriveNameInput.isNotBlank()) Icons.Default.CheckCircle else Icons.Default.FolderOpen,
                                contentDescription = null,
                                tint = if (cloudDriveNameInput.isNotBlank()) Color(0xFF10B981) else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (cloudDriveNameInput.isNotBlank()) "Folder: $cloudDriveNameInput" else "No folder linked (local storage only)",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (cloudDriveNameInput.isNotBlank()) FontWeight.Bold else FontWeight.Normal,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TextButton(
                            onClick = {
                                if (!uiState.canShareBetweenAccounts) {
                                    // Locked tiers open the paywall instead of a dead disabled button.
                                    onShowPaywall()
                                    return@TextButton
                                }
                                if (!uiState.userRole.canManageSettings) {
                                    Toast.makeText(
                                        context,
                                        "Permission Denied: Only Admins and Managers can link a Cloud Drive folder",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    return@TextButton
                                }
                                onLaunchDocumentTree()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = if (cloudDriveNameInput.isNotBlank()) "Change" else "Link Folder",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (!uiState.canShareBetweenAccounts) {
                                onShowPaywall()
                                return@Button
                            }
                            if (!uiState.userRole.canManageSettings) {
                                Toast.makeText(
                                    context,
                                    "Permission Denied: Only Admins and Managers can run a cloud backup",
                                    Toast.LENGTH_SHORT
                                ).show()
                                return@Button
                            }
                            if (cloudDriveUriInput.isBlank()) {
                                onLaunchDocumentTree()
                                return@Button
                            }
                            onIsBackingUpDriveChange(true)
                            coroutineScope.launch {
                                val res = teamSyncEngine.backupToCloudDriveFolder(cloudDriveUriInput)
                                onIsBackingUpDriveChange(false)
                                onSyncStatusChanged()
                                res.onSuccess { msg ->
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }.onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Backup failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TechBlue),
                        enabled = !isBackingUpDrive
                    ) {
                        Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isBackingUpDrive) "Backing up..." else "Backup to Drive Now",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = "Auto-Backup on Every Inspection",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Automatically writes encrypted .safetylog.enc to linked folder",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Switch(
                        checked = cloudDriveAutoInput,
                        onCheckedChange = { checked ->
                            if (!uiState.canShareBetweenAccounts) {
                                onShowPaywall()
                                return@Switch
                            }
                            if (!uiState.userRole.canManageSettings) {
                                Toast.makeText(context, "Permission Denied: Only Admins and Managers can configure auto-backup", Toast.LENGTH_SHORT).show()
                                return@Switch
                            }
                            if (checked && cloudDriveUriInput.isBlank()) {
                                Toast.makeText(context, "Please link a Cloud Drive folder first", Toast.LENGTH_SHORT).show()
                                onLaunchDocumentTree()
                                return@Switch
                            }
                            val updated = oauthDraft.copy(cloudDriveAutoBackup = checked)
                            if (onSaveOAuthConfig(updated)) {
                                onCloudDriveAutoChange(checked)
                            } else {
                                Toast.makeText(
                                    context,
                                    "Could not save auto-backup: sign in and reconnect, or ask an Admin for access.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        // Locked tiers stay tappable so the paywall branch above is reachable.
                        enabled = !uiState.canShareBetweenAccounts || uiState.userRole.canManageSettings
                    )
                }
            }

            // 5B. Corporate Webhook Streaming
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Hub, contentDescription = null, tint = Color(0xFF6366F1), modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Corporate Webhook Streaming",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = "Stream real-time inspection events and defect logs directly into your company's internal REST endpoint.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp
                )

                OutlinedTextField(
                    value = webhookUrlInput,
                    onValueChange = onWebhookUrlChange,
                    label = { Text("Webhook Endpoint URL") },
                    placeholder = { Text("https://api.yourcompany.com/v1/inspections") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    enabled = uiState.canShareBetweenAccounts && uiState.userRole.canManageSettings
                )

                OutlinedTextField(
                    value = webhookSecretInput,
                    onValueChange = onWebhookSecretChange,
                    label = { Text("Authorization Token / Secret (Optional)") },
                    placeholder = { Text("Bearer token or HMAC secret") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    // Never render a bearer/HMAC secret in plain text.
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    enabled = uiState.canShareBetweenAccounts && uiState.userRole.canManageSettings
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (!uiState.canShareBetweenAccounts) {
                                onShowPaywall()
                                return@Button
                            }
                            if (!uiState.userRole.canManageSettings) {
                                Toast.makeText(
                                    context,
                                    "Permission Denied: Only Admins and Managers can test the webhook",
                                    Toast.LENGTH_SHORT
                                ).show()
                                return@Button
                            }
                            if (webhookUrlInput.isBlank()) {
                                Toast.makeText(context, "Enter a valid Webhook URL first", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            onIsTestingWebhookChange(true)
                            coroutineScope.launch {
                                val res = teamSyncEngine.testWebhookEndpoint(webhookUrlInput, webhookSecretInput)
                                onIsTestingWebhookChange(false)
                                res.onSuccess { msg ->
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }.onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Webhook test failed", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        modifier = Modifier.weight(1.2f).heightIn(min = 40.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6366F1)),
                        enabled = !isTestingWebhook
                    ) {
                        Icon(Icons.Default.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isTestingWebhook) "Testing..." else "Test Webhook Ping",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            if (!uiState.canShareBetweenAccounts) {
                                onShowPaywall()
                                return@OutlinedButton
                            }
                            if (!uiState.userRole.canManageSettings) {
                                Toast.makeText(context, "Permission Denied: Only Admins and Managers can edit webhook settings", Toast.LENGTH_SHORT).show()
                                return@OutlinedButton
                            }
                            val updated = oauthDraft.copy(
                                webhookUrl = webhookUrlInput,
                                webhookSecret = webhookSecretInput,
                                webhookAutoDispatch = webhookAutoInput
                            )
                            if (onSaveOAuthConfig(updated)) {
                                Toast.makeText(context, "Webhook configuration saved!", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(
                                    context,
                                    "Could not save webhook settings: sign in and reconnect, or ask an Admin for access.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        enabled = uiState.canShareBetweenAccounts && uiState.userRole.canManageSettings,
                        modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Save Webhook",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = "Auto-Dispatch to Webhook on Inspection",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Dispatches JSON payload with item checks to endpoint",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Switch(
                        checked = webhookAutoInput,
                        onCheckedChange = { checked ->
                            if (!uiState.canShareBetweenAccounts) {
                                onShowPaywall()
                                return@Switch
                            }
                            if (!uiState.userRole.canManageSettings) {
                                Toast.makeText(context, "Permission Denied: Only Admins and Managers can edit webhook settings", Toast.LENGTH_SHORT).show()
                                return@Switch
                            }
                            if (checked && webhookUrlInput.isBlank()) {
                                Toast.makeText(context, "Enter a Webhook URL before enabling auto-dispatch", Toast.LENGTH_SHORT).show()
                                return@Switch
                            }
                            val updated = oauthDraft.copy(webhookAutoDispatch = checked)
                            if (onSaveOAuthConfig(updated)) {
                                onWebhookAutoChange(checked)
                            } else {
                                Toast.makeText(
                                    context,
                                    "Could not save webhook settings: sign in and reconnect, or ask an Admin for access.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        // Locked tiers stay tappable so the paywall branch above is reachable.
                        enabled = !uiState.canShareBetweenAccounts || uiState.userRole.canManageSettings
                    )
                }
            }

            // 5C. Encrypted Air-Gapped Package Export
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Text(
                text = "Last Synchronized: $lastSyncDate",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            OutlinedButton(
                onClick = {
                    if (!uiState.canShareBetweenAccounts) {
                        onShowPaywall()
                        return@OutlinedButton
                    }
                    if (!uiState.userRole.canManageSettings) {
                        Toast.makeText(
                            context,
                            "Permission Denied: Only Admins and Managers can export the team package",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@OutlinedButton
                    }
                    coroutineScope.launch {
                        val result = teamSyncEngine.exportEncryptedTeamPackage(packagePassphrase.ifBlank { null })
                        onSyncStatusChanged()
                        result.onSuccess { file ->
                            Toast.makeText(context, "Encrypted team package exported: ${file.name}", Toast.LENGTH_LONG).show()
                        }.onFailure { err ->
                            Toast.makeText(context, "Export error: ${err.message ?: "Failed"}", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp),
                shape = RoundedCornerShape(10.dp)
            ) {
                val canExportPackage = TeamSyncAccessPolicy.canManageTeamSync(
                    uiState.userRole,
                    uiState.canShareBetweenAccounts
                )
                Icon(
                    imageVector = if (canExportPackage) Icons.Default.Share else Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = when {
                        !uiState.canShareBetweenAccounts -> "Unlock Team Export (Pro / Enterprise)"
                        !uiState.userRole.canManageSettings -> "Export Team Package (Admin / Manager only)"
                        else -> "Export Encrypted Team Package (.safetylog.enc)"
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // A passphrase makes the package portable across devices (D-06). Without one,
            // the legacy Keystore-bound format only works on the exporting device.
            OutlinedTextField(
                value = packagePassphrase,
                onValueChange = onPackagePassphraseChange,
                label = { Text("Package passphrase (required for cross-device import)") },
                singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp)
            )
            OutlinedButton(
                onClick = {
                    // Mirror the Export entitlement gate: stay fail-closed and surface the paywall.
                    if (!uiState.canShareBetweenAccounts) {
                        onShowPaywall()
                        return@OutlinedButton
                    }
                    if (!uiState.userRole.canManageSettings) {
                        Toast.makeText(
                            context,
                            "Permission Denied: Only Admins and Managers can import a team package",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@OutlinedButton
                    }
                    onImportPackage()
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                shape = RoundedCornerShape(10.dp)
            ) {
                val canManageSync = TeamSyncAccessPolicy.canManageTeamSync(
                    uiState.userRole,
                    uiState.canShareBetweenAccounts
                )
                Icon(
                    imageVector = if (canManageSync) Icons.Default.FileDownload else Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = when {
                        !uiState.canShareBetweenAccounts -> "Unlock Team Import (Pro / Enterprise)"
                        !uiState.userRole.canManageSettings -> "Import Team Package (Admin / Manager only)"
                        else -> "Import Encrypted Team Package"
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
internal fun SettingsCrashLogVaultCard(
    localCrashCount: Int,
    onLocalCrashCountChange: (Int) -> Unit,
    cloudTelemetryOptIn: Boolean,
    onCloudTelemetryOptInChange: (Boolean) -> Unit,
    secureStorage: SecureTokenStorage
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    // 6. Crash Log Vault & Local Diagnostics
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(2.dp, RoundedCornerShape(16.dp)),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.errorContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.BugReport,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "Crash & Incident Vault",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Local Keystore-encrypted crash logs",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Text(
                        text = "$localCrashCount / 50 LOGS",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "Cloud Crash Telemetry (Opt-In Preference)",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Preference only today: crash logs stay in the encrypted local vault on this device and no crash data is uploaded",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Switch(
                    checked = cloudTelemetryOptIn,
                    onCheckedChange = {
                        onCloudTelemetryOptInChange(it)
                        CrashLogVault.setCloudTelemetryEnabled(context, it)
                        Toast.makeText(
                            context,
                            if (it) "Cloud telemetry preference saved (nothing is uploaded)" else "Cloud telemetry preference off",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        coroutineScope.launch {
                            try {
                                val report = CrashLogVault.exportDiagnosticReportIO(context, secureStorage)
                                // Hand the encrypted file to the system share sheet via the
                                // app FileProvider (cache-path diagnostics in file_paths.xml).
                                val uri = androidx.core.content.FileProvider.getUriForFile(
                                    context,
                                    "${context.packageName}.fileprovider",
                                    report
                                )
                                val shareIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                    type = "application/octet-stream"
                                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(
                                    android.content.Intent.createChooser(
                                        shareIntent,
                                        "Export encrypted diagnostic report"
                                    )
                                )
                                Toast.makeText(
                                    context,
                                    "Encrypted diagnostic report ready to share (${report.length()} bytes)",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } catch (e: Exception) {
                                Toast.makeText(
                                    context,
                                    "Could not export diagnostic report",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = "Export Report",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = {
                        coroutineScope.launch {
                            val remaining = withContext(Dispatchers.IO) {
                                CrashLogVault.clearVault(context)
                                CrashLogVault.getCrashCount(context)
                            }
                            onLocalCrashCountChange(remaining)
                            Toast.makeText(context, "Incident vault cleared", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusDeficient),
                    border = BorderStroke(1.dp, StatusDeficient.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = "Clear Logs",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

package com.safetylog.app.ui.settings

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.data.auth.UserRole
import com.safetylog.app.ui.components.CHECKING_PLAY_SUBSCRIPTION_TOAST
import com.safetylog.app.ui.components.PAYWALL_MUTATION_BLOCKED_MESSAGE
import com.safetylog.app.ui.components.PaywallPolicy
import com.safetylog.app.ui.dashboard.DashboardUiState
import com.safetylog.app.ui.dashboard.DashboardViewModel
import com.safetylog.app.ui.theme.*
import com.safetylog.app.util.TestControls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Keystore vault status chip state, derived from the IO self-test result. */
internal enum class KeystoreVaultChip { ACTIVE, FAILED, UNTESTED }

internal fun keystoreVaultChip(diag: com.safetylog.app.data.auth.KeystoreDiagnostics?): KeystoreVaultChip = when {
    diag == null -> KeystoreVaultChip.UNTESTED
    diag.isFunctional -> KeystoreVaultChip.ACTIVE
    else -> KeystoreVaultChip.FAILED
}

/** Maps a thrown self-test to FAILED rather than a misleading "not tested". */
internal fun keystoreVaultChipFromResult(
    runSelfTest: () -> com.safetylog.app.data.auth.KeystoreDiagnostics?
): KeystoreVaultChip = try {
    keystoreVaultChip(runSelfTest())
} catch (_: Exception) {
    KeystoreVaultChip.FAILED
}

/** Short chip labels so large fonts cannot clip the card title beside the chip. */
internal fun keystoreChipLabel(chip: KeystoreVaultChip?): String = when (chip) {
    null -> "TESTING…"
    KeystoreVaultChip.ACTIVE -> "ACTIVE"
    KeystoreVaultChip.FAILED -> "FAILED"
    KeystoreVaultChip.UNTESTED -> "NOT TESTED"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsDeveloperSandboxCard(
    uiState: DashboardUiState,
    themeMode: AppThemeMode,
    dashboardViewModel: DashboardViewModel
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current

    // 3. Admin & Developer Sandbox — test controls only, never exposed in the public release.
    // This is a local simulation tool (mock inventory, role/tier overrides), not a
    // production admin feature, so it is gated by build type instead of by a role that
    // the app itself can grant.
    if (TestControls.isEnabled) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(3.dp, RoundedCornerShape(18.dp)),
            colors = CardDefaults.cardColors(
                containerColor = if (themeMode == AppThemeMode.DARK) Color(0xFF1E1B4B) else Color(0xFFEEF2FF)
            ),
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.5.dp, Color(0xFF6366F1))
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
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF6366F1)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeveloperMode,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "DEVELOPER SANDBOX",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color(0xFF6366F1),
                                    letterSpacing = 1.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Surface(
                                    color = Color(0xFF6366F1).copy(alpha = 0.2f),
                                    shape = RoundedCornerShape(4.dp)
                                ) {
                                    Text(
                                        text = if (uiState.userRole == UserRole.ACCOUNT_ADMIN) "ADMIN" else uiState.userRole.name,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF6366F1),
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            Text(
                                text = "Isolated testing mode • Mock assets strictly isolated here",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Switch(
                        checked = uiState.isAdminTestViewActive,
                        onCheckedChange = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            dashboardViewModel.toggleAdminTestView()
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = Color(0xFF6366F1)
                        )
                    )
                }

                AnimatedVisibility(visible = uiState.isAdminTestViewActive) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        HorizontalDivider(color = Color(0xFF6366F1).copy(alpha = 0.3f))

                        Text(
                            text = "Simulate Role Permissions:",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val isOwnerAuthorized = com.safetylog.app.data.auth.AuthorizationConfig.isAuthorizedOwner(uiState.authUser?.email)

                            UserRole.entries.forEach { role ->
                                val isSelected = uiState.userRole == role
                                val isRestrictedOwner = role == UserRole.OWNER && !isOwnerAuthorized

                                FilterChip(
                                    selected = isSelected,
                                    onClick = {
                                        if (isRestrictedOwner) {
                                            Toast.makeText(
                                                context,
                                                "Restricted: Owner authority is reserved exclusively for ${
                                                    com.safetylog.app.data.auth.AuthorizationConfig.AUTHORIZED_OWNER_EMAILS.joinToString(" and ")
                                                }",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        } else {
                                            dashboardViewModel.switchTestRole(role)
                                        }
                                    },
                                    label = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = role.title,
                                                fontSize = 11.sp,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                            )
                                            if (isRestrictedOwner) {
                                                Spacer(modifier = Modifier.width(4.dp))
                                                Icon(
                                                    imageVector = Icons.Default.Lock,
                                                    contentDescription = "Restricted",
                                                    modifier = Modifier.size(11.dp),
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = Color(role.badgeColorHex),
                                        selectedLabelColor = Color.White
                                    )
                                )
                            }
                        }

                        Text(
                            text = "Simulate Subscription Plan:",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            SubscriptionTier.entries.forEach { tier ->
                                val isSelected = uiState.subscriptionTier == tier
                                val label = when (tier) {
                                    SubscriptionTier.FREE -> "Free"
                                    SubscriptionTier.AD_FREE -> "Ad-Free $2.99"
                                    SubscriptionTier.INDIVIDUAL_PRO -> "Indiv Share $0.99"
                                    SubscriptionTier.ENTERPRISE -> "Enterprise $0.50/seat"
                                }
                                FilterChip(
                                    selected = isSelected,
                                    onClick = { dashboardViewModel.setSubscriptionTier(tier) },
                                    label = {
                                        Text(
                                            text = label,
                                            fontSize = 11.sp,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                        )
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = SafetyOrange,
                                        selectedLabelColor = Color.White
                                    )
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    dashboardViewModel.loadTestSandboxAssets()
                                    Toast.makeText(context, "Loaded test sandbox inventory", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1.2f).heightIn(min = 40.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF4F46E5)),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Load Sandbox Data", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }

                            OutlinedButton(
                                onClick = {
                                    dashboardViewModel.purgeAllEquipmentForCleanTesting()
                                    Toast.makeText(context, "Purged test data. Vault is clean.", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusDeficient),
                                border = BorderStroke(1.dp, StatusDeficient.copy(alpha = 0.5f)),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Icon(Icons.Default.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Purge All", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Release-visible role preview for accounts whose authoritative role is above USER
 * (Owner / Account Admin / Manager): lets them temporarily impersonate any lower-privilege
 * role without changing the server-assigned role. Preview state is in-memory only and
 * resets on sign-out or app restart. Test builds show the full Developer Sandbox instead.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsRolePreviewCard(
    uiState: DashboardUiState,
    themeMode: AppThemeMode,
    dashboardViewModel: DashboardViewModel
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val authoritative = uiState.authoritativeRole
    val previewing = uiState.userRole != authoritative
    val previewableRoles = UserRole.entries.filter { it.ordinal >= authoritative.ordinal }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(2.dp, RoundedCornerShape(16.dp)),
        colors = CardDefaults.cardColors(
            containerColor = if (themeMode == AppThemeMode.DARK) Color(0xFF1E1B4B) else Color(0xFFEEF2FF)
        ),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Color(0xFF6366F1).copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF6366F1).copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.ManageAccounts,
                        contentDescription = null,
                        tint = Color(0xFF6366F1),
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Role Preview",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Assigned role: ${authoritative.title}. Preview any lower role without changing your real access.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                previewableRoles.forEach { role ->
                    val isSelected = uiState.userRole == role
                    FilterChip(
                        selected = isSelected,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            val applied = dashboardViewModel.switchTestRole(role)
                            if (applied) {
                                val message = if (role == authoritative) {
                                    "Restored role to ${authoritative.title}"
                                } else {
                                    "Previewing role as ${role.title}"
                                }
                                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                            }
                        },
                        label = {
                            Text(
                                text = if (role == authoritative) "${role.title} (Assigned)" else role.title,
                                fontSize = 11.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = Color(role.badgeColorHex),
                            selectedLabelColor = Color.White
                        )
                    )
                }
            }

            if (previewing) {
                Text(
                    text = "Previewing ${uiState.userRole.title}. Real role stays ${authoritative.title}; billing uses your real role, and team/server changes are restricted while previewing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = {
                    dashboardViewModel.resetRoleToDefault()
                    Toast.makeText(context, "Restored role to ${authoritative.title}", Toast.LENGTH_SHORT).show()
                }) {
                    Text("Restore ${authoritative.title}", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            } else {
                Text(
                    text = "Tap a lower role to preview the app as that role. Preview resets on sign-out or app restart.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
internal fun SettingsIdentityVaultCard(
    uiState: DashboardUiState,
    dashboardViewModel: DashboardViewModel,
    onNavigateToAuth: () -> Unit,
    onShowPrivacyPolicy: () -> Unit
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    // Real keystore self-test result so the status chip never claims "ACTIVE" when the
    // Keystore is unavailable or the self-test failed.
    val app = context.applicationContext as? com.safetylog.app.SafetyLogApp
    // null while the IO self-test is still running (transient "TESTING…" chip).
    val keystoreChip by produceState<KeystoreVaultChip?>(
        initialValue = null,
        key1 = app
    ) {
        value = withContext(Dispatchers.IO) {
            keystoreVaultChipFromResult { app?.authRepository?.runKeystoreDiagnostics() }
        }
    }

    // 3. Security, Hardware Keystore & Identity Protection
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
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF0D9488).copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Security,
                            contentDescription = null,
                            tint = Color(0xFF0D9488),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "Encrypted Security Vault",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Android Keystore-backed AES-256 session encryption",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                val currentChip = keystoreChip
                val vaultChipColor = when (currentChip) {
                    KeystoreVaultChip.ACTIVE -> Color(0xFF10B981)
                    KeystoreVaultChip.FAILED -> StatusDeficient
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = vaultChipColor.copy(alpha = 0.15f),
                    modifier = Modifier.widthIn(max = 140.dp)
                ) {
                    Text(
                        text = keystoreChipLabel(currentChip),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = vaultChipColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Text(
                text = "Session bearer keys are stored encrypted using Android Keystore-backed keys.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val authUser = uiState.authUser
            if (authUser != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(Color(authUser.provider.brandColorHex)),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = authUser.initials,
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = authUser.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = authUser.email,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = Color(authUser.provider.brandColorHex).copy(alpha = 0.15f)
                            ) {
                                Text(
                                    text = authUser.provider.displayName,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(authUser.provider.brandColorHex),
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onNavigateToAuth,
                        modifier = Modifier.weight(1.2f).heightIn(min = 44.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Slate900)
                    ) {
                        Icon(Icons.Default.VpnKey, contentDescription = null, modifier = Modifier.size(16.dp), tint = Color.White)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("OAuth Vault", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }

                    Button(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            dashboardViewModel.signOut()
                            Toast.makeText(context, "Signed out of session", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = StatusDeficient)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null, modifier = Modifier.size(16.dp), tint = Color.White)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Sign Out", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                }
            } else {
                Button(
                    onClick = onNavigateToAuth,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Slate900)
                ) {
                    Icon(Icons.Default.VpnKey, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color.White)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Sign In with Google / OAuth Vault", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color.White)
                }
            }

            OutlinedButton(
                onClick = onShowPrivacyPolicy,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Icon(Icons.Default.Policy, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Privacy Policy & Data Safety Disclosures", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsSubscriptionQuotasCard(
    uiState: DashboardUiState,
    dashboardViewModel: DashboardViewModel,
    onShowPaywall: () -> Unit,
    onShowCancelConfirmDialog: () -> Unit
) {
    val context = LocalContext.current

    // 7. Subscriptions, Quotas & Self-Service Licensing
    Card(
        modifier = Modifier.fillMaxWidth().shadow(2.dp, RoundedCornerShape(16.dp)),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier.size(38.dp).clip(CircleShape).background(Color(0xFFFEF3C7)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.WorkspacePremium, contentDescription = null, tint = SafetyAmber, modifier = Modifier.size(20.dp))
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "Subscription & Quotas",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = uiState.subscriptionTier.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Badge reflects the resolved effective tier (Pro/Enterprise were previously
                // mislabeled "ACTIVE AD-FREE" because isAdFree is true for all paid tiers).
                val isPaidTierActive = uiState.paymentStatus == PaymentStatus.ACTIVE && uiState.effectiveTier.isAdFree
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = when (uiState.paymentStatus) {
                        PaymentStatus.ACTIVE -> if (isPaidTierActive) Color(0xFF10B981).copy(alpha = 0.15f) else SafetyOrange.copy(alpha = 0.15f)
                        PaymentStatus.PAYMENT_FAILED -> StatusDeficient.copy(alpha = 0.15f)
                        PaymentStatus.CANCELLED -> SafetyAmber.copy(alpha = 0.15f)
                        PaymentStatus.GRACE_PERIOD -> SafetyAmber.copy(alpha = 0.15f)
                    }
                ) {
                    Text(
                        text = PaywallPolicy.subscriptionBadgeLabel(uiState.paymentStatus, uiState.effectiveTier),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = when (uiState.paymentStatus) {
                            PaymentStatus.ACTIVE -> if (isPaidTierActive) Color(0xFF10B981) else SafetyOrange
                            PaymentStatus.PAYMENT_FAILED -> StatusDeficient
                            PaymentStatus.CANCELLED -> SafetyAmber
                            PaymentStatus.GRACE_PERIOD -> SafetyAmber
                        },
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // Payment Alert Box if Past Due or Cancelled
            if (uiState.paymentStatus == PaymentStatus.PAYMENT_FAILED) {
                Surface(shape = RoundedCornerShape(10.dp), color = StatusDeficient.copy(alpha = 0.12f), border = BorderStroke(1.dp, StatusDeficient)) {
                    Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = StatusDeficient, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Payment past due! Recurring features locked to Free tier until payment is delivered.",
                            style = MaterialTheme.typography.bodySmall, color = StatusDeficient, fontWeight = FontWeight.Bold, fontSize = 11.sp
                        )
                    }
                }
            } else if (uiState.paymentStatus == PaymentStatus.CANCELLED) {
                Surface(shape = RoundedCornerShape(10.dp), color = SafetyAmber.copy(alpha = 0.12f), border = BorderStroke(1.dp, SafetyAmber)) {
                    Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Info, contentDescription = null, tint = SafetyAmber, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Subscription cancelled. Account is running on Free usage (unlimited inspections, 5 asset registrations/mo).",
                            style = MaterialTheme.typography.bodySmall, color = SafetyAmber, fontWeight = FontWeight.Bold, fontSize = 11.sp
                        )
                    }
                }
            }

            val usageText = if (uiState.isProUser) {
                "Monthly Asset Registrations: Unlimited (inspections always unlimited)"
            } else {
                "Monthly Asset Registrations: ${uiState.assetRegistrationsThisMonth} of ${uiState.freeLimit} used (inspections unlimited)"
            }
            Text(
                text = usageText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Self-Service Lifecycle Actions (Corporate lockdown applies only if Enterprise plan is active)
            val isCorporateMemberRestricted = PaywallPolicy.corporateBillingRestricted(
                uiState.subscriptionTier,
                uiState.effectiveTier,
                uiState.authoritativeRole
            )
            if (isCorporateMemberRestricted) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text("Corporate Billing Restricted", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                text = "As a ${uiState.authoritativeRole.title}, your organization's Enterprise subscription and seat expansion are managed by your Account Admin or Owner.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp
                            )
                        }
                    }
                }
            } else {
                // Quick Self-Service Tier Selector
                Text(
                    text = "Active Plan Tier:",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SubscriptionTier.entries.forEach { tier ->
                        val isSelected = uiState.effectiveTier == tier
                        val label = when (tier) {
                            SubscriptionTier.FREE -> "Free (Ads)"
                            SubscriptionTier.AD_FREE -> "Ad-Free $2.99"
                            SubscriptionTier.INDIVIDUAL_PRO -> "Indiv $0.99/mo"
                            SubscriptionTier.ENTERPRISE -> "Enterprise $0.50/seat"
                        }
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                // Public release: real purchases only. Never grant a paid
                                // tier (or a privileged role) from a local chip press.
                                if (TestControls.isEnabled) {
                                    dashboardViewModel.setSubscriptionTier(tier, uiState.enterpriseSeats)
                                } else {
                                    onShowPaywall()
                                }
                            },
                            label = {
                                Text(
                                    text = label,
                                    fontSize = 11.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = SafetyOrange,
                                selectedLabelColor = Color.White
                            )
                        )
                    }
                }

                if (uiState.paymentStatus == PaymentStatus.PAYMENT_FAILED) {
                    Button(
                        onClick = {
                            if (dashboardViewModel.reactivateSubscription()) {
                                Toast.makeText(context, CHECKING_PLAY_SUBSCRIPTION_TOAST, Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, PAYWALL_MUTATION_BLOCKED_MESSAGE, Toast.LENGTH_LONG).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = StatusDeficient)
                    ) {
                        Icon(Icons.Default.CreditCard, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (TestControls.isEnabled) "Pay Outstanding Balance & Restore Access" else "Check Google Play for Active Subscription",
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else if (uiState.paymentStatus == PaymentStatus.CANCELLED) {
                    Button(
                        onClick = onShowPaywall,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = SafetyOrange)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Reactivate Paid Subscription", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                } else if (uiState.effectiveTier != SubscriptionTier.FREE && uiState.effectiveTier != SubscriptionTier.AD_FREE) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onShowPaywall,
                            modifier = Modifier.weight(1.2f).heightIn(min = 44.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = SafetyOrange)
                        ) {
                            Icon(Icons.Default.Star, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color.White)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = PaywallPolicy.planManagementButtonLabel(uiState.effectiveTier),
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        OutlinedButton(
                            onClick = onShowCancelConfirmDialog,
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusDeficient),
                            border = BorderStroke(1.dp, StatusDeficient.copy(alpha = 0.5f))
                        ) {
                            Text("Cancel Sub", fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                } else {
                    Button(
                        onClick = onShowPaywall,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = SafetyOrange)
                    ) {
                        Icon(Icons.Default.Star, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color.White)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = when {
                                uiState.effectiveTier == SubscriptionTier.ENTERPRISE -> "Manage Plan & Team Seats"
                                uiState.effectiveTier.isAdFree -> "Manage Plan"
                                else -> "Upgrade / Unlock Functions"
                            },
                            fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color.White
                        )
                    }
                }

                // Self-Service Billing Test Controls — test builds only.
                if (TestControls.isEnabled) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Text("Self-Service Lifecycle Simulation:", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = {
                                if (dashboardViewModel.markPaymentFailed()) {
                                    Toast.makeText(context, "Simulated payment failure: Features locked to free use", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, PAYWALL_MUTATION_BLOCKED_MESSAGE, Toast.LENGTH_LONG).show()
                                }
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 36.dp), shape = RoundedCornerShape(8.dp), contentPadding = PaddingValues(horizontal = 4.dp)
                        ) { Text("Fail Pay", fontSize = 11.sp, maxLines = 1) }
                        OutlinedButton(
                            onClick = {
                                if (dashboardViewModel.cancelSubscription()) {
                                    Toast.makeText(context, "Simulated cancel: Features locked to free use", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, PAYWALL_MUTATION_BLOCKED_MESSAGE, Toast.LENGTH_LONG).show()
                                }
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 36.dp), shape = RoundedCornerShape(8.dp), contentPadding = PaddingValues(horizontal = 4.dp)
                        ) { Text("Cancel", fontSize = 11.sp, maxLines = 1) }
                        OutlinedButton(
                            onClick = {
                                if (dashboardViewModel.reactivateSubscription()) {
                                    Toast.makeText(context, "Simulated success: Features restored", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, PAYWALL_MUTATION_BLOCKED_MESSAGE, Toast.LENGTH_LONG).show()
                                }
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 36.dp), shape = RoundedCornerShape(8.dp), contentPadding = PaddingValues(horizontal = 4.dp)
                        ) { Text("Restore", fontSize = 11.sp, maxLines = 1) }
                    }
                }
            }
        }
    }
}

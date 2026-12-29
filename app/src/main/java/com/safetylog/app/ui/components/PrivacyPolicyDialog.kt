package com.safetylog.app.ui.components

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.safetylog.app.ui.theme.*

@Composable
fun PrivacyPolicyDialog(
    onDismissRequest: () -> Unit
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.88f),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(SafetyOrange.copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Shield,
                            contentDescription = null,
                            tint = SafetyOrange,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Privacy & Data Safety",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "InspectField SafetyLog • Local-First Guarantee",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDismissRequest) {
                        Icon(Icons.Default.Close, contentDescription = "Close")
                    }
                }

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 12.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                // Scrollable Content
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(scrollState),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    PrivacySectionCard(
                        icon = Icons.Default.Storage,
                        title = "1. Local-First Storage",
                        description = "Inspection logs, equipment registries, technician signatures, defect photos and audit histories are stored in the app's private storage (Room database and app-private files). They are not separately encrypted by the app — rely on your device's storage encryption and lock screen. Inspection data leaves the device only when you sign in to the account service, verify a purchase, or configure optional backups."
                    )

                    PrivacySectionCard(
                        icon = Icons.Default.Key,
                        title = "2. Android Keystore Encryption",
                        description = "Only secrets are encrypted with Android Keystore-backed AES-256-GCM: session/authorization tokens and cached signed snapshots, the team roster and webhook/enterprise sync secrets, and crash-vault entries. On devices with a hardware keystore (TEE or StrongBox) keys stay in hardware; otherwise the Android Keystore software implementation protects them."
                    )

                    PrivacySectionCard(
                        icon = Icons.Default.Cloud,
                        title = "3. Account Service (Cloudflare Worker)",
                        description = "Signing in, verifying purchases or managing a team sends data over HTTPS to our account service, a Cloudflare Worker (Cloudflare Workers + KV) at safetylog-auth.safetylog-auth.workers.dev. It stores your account email, password hash (never plaintext), role, subscription/entitlement state, purchase-token bindings, team roster entries and short-lived rate-limit counters, and issues short-lived signed authorization snapshots. Records are kept until you delete your account; deletion leaves a 90-day marker. See Cloudflare's Privacy Policy at cloudflare.com/privacypolicy."
                    )

                    PrivacySectionCard(
                        icon = Icons.Default.Alarm,
                        title = "4. App Permissions",
                        description = "Internet and network state: HTTPS account/billing/AdMob requests and offline detection. Notifications and Exact Alarms: scheduled NFPA/OSHA inspection reminders only (no marketing pushes). Reboot: restores your scheduled alarms after restart. Vibrate: haptic feedback. Photos are attached via the system file picker — the app does not request camera permission. \"Add to Device Calendar\" uses a zero-permission calendar insert intent."
                    )

                    PrivacySectionCard(
                        icon = Icons.Default.AdUnits,
                        title = "5. Advertising (AdMob on Free Tier Only)",
                        description = "The free tier shows banner ads via Google AdMob, which may collect device identifiers such as the advertising ID. On paid tiers (Ad-Free, Individual Pro, Enterprise) the app requests and displays no ads and requests no ad placements; the Google Mobile Ads SDK may still perform initialization/background optimization. Third-party mediation adapters are packaged but never used to request ads."
                    )

                    PrivacySectionCard(
                        icon = Icons.Default.DeleteForever,
                        title = "6. Account & Data Deletion",
                        description = "In Settings → \"Account & Data\": \"Clear Local Data\" erases local equipment, inspections, signatures/photos, profile and cached credentials/team data on this device only (server account data is kept). \"Delete Account & Data\" deletes your server account (credential, role, entitlements, roster membership, purchase-token bindings) and wipes the local data. Sign Out clears cached session credentials without deleting data. You can also email hexenginelabs@gmail.com with the subject \"InspectField Account Deletion Request\"."
                    )

                    PrivacySectionCard(
                        icon = Icons.Default.PictureAsPdf,
                        title = "7. Data Portability & Rights",
                        description = "You can export your records into standard US Letter PDF format anytime. Decommissioning an asset permanently deletes that asset and all of its inspection records and signatures from your local storage. Crash logs stay in a private local vault (no crash-reporting SDK); the cloud-telemetry toggle is off by default and only records your preference on-device."
                    )
                }

                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 12.dp),
                    color = MaterialTheme.colorScheme.outlineVariant
                )

                // Footer Buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse("https://kyouk56.github.io/inspectfield-safetylog/")
                            )
                            try {
                                context.startActivity(intent)
                            } catch (_: Exception) {}
                        },
                        modifier = Modifier.weight(1f).height(44.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Online Policy", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }

                    Button(
                        onClick = onDismissRequest,
                        modifier = Modifier.weight(1f).height(44.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = SafetyOrange)
                    ) {
                        Text("Acknowledge & Close", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun PrivacySectionCard(
    icon: ImageVector,
    title: String,
    description: String
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 17.sp,
                    fontSize = 11.5.sp
                )
            }
        }
    }
}

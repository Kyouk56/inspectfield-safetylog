package com.safetylog.app.ui.components

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.data.auth.UserRole
import com.safetylog.app.ui.theme.*
import com.safetylog.app.util.TestControls

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PaywallBottomSheet(
    onDismissRequest: () -> Unit,
    currentTier: SubscriptionTier = SubscriptionTier.FREE,
    effectiveTier: SubscriptionTier = currentTier,
    paymentStatus: PaymentStatus = PaymentStatus.ACTIVE,
    userRole: UserRole = UserRole.USER,
    initialEnterpriseSeats: Int = 5,
    // Fail-closed: false unless a caller explicitly passes its privileged-mutation gate
    // (offline / stale snapshot / rejected session disables billing actions and shows why).
    canMutate: Boolean = false,
    mutationBlockedMessage: String = PAYWALL_MUTATION_BLOCKED_MESSAGE,
    // Returns false when the action was refused (gate/role); callers must keep the sheet open.
    onSelectTier: (SubscriptionTier, Int) -> Boolean = { _, _ -> true },
    onCancelSubscription: () -> Unit = {},
    onReactivateSubscription: () -> Unit = {},
    onSimulatePaymentFailed: () -> Unit = {},
    onSimulatePaymentSuccess: () -> Unit = {},
    onUpgradeClicked: () -> Unit = {},
    onLaunchBilling: ((android.app.Activity, SubscriptionTier, Int) -> Boolean)? = null
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val activity = context as? android.app.Activity
    val isReleaseMode = !TestControls.isEnabled
    var selectedTier by remember(currentTier) { mutableStateOf(if (currentTier != SubscriptionTier.FREE) currentTier else SubscriptionTier.INDIVIDUAL_PRO) }
    var enterpriseSeats by remember(initialEnterpriseSeats) { mutableIntStateOf(initialEnterpriseSeats) }
    var showCancelConfirmDialog by remember { mutableStateOf(false) }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scrollState = rememberScrollState()

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 12.dp)
                .verticalScroll(scrollState),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(Color(0xFFFEF3C7), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.WorkspacePremium,
                    contentDescription = null,
                    tint = SafetyAmber,
                    modifier = Modifier.size(32.dp)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = "SafetyLog Self-Service Licensing",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.ExtraBold,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface
            )

            Text(
                text = "Self-service subscriptions. Unlock multi-seat team rosters and sync, or personal sharing. All paid options remove banner ads.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )

            // Billing restriction alert for subordinate team members in an active Enterprise organization
            val isCorporateMemberRestricted =
                PaywallPolicy.corporateBillingRestricted(currentTier, effectiveTier, userRole)
            val isMutationBlocked = !canMutate
            val isBillingAllowed = !isCorporateMemberRestricted && !isMutationBlocked

            if (isMutationBlocked) {
                Spacer(modifier = Modifier.height(10.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Lock, contentDescription = null, tint = SafetyAmber, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "Billing Locked",
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = mutationBlockedMessage,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                lineHeight = 15.sp
                            )
                        }
                    }
                }
            }

            if (isCorporateMemberRestricted) {
                Spacer(modifier = Modifier.height(10.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Lock, contentDescription = null, tint = SafetyAmber, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "Corporate Billing Restricted",
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "As a ${userRole.title}, your organization's Enterprise plan, seats, and billing are managed by your Account Admin or Owner.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                lineHeight = 15.sp
                            )
                        }
                    }
                }
            }

            // Payment Past Due / Delinquent Alert Banner
            if (paymentStatus == PaymentStatus.PAYMENT_FAILED) {
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = StatusDeficient.copy(alpha = 0.12f)),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.5.dp, StatusDeficient)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.CreditCardOff, contentDescription = null, tint = StatusDeficient)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Payment Failed / Past Due",
                                fontWeight = FontWeight.Bold,
                                color = StatusDeficient,
                                style = MaterialTheme.typography.titleSmall
                            )
                        }
                        Text(
                            text = "Payment could not be delivered. Team Sync, team rosters, and Pro features are locked to Free use.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (isBillingAllowed) {
                            Button(
                                onClick = {
                                    // Release cannot take a payment in-app: the action re-queries Google
                                    // Play for an active subscription, so the copy stays honest.
                                    if (isReleaseMode) {
                                        Toast.makeText(context, CHECKING_PLAY_SUBSCRIPTION_TOAST, Toast.LENGTH_SHORT).show()
                                    }
                                    onReactivateSubscription()
                                    onUpgradeClicked()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = StatusDeficient),
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (isReleaseMode) {
                                        "Check Google Play for Active Subscription"
                                    } else {
                                        "Retry & Pay Outstanding Balance"
                                    },
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // Subscription Cancelled Banner
            if (paymentStatus == PaymentStatus.CANCELLED) {
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = SafetyAmber.copy(alpha = 0.12f)),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.5.dp, SafetyAmber)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Cancel, contentDescription = null, tint = SafetyAmber)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Subscription Cancelled",
                                fontWeight = FontWeight.Bold,
                                color = SafetyAmber,
                                style = MaterialTheme.typography.titleSmall
                            )
                        }
                        Text(
                            text = "Your subscription was cancelled and features are locked to Free use. Resubscribe below to reactivate.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Column(modifier = Modifier.selectableGroup()) {
                // Plan 0: Standard Free (Banner Ad-Supported)
                SubscriptionTierCard(
                    tier = SubscriptionTier.FREE,
                    isSelected = selectedTier == SubscriptionTier.FREE,
                    isCurrentPlan = currentTier == SubscriptionTier.FREE || !paymentStatus.isGoodStanding,
                    headline = "Standard Free",
                    price = "Free",
                    frequency = "Banner Ad-Supported",
                    bullet1 = "Unlimited inspections + up to 5 new asset registrations per month (banner ad-supported)",
                    bullet2 = "Offline local storage & Android Keystore-encrypted session secrets",
                    onClick = { selectedTier = SubscriptionTier.FREE }
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Plan 1: Ad-Free Flat Rate ($2.99)
                SubscriptionTierCard(
                    tier = SubscriptionTier.AD_FREE,
                    isSelected = selectedTier == SubscriptionTier.AD_FREE,
                    isCurrentPlan = currentTier == SubscriptionTier.AD_FREE && paymentStatus.isGoodStanding,
                    headline = "Ad-Free License",
                    price = "$2.99",
                    frequency = "One-Time Flat Rate",
                    bullet1 = "Removes all banner ads across the entire app permanently",
                    bullet2 = "Offline local storage & Android Keystore-encrypted session secrets (asset quota unchanged: 5/month)",
                    onClick = { selectedTier = SubscriptionTier.AD_FREE }
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Plan 2: Individual Share & Sync ($0.99/mo)
                SubscriptionTierCard(
                    tier = SubscriptionTier.INDIVIDUAL_PRO,
                    isSelected = selectedTier == SubscriptionTier.INDIVIDUAL_PRO,
                    isCurrentPlan = currentTier == SubscriptionTier.INDIVIDUAL_PRO && paymentStatus.isGoodStanding,
                    isRecommended = true,
                    headline = "Individual Share & Sync",
                    price = "$0.99",
                    frequency = "per month",
                    bullet1 = "Removes all banner ads + unlimited asset registrations + share inspection logs & PDF vaults across accounts",
                    bullet2 = "Personal OAuth identity linking (Google) & audit signatures",
                    onClick = { selectedTier = SubscriptionTier.INDIVIDUAL_PRO }
                )

                Spacer(modifier = Modifier.height(10.dp))

                // Plan 3: Enterprise Organization ($0.50/person/mo)
                SubscriptionTierCard(
                    tier = SubscriptionTier.ENTERPRISE,
                    isSelected = selectedTier == SubscriptionTier.ENTERPRISE,
                    isCurrentPlan = currentTier == SubscriptionTier.ENTERPRISE && paymentStatus.isGoodStanding,
                    headline = "Enterprise Organization",
                    price = "$0.50",
                    frequency = "per person / month",
                    bullet1 = "🏢 Team roster & seat management: invite inspectors by email and assign roles across your organization",
                    bullet2 = "Unlimited asset registrations + removes ads + team sync, REST/webhook sync & PDF audit exports",
                    onClick = { selectedTier = SubscriptionTier.ENTERPRISE }
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                            .background(Slate950, RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    ) {
                        if (PaywallPolicy.showsSeatStepper(TestControls.isEnabled)) {
                            // Test-build simulation: interactive seat counter + computed total.
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Organization Seats:",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Slate300,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(
                                        onClick = { if (userRole.canManageBilling && enterpriseSeats > 1) enterpriseSeats-- },
                                        enabled = userRole.canManageBilling,
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Icon(Icons.Default.Remove, contentDescription = "Decrease", tint = if (userRole.canManageBilling) SafetyOrangeLight else Slate600)
                                    }
                                    Text(
                                        text = "$enterpriseSeats persons",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 8.dp)
                                    )
                                    IconButton(
                                        onClick = { if (userRole.canManageBilling) enterpriseSeats++ },
                                        enabled = userRole.canManageBilling,
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Icon(Icons.Default.Add, contentDescription = "Increase", tint = if (userRole.canManageBilling) SafetyOrangeLight else Slate600)
                                    }
                                }
                            }
                            PaywallPolicy.enterpriseSeatTotalLabel(enterpriseSeats, testControlsEnabled = true)?.let { totalLabel ->
                                Text(
                                    text = totalLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = StatusPassedLight,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                        } else {
                            // Release: Play owns the seat quantity, so no stepper and no computed charge.
                            Text(
                                text = PaywallPolicy.enterpriseSeatNote(testControlsEnabled = false),
                                style = MaterialTheme.typography.labelSmall,
                                color = Slate300,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Confirm / Upgrade Button
            Button(
                onClick = {
                    if (!isBillingAllowed) return@Button
                    // Selecting Standard Free while a live recurring subscription exists must
                    // not clear it locally in release: Play still bills it until cancelled there.
                    if (PaywallPolicy.requiresPlayManagementForFreeSelection(
                            selectedTier = selectedTier,
                            currentTier = currentTier,
                            paymentStatus = paymentStatus,
                            testControlsEnabled = TestControls.isEnabled
                        )
                    ) {
                        openPlaySubscriptions(context)
                        Toast.makeText(context, SUBSCRIPTION_MANAGED_BY_PLAY_TOAST, Toast.LENGTH_LONG).show()
                        onDismissRequest()
                        return@Button
                    }
                    if (!onSelectTier(selectedTier, enterpriseSeats)) {
                        // Refused by the mutation gate / role check: never close silently.
                        Toast.makeText(context, mutationBlockedMessage, Toast.LENGTH_LONG).show()
                        return@Button
                    }
                    // Standard Free is a downgrade/close, never a Play checkout.
                    if (selectedTier != SubscriptionTier.FREE &&
                        onLaunchBilling != null && activity != null
                    ) {
                        if (!onLaunchBilling(activity, selectedTier, enterpriseSeats)) {
                            Toast.makeText(context, BILLING_LAUNCH_UNAVAILABLE_TOAST, Toast.LENGTH_LONG).show()
                            return@Button
                        }
                    }
                    // In release builds with real Play Billing, the purchase callback (not this
                    // synchronous call) is what grants the upgraded entitlement.
                    if (selectedTier != SubscriptionTier.FREE &&
                        (onLaunchBilling == null || TestControls.isEnabled)
                    ) {
                        onUpgradeClicked()
                    }
                    onDismissRequest()
                },
                enabled = isBillingAllowed,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 50.dp)
                    .shadow(if (isBillingAllowed) 4.dp else 0.dp, RoundedCornerShape(12.dp)),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SafetyOrange,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant
                ),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(
                    imageVector = if (isBillingAllowed) Icons.Default.CheckCircle else Icons.Default.Lock,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (isBillingAllowed) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(8.dp))
                val btnText = PaywallPolicy.confirmButtonLabel(
                    selectedTier = selectedTier,
                    enterpriseSeats = enterpriseSeats,
                    corporateMemberRestricted = isCorporateMemberRestricted,
                    testControlsEnabled = TestControls.isEnabled,
                    mutationBlocked = isMutationBlocked
                )
                Text(
                    text = btnText,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    color = if (isBillingAllowed) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Self-Service Cancel / Revert to Free Option (Only Account Admins & Owner when in Enterprise).
            // Ad-Free is a one-time purchase with no Play subscription to cancel, so outside opt-in
            // test builds only recurring subscription tiers expose this action.
            if (isBillingAllowed && currentTier != SubscriptionTier.FREE && paymentStatus.isGoodStanding &&
                (!isReleaseMode || currentTier != SubscriptionTier.AD_FREE)
            ) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { showCancelConfirmDialog = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusDeficient),
                    border = BorderStroke(1.dp, StatusDeficient.copy(alpha = 0.5f)),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.Cancel, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        // Recurring subscriptions in release are cancelled in Google Play, so
                        // the trigger says so; test builds keep the local cancel simulation.
                        text = when {
                            !PaywallPolicy.isRecurring(currentTier) -> "Revert to Standard Free (Ad-Supported)"
                            isReleaseMode -> "Manage Subscription in Google Play"
                            else -> "Cancel Subscription (Lock to Free)"
                        },
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }
            }

            // Testing / Simulation Controls for Self-Service Lifecycle (Only Account Admins & Owner)
            // Test builds only: never expose simulation controls in the public release.
            if (isBillingAllowed && TestControls.isEnabled) {
                Spacer(modifier = Modifier.height(16.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Self-Service Lifecycle Simulation:",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    onSimulatePaymentFailed()
                                },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Simulate Lapse", fontSize = 10.sp, maxLines = 1, color = StatusDeficient)
                            }
                            OutlinedButton(
                                onClick = {
                                    onCancelSubscription()
                                },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Simulate Cancel", fontSize = 10.sp, maxLines = 1, color = SafetyAmber)
                            }
                            Button(
                                onClick = {
                                    onSimulatePaymentSuccess()
                                },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = StatusPassed),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Simulate Success", fontSize = 10.sp, maxLines = 1, color = Color.White)
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            TextButton(onClick = onDismissRequest) {
                Text(
                    text = "Close",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    if (showCancelConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showCancelConfirmDialog = false },
            title = {
                Text(
                    if (isReleaseMode) "Manage Subscription in Google Play?" else "Cancel Subscription?",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    if (isReleaseMode) {
                        SUBSCRIPTION_MANAGED_BY_PLAY_COPY
                    } else {
                        "If you cancel your subscription, your account will immediately revert to Free tier. Team Sync, team rosters, and Pro features will be locked until payment is renewed."
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (isReleaseMode) {
                            openPlaySubscriptions(context)
                        } else {
                            onCancelSubscription()
                        }
                        showCancelConfirmDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDeficient)
                ) {
                    Text(if (isReleaseMode) "Open Google Play" else "Confirm Cancellation")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCancelConfirmDialog = false }) {
                    Text("Keep Active")
                }
            }
        )
    }
}

@Composable
private fun SubscriptionTierCard(
    tier: SubscriptionTier,
    isSelected: Boolean,
    isCurrentPlan: Boolean = false,
    isRecommended: Boolean = false,
    headline: String,
    price: String,
    frequency: String,
    bullet1: String,
    bullet2: String,
    onClick: () -> Unit,
    extraContent: (@Composable () -> Unit)? = null
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .selectable(
                selected = isSelected,
                role = Role.RadioButton,
                onClick = onClick
            ),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) Slate900 else Slate850
        ),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(
            width = if (isSelected) 2.dp else 1.dp,
            color = when {
                isSelected -> SafetyOrange
                isCurrentPlan -> StatusPassedLight
                else -> Slate700
            }
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    RadioButton(
                        selected = isSelected,
                        onClick = onClick,
                        colors = RadioButtonDefaults.colors(
                            selectedColor = SafetyOrange,
                            unselectedColor = Slate400
                        )
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = headline,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (isCurrentPlan) {
                        Surface(
                            color = StatusPassed.copy(alpha = 0.25f),
                            border = BorderStroke(0.5.dp, StatusPassedLight),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "CURRENT PLAN",
                                color = StatusPassedLight,
                                fontSize = 8.5.sp,
                                fontWeight = FontWeight.Black,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    if (isRecommended) {
                        Surface(
                            color = SafetyOrange,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = "POPULAR",
                                color = Color.White,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Black,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.padding(start = 42.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                Text(
                    text = price,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.ExtraBold,
                    color = SafetyAmberLight
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = frequency,
                    style = MaterialTheme.typography.bodySmall,
                    color = Slate300
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Column(
                modifier = Modifier.padding(start = 42.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                PaywallFeatureRow(text = bullet1)
                PaywallFeatureRow(text = bullet2)
            }

            extraContent?.invoke()
        }
    }
}

@Composable
private fun PaywallFeatureRow(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = Icons.Default.Check,
            contentDescription = null,
            tint = StatusPassedLight,
            modifier = Modifier.size(13.dp)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = Slate300,
            fontSize = 11.sp
        )
    }
}

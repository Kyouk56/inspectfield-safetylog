package com.safetylog.app.ui.dashboard

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.safetylog.app.data.auth.UserRole
import com.safetylog.app.data.dao.EquipmentWithLatestInspection
import com.safetylog.app.data.model.EquipmentItem
import com.safetylog.app.ui.components.PAYWALL_MUTATION_BLOCKED_MESSAGE
import com.safetylog.app.ui.components.PaywallBottomSheet
import com.safetylog.app.ui.components.SafetyBannerAd
import com.safetylog.app.ui.theme.*
import com.safetylog.app.util.TestControls
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    isDarkTheme: Boolean = false,
    onToggleTheme: () -> Unit = {},
    onNavigateToAddEquipment: () -> Unit,
    onNavigateToEditEquipment: (Long) -> Unit,
    onNavigateToInspect: (Long) -> Unit,
    onNavigateToHistory: (Long) -> Unit,
    onNavigateToReports: () -> Unit,
    onNavigateToProfile: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToAuth: () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var equipmentToDelete by remember { mutableStateOf<EquipmentItem?>(null) }
    var selectedAssetForAction by remember { mutableStateOf<EquipmentWithLatestInspection?>(null) }
    var showPaywall by remember { mutableStateOf(false) }
    val logDateFormat = remember { SimpleDateFormat("MMM dd, yyyy • hh:mm a", Locale.US) }
    val listState = rememberLazyListState()
    var showAccountMenu by remember { mutableStateOf(false) }
    var showRoleDialog by remember { mutableStateOf(false) }
    var showNetworkInfoDialog by remember { mutableStateOf(false) }
    val isScrolledPastHero by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex > 2 ||
            (listState.firstVisibleItemIndex == 2 && listState.firstVisibleItemScrollOffset > 60)
        }
    }
    // Personal tiers (Free/Ad-Free/Individual Pro) let every local user manage their own
    // on-device assets; Enterprise organizations keep role-gated fleet permissions.
    val canManageAssets = com.safetylog.app.data.auth.AuthorizationPolicy.canManageAssetsOnTier(
        uiState.userRole, uiState.subscriptionTier, uiState.effectiveTier
    )
    val canDeleteAssets = com.safetylog.app.data.auth.AuthorizationPolicy.canDeleteAssetsOnTier(
        uiState.userRole, uiState.subscriptionTier, uiState.effectiveTier
    )
    // Asset mutations require a verified session in release: route signed-out users to the
    // Sign In screen instead of opening a form whose save would be refused.
    val openAddAsset: () -> Unit = {
        if (uiState.authUser == null && !viewModel.canMutateEquipmentNow()) {
            onNavigateToAuth()
        } else {
            onNavigateToAddEquipment()
        }
    }
    val openEditAsset: (Long) -> Unit = { id ->
        if (uiState.authUser == null && !viewModel.canMutateEquipmentNow()) {
            onNavigateToAuth()
        } else {
            onNavigateToEditEquipment(id)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    Brush.linearGradient(
                                        colors = listOf(SafetyOrange, SafetyOrangeDark)
                                    )
                                )
                                .shadow(4.dp, RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                painter = androidx.compose.ui.res.painterResource(com.safetylog.app.R.drawable.ic_brand_mark),
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(
                            verticalArrangement = Arrangement.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "SafetyLog",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Black,
                                    letterSpacing = (-0.5).sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                // Status chip is a non-interactive label (the app bar is too
                                // short for a 48dp target); its details are in the account
                                // menu as a full-size "Network Status" item.
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = if (uiState.isOnline) {
                                        if (isDarkTheme) Color(0xFF064E3B) else Color(0xFFD1FAE5)
                                    } else {
                                        if (isDarkTheme) Color(0xFF451A03) else Color(0xFFFEF3C7)
                                    },
                                    border = BorderStroke(0.5.dp, if (uiState.isOnline) StatusPassed else SafetyOrange),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .semantics {
                                            contentDescription = if (uiState.isOnline) "Network status: Online" else "Network status: Offline"
                                        }
                                ) {
                                    Text(
                                        text = if (uiState.isOnline) "ONLINE" else "OFFLINE",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = if (uiState.isOnline) {
                                            if (isDarkTheme) Color(0xFF34D399) else Color(0xFF047857)
                                        } else {
                                            SafetyOrange
                                        },
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                        letterSpacing = 0.5.sp,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                // Role chip is a status label; "Role & Permissions" in the
                                // account menu is the accessible 48dp action.
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = Color(uiState.userRole.badgeColorHex),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .semantics {
                                            contentDescription = "Role: ${uiState.userRole.title}"
                                        }
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                    ) {
                                        val badgeLabel = when (uiState.userRole) {
                                            UserRole.OWNER -> "OWNER"
                                            UserRole.ACCOUNT_ADMIN -> "ADMIN"
                                            UserRole.MANAGER -> "MANAGER"
                                            UserRole.USER -> "USER"
                                        }
                                        Text(
                                            text = badgeLabel,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = Color.White,
                                            letterSpacing = 0.5.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                                Text(
                                    text = "Audit Vault",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                            }
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onNavigateToReports) {
                        Icon(
                            imageVector = Icons.Default.PictureAsPdf,
                            contentDescription = "Reports & Export",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    IconButton(onClick = onNavigateToSettings) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Settings",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Box {
                        IconButton(onClick = { showAccountMenu = true }) {
                            val authUser = uiState.authUser
                            if (authUser != null) {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .background(Color(authUser.provider.brandColorHex)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = authUser.initials,
                                        color = Color.White,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp
                                    )
                                }
                            } else {
                                Icon(
                                    imageVector = Icons.Default.AccountCircle,
                                    contentDescription = "Inspector Profile",
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }

                        DropdownMenu(
                            expanded = showAccountMenu,
                            onDismissRequest = { showAccountMenu = false }
                        ) {
                            val authUser = uiState.authUser
                            if (authUser != null) {
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = authUser.displayName,
                                                fontWeight = FontWeight.Bold,
                                                style = MaterialTheme.typography.bodyMedium
                                            )
                                            Text(
                                                text = authUser.email,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    },
                                    onClick = {
                                        showAccountMenu = false
                                        onNavigateToProfile()
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Default.AccountCircle, contentDescription = null)
                                    }
                                )
                                HorizontalDivider()
                            }

                            DropdownMenuItem(
                                text = { Text("Inspector Profile") },
                                onClick = {
                                    showAccountMenu = false
                                    onNavigateToProfile()
                                },
                                leadingIcon = {
                                    Icon(Icons.Default.Badge, contentDescription = null)
                                }
                            )

                            DropdownMenuItem(
                                text = { Text("Security & OAuth Vault") },
                                onClick = {
                                    showAccountMenu = false
                                    onNavigateToAuth()
                                },
                                leadingIcon = {
                                    Icon(Icons.Default.VpnKey, contentDescription = null)
                                }
                            )

                            DropdownMenuItem(
                                text = { Text("Network Status: ${if (uiState.isOnline) "Online" else "Offline"}") },
                                onClick = {
                                    showAccountMenu = false
                                    showNetworkInfoDialog = true
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (uiState.isOnline) Icons.Default.Wifi else Icons.Default.WifiOff,
                                        contentDescription = null
                                    )
                                }
                            )

                            DropdownMenuItem(
                                text = { Text("Role & Permissions: ${uiState.userRole.title}") },
                                onClick = {
                                    showAccountMenu = false
                                    showRoleDialog = true
                                },
                                leadingIcon = {
                                    Icon(Icons.Default.Security, contentDescription = null)
                                }
                            )

                            if (authUser != null) {
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = {
                                        Text("Sign Out", color = StatusDeficient, fontWeight = FontWeight.Bold)
                                    },
                                    onClick = {
                                        showAccountMenu = false
                                        viewModel.signOut()
                                        scope.launch {
                                            snackbarHostState.showSnackbar("Signed out successfully")
                                        }
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.Logout,
                                            contentDescription = "Sign Out",
                                            tint = StatusDeficient
                                        )
                                    }
                                )
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        bottomBar = {
            if (!uiState.isAdFree) {
                SafetyBannerAd(
                    isAdFree = uiState.isAdFree,
                    onRemoveAdsClicked = { showPaywall = true }
                )
            }
        },
        floatingActionButton = {
            if (isScrolledPastHero && canManageAssets) {
                FloatingActionButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        openAddAsset()
                    },
                    containerColor = SafetyOrange,
                    contentColor = Color.White,
                    elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 6.dp),
                    shape = CircleShape
                ) {
                    Icon(imageVector = Icons.Default.Add, contentDescription = "Register Asset")
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 12.dp, top = 10.dp, end = 12.dp, bottom = 100.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Rejected server session: premium entitlements stay locked until re-auth.
            if (uiState.sessionRejected) {
                item {
                    SessionExpiredBanner(
                        onSignInAgain = {
                            viewModel.signOut()
                            onNavigateToAuth()
                        }
                    )
                }
            }

            // Delinquency / Past-Due / Cancelled Alert Banner
            if (uiState.isSubscriptionDelinquentOrCancelled) {
                item {
                    SubscriptionDelinquencyBanner(
                        paymentStatus = uiState.paymentStatus,
                        subscriptionTier = uiState.subscriptionTier,
                        onReactivateSubscription = { viewModel.reactivateSubscription() },
                        onShowPaywall = { showPaywall = true }
                    )
                }
            }

            // 1. Executive Compliance Command Card
            item {
                ExecutiveComplianceHeroCard(
                    total = uiState.totalCount,
                    passed = uiState.passedCount,
                    deficient = uiState.deficientCount,
                    due = uiState.dueCount,
                    isDark = isDarkTheme,
                    onVaultClick = onNavigateToAuth
                )
            }

            // 2. Vault Security & License Quota Status
            item {
                LicenseQuotaCard(
                    isPro = uiState.isProUser,
                    subscriptionTier = uiState.subscriptionTier,
                    effectiveTier = uiState.effectiveTier,
                    paymentStatus = uiState.paymentStatus,
                    enterpriseSeats = uiState.enterpriseSeats,
                    assetsRegisteredThisMonth = uiState.assetRegistrationsThisMonth,
                    freeLimit = uiState.freeLimit,
                    progressFraction = uiState.monthlyProgressFraction,
                    onManageSubscription = { showPaywall = true }
                )
            }

            // 3. Search Bar and Category Filters
            item {
                DashboardSearchAndFilterBar(
                    searchQuery = uiState.searchQuery,
                    filteredCount = uiState.filteredList.size,
                    totalCount = uiState.totalCount,
                    passedCount = uiState.passedCount,
                    deficientCount = uiState.deficientCount,
                    dueCount = uiState.dueCount,
                    activeFilter = uiState.activeFilter,
                    isDarkTheme = isDarkTheme,
                    onSearchQueryChanged = viewModel::onSearchQueryChanged,
                    onFilterSelected = viewModel::onFilterSelected
                )
            }

            // 4. Assigned Facility Assets Section Header
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "ASSIGNED FACILITY ASSETS",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            letterSpacing = 1.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Assigned inventory • Tap 'Inspect' to record audit checks",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (canManageAssets) {
                        Spacer(modifier = Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                openAddAsset()
                            },
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = SafetyOrange.copy(alpha = 0.15f),
                                contentColor = SafetyOrange
                            ),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Register",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // 5. Equipment Asset Cards or Empty State
            if (uiState.filteredList.isEmpty()) {
                item {
                    EmptyAssetsStateCard(
                        isSearching = uiState.searchQuery.isNotBlank() || uiState.activeFilter != FilterStatus.ALL,
                        canManageAssets = canManageAssets,
                        onAddClicked = openAddAsset
                    )
                }
            } else {
                items(uiState.filteredList, key = { it.equipment.id }) { item ->
                    EquipmentAssetCard(
                        item = item,
                        logDateFormat = logDateFormat,
                        isDark = isDarkTheme,
                        onClick = { selectedAssetForAction = item },
                        onDirectInspect = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onNavigateToInspect(item.equipment.id)
                        }
                    )
                }
            }

            // Bottom breathing clearance spacer ensuring content, words, and cards can always scroll completely clear of the bottom banner and FAB
            item {
                Spacer(modifier = Modifier.height(72.dp))
            }
        }
    }

    // Selectable Asset Action Hub (Modal Bottom Sheet)
    selectedAssetForAction?.let { selected ->
        AssetActionBottomSheet(
            item = selected,
            canManageAssets = canManageAssets,
            canDeleteAssets = canDeleteAssets,
            isDark = isDarkTheme,
            onDismiss = { selectedAssetForAction = null },
            onInspect = {
                val id = selected.equipment.id
                selectedAssetForAction = null
                onNavigateToInspect(id)
            },
            onViewLogs = {
                val id = selected.equipment.id
                selectedAssetForAction = null
                onNavigateToHistory(id)
            },
            onAddToCalendar = {
                val intent = viewModel.createCalendarIntent(selected.equipment)
                if (intent != null) {
                    try {
                        context.startActivity(intent)
                    } catch (e: Exception) {
                        scope.launch {
                            snackbarHostState.showSnackbar("No calendar application installed")
                        }
                    }
                } else {
                    scope.launch {
                        snackbarHostState.showSnackbar("Please set a valid inspection due date first")
                    }
                }
            },
            onEdit = {
                val id = selected.equipment.id
                selectedAssetForAction = null
                openEditAsset(id)
            },
            onDelete = {
                val eq = selected.equipment
                selectedAssetForAction = null
                equipmentToDelete = eq
            }
        )
    }

    // Deletion Confirmation Dialog
    equipmentToDelete?.let { eq ->
        DecommissionEquipmentDialog(
            equipment = eq,
            onConfirm = {
                if (viewModel.deleteEquipment(eq)) {
                    equipmentToDelete = null
                } else {
                    val message = if (!viewModel.canMutateEquipmentNow()) {
                        "Sign in and reconnect to remove assets"
                    } else {
                        "Your role cannot remove assets"
                    }
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
            },
            onDismiss = { equipmentToDelete = null }
        )
    }

    // Subscriptions and Licensing Paywall Sheet
    if (showPaywall) {
        PaywallBottomSheet(
            onDismissRequest = { showPaywall = false },
            currentTier = uiState.subscriptionTier,
            effectiveTier = uiState.effectiveTier,
            paymentStatus = uiState.paymentStatus,
            userRole = uiState.authoritativeRole,
            initialEnterpriseSeats = uiState.enterpriseSeats,
            canMutate = uiState.canMutateNow,
            onSelectTier = { tier, seats ->
                viewModel.setSubscriptionTier(tier, seats)
            },
            onLaunchBilling = { act, tier, seats ->
                viewModel.launchBillingFlow(act, tier, seats)
            },
            onCancelSubscription = {
                if (!viewModel.cancelSubscription()) {
                    Toast.makeText(context, PAYWALL_MUTATION_BLOCKED_MESSAGE, Toast.LENGTH_LONG).show()
                }
            },
            onReactivateSubscription = {
                if (!viewModel.reactivateSubscription()) {
                    Toast.makeText(context, PAYWALL_MUTATION_BLOCKED_MESSAGE, Toast.LENGTH_LONG).show()
                }
            },
            onSimulatePaymentFailed = {
                if (!viewModel.markPaymentFailed()) {
                    Toast.makeText(context, PAYWALL_MUTATION_BLOCKED_MESSAGE, Toast.LENGTH_LONG).show()
                }
            },
            onSimulatePaymentSuccess = {
                if (!viewModel.reactivateSubscription()) {
                    Toast.makeText(context, PAYWALL_MUTATION_BLOCKED_MESSAGE, Toast.LENGTH_LONG).show()
                }
            },
            onUpgradeClicked = {
                if (viewModel.reactivateSubscription()) {
                    showPaywall = false
                } else {
                    Toast.makeText(context, PAYWALL_MUTATION_BLOCKED_MESSAGE, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    // Network Status Dialog
    if (showNetworkInfoDialog) {
        NetworkStatusDialog(
            isOnline = uiState.isOnline,
            onDismiss = { showNetworkInfoDialog = false }
        )
    }

    // Interactive Role & Entitlements Switcher Dialog
    if (showRoleDialog) {
        RoleSwitcherDialog(
            userRole = uiState.userRole,
            authoritativeRole = uiState.authoritativeRole,
            subscriptionTier = uiState.subscriptionTier,
            effectiveTier = uiState.effectiveTier,
            isAuthenticated = uiState.authUser != null,
            authEmail = uiState.authUser?.email,
            onSwitchRole = { role -> viewModel.switchTestRole(role) },
            onNavigateToAuth = {
                showRoleDialog = false
                onNavigateToAuth()
            },
            onDismiss = { showRoleDialog = false }
        )
    }
}

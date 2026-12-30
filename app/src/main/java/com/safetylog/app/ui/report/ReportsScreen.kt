package com.safetylog.app.ui.report

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.safetylog.app.SafetyLogApp
import com.safetylog.app.data.BillingRepository
import com.safetylog.app.data.auth.AuthRepository
import com.safetylog.app.data.auth.AuthUser
import com.safetylog.app.data.auth.PaymentStatus
import com.safetylog.app.data.auth.SubscriptionTier
import com.safetylog.app.data.auth.UserRole
import com.safetylog.app.ui.components.ComplianceLabels
import com.safetylog.app.ui.components.PaywallBottomSheet
import com.safetylog.app.ui.components.SafetyBannerAd
import com.safetylog.app.ui.components.rememberAuthoritativeMutationAllowed
import com.safetylog.app.ui.components.rememberAuthoritativePaywallStatus
import com.safetylog.app.ui.components.rememberAuthoritativeRole
import com.safetylog.app.ui.components.rememberAuthoritativeSharing
import com.safetylog.app.ui.components.rememberEffectiveAdFree
import com.safetylog.app.ui.theme.*
import com.safetylog.app.util.TestControls
import kotlinx.coroutines.flow.flowOf
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReportsScreen(
    viewModel: ReportViewModel,
    billingRepository: BillingRepository? = null,
    authRepository: AuthRepository? = null,
    onNavigateBack: () -> Unit,
    onNavigateToProfile: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val localIsAdFree by remember(billingRepository) { billingRepository?.isAdFree ?: kotlinx.coroutines.flow.MutableStateFlow(false) }.collectAsStateWithLifecycle()
    val isAdFree = rememberEffectiveAdFree(localIsAdFree)
    val localCanShare by remember(billingRepository) { billingRepository?.canShareBetweenAccounts ?: kotlinx.coroutines.flow.MutableStateFlow(false) }.collectAsStateWithLifecycle()
    val canShare = rememberAuthoritativeSharing(localCanShare)
    val localTier by remember(billingRepository) { billingRepository?.currentTier ?: kotlinx.coroutines.flow.MutableStateFlow(SubscriptionTier.FREE) }.collectAsStateWithLifecycle()
    val localEffectiveTier by remember(billingRepository) { billingRepository?.effectiveTier ?: kotlinx.coroutines.flow.MutableStateFlow(SubscriptionTier.FREE) }.collectAsStateWithLifecycle()
    val localPaymentStatus by remember(billingRepository) { billingRepository?.paymentStatus ?: kotlinx.coroutines.flow.MutableStateFlow(PaymentStatus.ACTIVE) }.collectAsStateWithLifecycle()
    // Same snapshot/grace/rejection rule as the Dashboard so the paywall shows the real tier.
    val paywallStatus = rememberAuthoritativePaywallStatus(localTier, localEffectiveTier, localPaymentStatus)
    // Same fail-closed privileged-mutation gate as the Dashboard/Settings paywalls.
    val canMutate = rememberAuthoritativeMutationAllowed()
    val enterpriseSeats by remember(billingRepository) { billingRepository?.enterpriseSeats ?: kotlinx.coroutines.flow.MutableStateFlow(5) }.collectAsStateWithLifecycle()
    var showPaywall by remember { mutableStateOf(false) }
    val context = LocalContext.current
    // Resolve the real signed-in role the same way EquipmentHistoryScreen does. The
    // fallback keeps existing callers source-compatible while still reading the live session.
    val resolvedAuthRepository = authRepository ?: (context.applicationContext as? SafetyLogApp)?.authRepository
    val currentUserFlow = remember(resolvedAuthRepository) {
        resolvedAuthRepository?.currentUser ?: flowOf<AuthUser?>(null)
    }
    val currentUser by currentUserFlow.collectAsStateWithLifecycle(initialValue = null)
    val userRole = rememberAuthoritativeRole(currentUser?.role)
    val snackbarHostState = remember { SnackbarHostState() }
    val isDark = MaterialTheme.colorScheme.background == DarkSurfaceBase

    val dateFormat = remember { SimpleDateFormat("MMM dd, yyyy", Locale.US) }
    val timeFormat = remember { SimpleDateFormat("MM/dd/yy HH:mm", Locale.US) }

    LaunchedEffect(uiState.errorMessage) {
        uiState.errorMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearError()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Inspection Reports & Exports", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("Generate & Share PDF Audit Records", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = onNavigateToProfile) {
                        Icon(imageVector = Icons.Default.Badge, contentDescription = "Inspector Profile")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            if (!isAdFree) {
                SafetyBannerAd(
                    isAdFree = isAdFree,
                    onRemoveAdsClicked = { showPaywall = true }
                )
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Preset Range Selector Segmented Control
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "AUDIT TIME HORIZON",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        letterSpacing = 1.sp
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ReportDatePreset.entries.forEach { preset ->
                            val isSelected = uiState.selectedPreset == preset
                            val containerColor = if (isSelected) SafetyOrange else MaterialTheme.colorScheme.surface
                            val borderColor = if (isSelected) SafetyOrange else MaterialTheme.colorScheme.outlineVariant
                            val textColor = if (isSelected) Color.White else MaterialTheme.colorScheme.onSurface

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(containerColor)
                                    .border(
                                        width = 1.dp,
                                        color = borderColor,
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .clickable { viewModel.applyPreset(preset) }
                                    .padding(vertical = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = preset.displayName,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = textColor,
                                    fontSize = 11.sp
                                )
                            }
                        }
                    }
                }
            }

            // Executive Summary Card
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .shadow(4.dp, RoundedCornerShape(18.dp)),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isDark) DarkSurfaceCard else Slate900
                    ),
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, if (isDark) DarkSurfaceBorder else Color.Transparent)
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "PERIOD AUDIT PERFORMANCE",
                                style = MaterialTheme.typography.labelSmall,
                                color = Slate400,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(end = 8.dp)
                            )
                            val badge = ComplianceLabels.periodBadge(uiState.totalInspections, uiState.passedCount)
                            val badgeContainer = when (badge.tone) {
                                ComplianceLabels.Tone.PASSED -> StatusPassedContainerDark
                                ComplianceLabels.Tone.DEFICIENT -> StatusDeficientContainerDark
                                ComplianceLabels.Tone.NEUTRAL -> Slate800
                            }
                            val badgeBorder = when (badge.tone) {
                                ComplianceLabels.Tone.PASSED -> StatusPassedBorderDark
                                ComplianceLabels.Tone.DEFICIENT -> StatusDeficientBorderDark
                                ComplianceLabels.Tone.NEUTRAL -> Slate600
                            }
                            val badgeText = when (badge.tone) {
                                ComplianceLabels.Tone.PASSED -> StatusPassedTextDark
                                ComplianceLabels.Tone.DEFICIENT -> StatusDeficientTextDark
                                ComplianceLabels.Tone.NEUTRAL -> Slate300
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(badgeContainer)
                                    .border(1.dp, badgeBorder, RoundedCornerShape(16.dp))
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = badge.rateText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = badgeText,
                                    fontSize = 9.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = uiState.totalInspections.toString(),
                                    style = MaterialTheme.typography.headlineMedium,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White
                                )
                                Text("Total Records", style = MaterialTheme.typography.labelSmall, color = Slate400)
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = uiState.passedCount.toString(),
                                    style = MaterialTheme.typography.headlineMedium,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = StatusPassedLight
                                )
                                Text("Passed", style = MaterialTheme.typography.labelSmall, color = Slate400)
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = uiState.deficientCount.toString(),
                                    style = MaterialTheme.typography.headlineMedium,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = StatusDeficientLight
                                )
                                Text("Deficiencies", style = MaterialTheme.typography.labelSmall, color = Slate400)
                            }
                        }
                    }
                }
            }

            // Report Header Profile Info
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isDark) DarkSurfaceCard else Color(0xFFE0F2FE)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Default.Business, contentDescription = null, tint = TechBlue, modifier = Modifier.size(20.dp))
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                val company = uiState.profile?.companyName?.takeIf { it.isNotBlank() } ?: "Commercial Safety Compliance"
                                val inspector = uiState.profile?.inspectorName?.takeIf { it.isNotBlank() } ?: "Not specified"
                                val cert = uiState.profile?.certificationNumber?.takeIf { it.isNotBlank() } ?: "N/A"
                                Text(
                                    text = company,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Inspector: $inspector (Cert: $cert)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        TextButton(onClick = onNavigateToProfile) {
                            Text(
                                text = "Edit",
                                fontWeight = FontWeight.Bold,
                                color = SafetyOrange,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }

            // PDF Action or Generated Card
            item {
                val generatedPdfFile = uiState.generatedPdfFile
            if (generatedPdfFile != null) {
                    val pdfFile = generatedPdfFile
                    val statusTheme = getComplianceStatusColors("PASSED", isDark = isDark)
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .shadow(3.dp, RoundedCornerShape(16.dp)),
                        colors = CardDefaults.cardColors(containerColor = statusTheme.container),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, statusTheme.border)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(statusTheme.accent),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column {
                                    Text(
                                        text = "Inspection PDF Ready",
                                        fontWeight = FontWeight.Bold,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = statusTheme.text
                                    )
                                    Text(
                                        text = "${pdfFile.name} • ${pdfFile.length() / 1024} KB",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = statusTheme.text.copy(alpha = 0.8f),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                val shareLocked = billingRepository != null && !canShare
                                Button(
                                    onClick = {
                                        if (shareLocked) {
                                            showPaywall = true
                                        } else {
                                            sharePdf(context, pdfFile)
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = SafetyOrange),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Icon(
                                        imageVector = if (shareLocked) Icons.Default.Lock else Icons.Default.Share,
                                        contentDescription = if (shareLocked) "Share PDF (Pro required)" else null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (shareLocked) "Share PDF (Pro)" else "Share PDF",
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                OutlinedButton(
                                    onClick = { viewPdf(context, pdfFile, allowShareFallback = canShare) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("View File", fontWeight = FontWeight.SemiBold, maxLines = 1)
                                }
                            }
                        }
                    }
                } else {
                    Button(
                        onClick = viewModel::generatePdf,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 54.dp)
                            .shadow(4.dp, RoundedCornerShape(14.dp)),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = SafetyOrange),
                        enabled = !uiState.isGeneratingPdf && uiState.recordsWithEquipment.isNotEmpty()
                    ) {
                        if (uiState.isGeneratingPdf) {
                            CircularProgressIndicator(color = Color.White, modifier = Modifier.size(24.dp))
                        } else {
                            Icon(imageVector = Icons.Default.PictureAsPdf, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Generate Signed PDF (${uiState.recordsWithEquipment.size} Items)",
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Inspected Items Heading
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Audit Entries in Selected Range",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    Text(
                        text = "${uiState.recordsWithEquipment.size} Records",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            // Inspected Records List
            if (uiState.recordsWithEquipment.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(Icons.Default.EventBusy, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(36.dp))
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = "No inspection records logged in this timeframe.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(
                    items = uiState.recordsWithEquipment,
                    key = { "${it.first.id}_${it.second.id}" }
                ) { (equipment, record) ->
                    val isRecordPassed = record.overallStatus.equals("PASSED", ignoreCase = true)
                    val recordColors = getComplianceStatusColors(record.overallStatus, isDark = isDark)

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .shadow(1.dp, RoundedCornerShape(12.dp)),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(if (isDark) DarkSurfaceCard else Slate900)
                                            .border(1.dp, if (isDark) DarkSurfaceBorder else Color.Transparent, RoundedCornerShape(4.dp))
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = equipment.tagId,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = equipment.equipmentType,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = equipment.locationDescription,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Default.Event,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(12.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "Date Stamp: ${timeFormat.format(Date(record.timestamp))}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontSize = 11.sp
                                    )
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(recordColors.container)
                                    .border(1.dp, recordColors.border, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = if (isRecordPassed) "PASSED" else "DEFICIENT",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = recordColors.text,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(72.dp))
            }
        }
    }

    if (showPaywall && billingRepository != null) {
        PaywallBottomSheet(
            onDismissRequest = { showPaywall = false },
            userRole = userRole,
            currentTier = paywallStatus.tier,
            effectiveTier = paywallStatus.effectiveTier,
            paymentStatus = paywallStatus.paymentStatus,
            initialEnterpriseSeats = enterpriseSeats,
            canMutate = canMutate,
            onSelectTier = { tier, seats ->
                if (!canMutate) return@PaywallBottomSheet false
                // Direct tier grants are test-build simulations only; release purchases go
                // through Play Billing (onLaunchBilling) and server verification. The sheet
                // closes itself only after a successful launch (failed launch keeps it open).
                if (TestControls.isEnabled) {
                    billingRepository.setTier(tier)
                    if (tier == SubscriptionTier.ENTERPRISE) {
                        billingRepository.setEnterpriseSeats(seats)
                    }
                }
                true
            },
            onLaunchBilling = { act, tier, seats ->
                if (!canMutate) return@PaywallBottomSheet false
                // Debug builds treat the local simulation fallback as success.
                billingRepository.launchBillingFlow(act, tier, seats) || TestControls.isEnabled
            },
            onCancelSubscription = { if (canMutate && TestControls.isEnabled) billingRepository.cancelSubscription() },
            onReactivateSubscription = { if (canMutate) billingRepository.reactivateSubscription() },
            onSimulatePaymentFailed = { if (canMutate && TestControls.isEnabled) billingRepository.markPaymentFailed() },
            onSimulatePaymentSuccess = { if (canMutate && TestControls.isEnabled) billingRepository.reactivateSubscription() }
        )
    }
}

private fun sharePdf(context: Context, pdfFile: File) {
    try {
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, pdfFile)

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "SafetyLog Inspection Report")
            putExtra(Intent.EXTRA_TEXT, "Attached is a signed inspection report generated by SafetyLog.")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val chooser = Intent.createChooser(sendIntent, "Share Inspection Report")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    } catch (e: Exception) {
        Toast.makeText(context, "Unable to share: ${e.message}", Toast.LENGTH_SHORT).show()
    }
}

private fun viewPdf(context: Context, pdfFile: File, allowShareFallback: Boolean = true) {
    try {
        val authority = "${context.packageName}.fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, pdfFile)

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        context.startActivity(viewIntent)
    } catch (_: Exception) {
        // Sharing is a paid capability: a free user must not bypass the paywall via the
        // view-failure fallback.
        if (allowShareFallback) {
            sharePdf(context, pdfFile)
        } else {
            Toast.makeText(context, "No PDF viewer available on this device", Toast.LENGTH_SHORT).show()
        }
    }
}

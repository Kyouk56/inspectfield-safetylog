package com.safetylog.app.ui.settings

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.safetylog.app.data.AccountDataManager
import com.safetylog.app.data.ClearLocalDataResult
import com.safetylog.app.data.auth.AccountDeletionOutcome
import com.safetylog.app.ui.theme.*
import kotlinx.coroutines.launch

/**
 * "Account & Data" card: local vault reset and server account deletion, matching the
 * published privacy policy labels ("Clear Local Data" / "Delete Account & Data").
 */
@Composable
internal fun SettingsAccountDataCard(
    accountDataManager: AccountDataManager?,
    isSignedIn: Boolean,
    onClearedLocalData: () -> Unit,
    onAccountDeleted: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var showClearDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var isClearing by remember { mutableStateOf(false) }
    var isDeleting by remember { mutableStateOf(false) }
    var resultMessage by remember { mutableStateOf<String?>(null) }
    var resultIsError by remember { mutableStateOf(false) }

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
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(StatusDeficient.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Storage,
                        contentDescription = null,
                        tint = StatusDeficient,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Account & Data",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Clear this device or delete your account and data",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = "Clear Local Data erases equipment, inspections, signatures/photos, profile and " +
                    "cached credentials/team data on this device only (server account data is kept). " +
                    "Delete Account & Data also deletes your server account. Sign Out is available in " +
                    "Profile and the dashboard account menu.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 17.sp
            )

            OutlinedButton(
                onClick = {
                    if (!isClearing && !isDeleting) showClearDialog = true
                },
                enabled = !isClearing && !isDeleting,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("account_clear_local_data"),
                shape = RoundedCornerShape(10.dp)
            ) {
                if (isClearing) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Clearing…", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                } else {
                    Icon(Icons.Default.Storage, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Clear Local Data", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }

            Button(
                onClick = {
                    if (isClearing || isDeleting) return@Button
                    if (!isSignedIn) {
                        resultIsError = true
                        resultMessage = AccountDataPolicy.SIGN_IN_REQUIRED_MESSAGE
                        Toast.makeText(
                            context,
                            "Sign in first to delete your server account",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        showDeleteDialog = true
                    }
                },
                enabled = !isClearing && !isDeleting,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("account_delete_account"),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = StatusDeficient)
            ) {
                if (isDeleting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Deleting…", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                } else {
                    Icon(
                        Icons.Default.DeleteForever,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = Color.White
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        "Delete Account & Data",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }

            resultMessage?.let { message ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (resultIsError) {
                        StatusDeficient.copy(alpha = 0.12f)
                    } else {
                        StatusPassed.copy(alpha = 0.12f)
                    },
                    border = BorderStroke(1.dp, if (resultIsError) StatusDeficient else StatusPassed),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { if (!isClearing) showClearDialog = false },
            icon = { Icon(Icons.Default.Storage, contentDescription = null, tint = StatusDeficient) },
            title = { Text(AccountDataPolicy.CLEAR_LOCAL_CONFIRM_TITLE, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = AccountDataPolicy.CLEAR_LOCAL_CONFIRM_BODY,
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (isClearing) return@Button
                        val manager = accountDataManager
                        if (manager == null) {
                            isClearing = false
                            showClearDialog = false
                            resultIsError = true
                            resultMessage = AccountDataPolicy.CLEAR_LOCAL_FAILURE
                            return@Button
                        }
                        isClearing = true
                        resultMessage = null
                        coroutineScope.launch {
                            val result = try {
                                manager.clearLocalData()
                            } catch (e: Exception) {
                                ClearLocalDataResult(success = false, failures = listOf("unexpected error"))
                            }
                            val ok = result.success
                            isClearing = false
                            showClearDialog = false
                            resultIsError = !ok
                            resultMessage = AccountDataPolicy.clearLocalMessage(result)
                            if (ok) {
                                Toast.makeText(
                                    context,
                                    AccountDataPolicy.CLEAR_LOCAL_SUCCESS,
                                    Toast.LENGTH_LONG
                                ).show()
                                // clearLocalData() signs out and empties the local vault; return
                                // to the dashboard so the cleared state is shown immediately.
                                onClearedLocalData()
                            }
                        }
                    },
                    enabled = !isClearing,
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDeficient)
                ) {
                    if (isClearing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Clearing…")
                    } else {
                        Text("Clear Local Data")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }, enabled = !isClearing) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { if (!isDeleting) showDeleteDialog = false },
            icon = { Icon(Icons.Default.DeleteForever, contentDescription = null, tint = StatusDeficient) },
            title = { Text(AccountDataPolicy.DELETE_ACCOUNT_CONFIRM_TITLE, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = AccountDataPolicy.DELETE_ACCOUNT_CONFIRM_BODY,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (!isSignedIn) {
                        Text(
                            text = AccountDataPolicy.SIGN_IN_REQUIRED_MESSAGE,
                            style = MaterialTheme.typography.bodySmall,
                            color = StatusDeficient
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (isDeleting) return@Button
                        val manager = accountDataManager
                        if (manager == null) {
                            showDeleteDialog = false
                            resultIsError = true
                            resultMessage = AccountDataPolicy.accountDeletionResult(
                                AccountDeletionOutcome.InvalidResponse("Account data manager is unavailable")
                            ).message
                            return@Button
                        }
                        isDeleting = true
                        resultMessage = null
                        coroutineScope.launch {
                            val combined = try {
                                manager.deleteAccountAndClearLocalData()
                            } catch (e: Exception) {
                                com.safetylog.app.data.AccountDeletionAndClearResult(
                                    AccountDeletionOutcome.InvalidResponse(e.message ?: "Unexpected error"),
                                    null
                                )
                            }
                            val result = AccountDataPolicy.accountDeletionResult(combined)
                            isDeleting = false
                            showDeleteDialog = false
                            resultIsError = !result.success
                            resultMessage = result.message
                            Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                            if (result.success) {
                                onAccountDeleted()
                            }
                        }
                    },
                    enabled = !isDeleting && isSignedIn,
                    colors = ButtonDefaults.buttonColors(containerColor = StatusDeficient)
                ) {
                    if (isDeleting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Deleting…")
                    } else {
                        Text("Delete Account & Data")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }, enabled = !isDeleting) {
                    Text("Cancel")
                }
            }
        )
    }
}

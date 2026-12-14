package com.automate.ui.dashboard

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.automate.engine.JobApplyBridge
import com.automate.ui.theme.StatusGreen
import com.automate.ui.theme.StatusRed
import com.automate.ui.theme.StatusYellow
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    onNavigateToTaskEditor: (Long) -> Unit,
    onNavigateToGeofenceManager: () -> Unit,
    onNavigateToAccounts: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToMetroTicket: () -> Unit,
    onNavigateToVoice: () -> Unit,
    onNavigateToRegularization: () -> Unit,
    viewModel: DashboardViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("AutoMate") },
                actions = {
                    IconButton(onClick = onNavigateToSettings) {
                        Icon(Icons.Default.Settings, "Settings")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { onNavigateToTaskEditor(-1) }) {
                Icon(Icons.Default.Add, "Add Task")
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Status Card
            item {
                StatusCard(
                    isGeofenceEnabled = uiState.isGeofenceEnabled,
                    isArmed = uiState.isArmed,
                    isClockedIn = uiState.isClockedIn,
                    attendanceStatusText = uiState.attendanceStatusText
                )
            }

            // Job Apply Engine Card (Lead sharing & verification status)
            item {
                val jobStatus by JobApplyBridge.status.collectAsState()
                val jobScope = rememberCoroutineScope()
                var showAddLeadDialog by remember { mutableStateOf(false) }
                var showServerDialog by remember { mutableStateOf(false) }

                LaunchedEffect(Unit) {
                    JobApplyBridge.pollAndNotify(context)
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = if (jobStatus.needsHuman)
                            MaterialTheme.colorScheme.errorContainer
                        else
                            MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Job Apply Engine",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (jobStatus.needsHuman) "VERIFY NEEDED"
                                else if (jobStatus.connected) "ONLINE (${jobStatus.totalApplied})"
                                else "OFFLINE",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (jobStatus.needsHuman) StatusRed
                                else if (jobStatus.connected) StatusGreen
                                else StatusYellow,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Text(
                            text = if (jobStatus.needsHuman) jobStatus.humanPrompt
                            else "${jobStatus.statusText} • Queued Leads: ${jobStatus.queuedLeads}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { showAddLeadDialog = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Add Lead")
                            }
                            Button(
                                onClick = {
                                    jobScope.launch {
                                        if (jobStatus.isEngineRunning) {
                                            JobApplyBridge.stopEngine(context)
                                        } else {
                                            JobApplyBridge.startEngine(context)
                                        }
                                    }
                                }
                            ) {
                                Text(if (jobStatus.isEngineRunning) "Stop" else "Start")
                            }
                            if (jobStatus.needsHuman) {
                                OutlinedButton(
                                    onClick = { JobApplyBridge.requestOpenVerificationDialog() }
                                ) {
                                    Text("Verify")
                                }
                            }
                            OutlinedButton(
                                onClick = { showServerDialog = true }
                            ) {
                                Text("Server")
                            }
                            OutlinedButton(
                                onClick = { jobScope.launch { JobApplyBridge.pollAndNotify(context) } }
                            ) {
                                Text("Sync")
                            }
                        }
                    }
                }

                if (showAddLeadDialog) {
                    var leadUrl by remember { mutableStateOf("") }
                    var leadRole by remember { mutableStateOf("") }
                    AlertDialog(
                        onDismissRequest = { showAddLeadDialog = false },
                        title = { Text("Send Job Lead to Engine") },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = leadUrl,
                                    onValueChange = { leadUrl = it },
                                    label = { Text("Job URL (https://...)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = leadRole,
                                    onValueChange = { leadRole = it },
                                    label = { Text("Role Hint (optional)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        },
                        confirmButton = {
                            Button(onClick = {
                                if (leadUrl.isNotBlank()) {
                                    jobScope.launch {
                                        val (ok, msg) = JobApplyBridge.submitLead(context, leadUrl, leadRole)
                                        Toast.makeText(context, if (ok) "Lead queued ($msg)" else "Failed: $msg", Toast.LENGTH_SHORT).show()
                                        if (ok) {
                                            showAddLeadDialog = false
                                            JobApplyBridge.pollAndNotify(context)
                                        }
                                    }
                                }
                            }) { Text("Queue & Apply") }
                        },
                        dismissButton = {
                            TextButton(onClick = { showAddLeadDialog = false }) { Text("Cancel") }
                        }
                    )
                }

                if (showServerDialog) {
                    var srvUrl by remember { mutableStateOf(JobApplyBridge.getServerUrl(context)) }
                    AlertDialog(
                        onDismissRequest = { showServerDialog = false },
                        title = { Text("Job Engine Server URL") },
                        text = {
                            OutlinedTextField(
                                value = srvUrl,
                                onValueChange = { srvUrl = it },
                                label = { Text("Base URL (Tailscale or Cloud)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        },
                        confirmButton = {
                            Button(onClick = {
                                JobApplyBridge.setServerUrl(context, srvUrl)
                                showServerDialog = false
                                jobScope.launch { JobApplyBridge.pollAndNotify(context) }
                            }) { Text("Save") }
                        },
                        dismissButton = {
                            TextButton(onClick = { showServerDialog = false }) { Text("Cancel") }
                        }
                    )
                }
            }

            // Quick Actions
            item {
                Text(
                    "Quick Actions",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FullWidthActionButton(
                        modifier = Modifier.weight(1f),
                        icon = if (uiState.isArmed && !uiState.isWorkFromHome) Icons.Default.Stop else Icons.Default.Business,
                        label = if (uiState.isArmed && !uiState.isWorkFromHome) "Not going" else "Office",
                        isArmed = uiState.isArmed && !uiState.isWorkFromHome,
                        onClick = { viewModel.setArmedForToday(!uiState.isArmed) }
                    )
                    FullWidthActionButton(
                        modifier = Modifier.weight(1f),
                        icon = if (uiState.isWorkFromHome) Icons.Default.CheckCircle else Icons.Default.Home,
                        label = if (uiState.isWorkFromHome) "WFH Active" else "Work From Home",
                        isArmed = uiState.isWorkFromHome,
                        onClick = { viewModel.startWorkFromHome() }
                    )
                }
            }

            // Voice Assistant Hero Card
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onNavigateToVoice),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Default.Mic,
                                    contentDescription = "Voice Assistant",
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Voice Assistant",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                "Ask anything: timesheets, metro booking, WFH, status",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                            )
                        }
                    }
                }
            }

            // Attendance regularization: review the 7-day window and apply.
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onNavigateToRegularization),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Default.EventAvailable,
                                    contentDescription = "Regularization",
                                    tint = MaterialTheme.colorScheme.onSecondary,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Regularization (7-day window)",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                "Review absent / half days and apply before the window closes",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QuickActionButton(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Default.LocationOn,
                        label = "Locations",
                        onClick = onNavigateToGeofenceManager
                    )
                    QuickActionButton(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Default.ConfirmationNumber,
                        label = "Metro Ticket",
                        onClick = { viewModel.startMetroTicketBooking() },
                        onLongClick = onNavigateToMetroTicket
                    )
                    QuickActionButton(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Default.CloudUpload,
                        label = "Fill Timesheet",
                        onClick = { viewModel.startFillTimesheet() }
                    )
                }
            }

            // Timesheet pipeline mode: dry run (nothing written) or live (fills and
            // saves the weeks as drafts in the portal; submitting stays a separate,
            // explicit action).
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Timesheet dry run", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                if (uiState.isPipelineDry) {
                                    "Preview only — nothing is written to the portal"
                                } else {
                                    "Live — hours are filled and saved as drafts for your review"
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Switch(
                            checked = uiState.isPipelineDry,
                            onCheckedChange = { viewModel.setPipelineDry(it) }
                        )
                    }
                }
            }

            // Live arrival map (Picture-in-Picture). Opening it from the dashboard
            // also proves the mini-map works.
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QuickActionButton(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Default.Map,
                        label = "Live Map",
                        onClick = { viewModel.openLiveMap() }
                    )
                    QuickActionButton(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Default.Layers,
                        label = "Pop-up Permission",
                        onClick = { viewModel.requestOverlayPermission() }
                    )
                }
            }

            // Tasks Section
            item {
                Text(
                    "Tasks",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (uiState.tasks.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Text(
                            "No tasks configured. Tap + to create one.",
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }

            items(uiState.tasks) { task ->
                TaskCard(
                    name = task.name,
                    isEnabled = task.isEnabled,
                    triggerDescription = task.triggerDescription,
                    actionSummary = task.actionSummary,
                    lastRun = task.lastRunDescription,
                    onClick = { onNavigateToTaskEditor(task.id) },
                    onToggle = { viewModel.toggleTask(task.id) }
                )
            }

            // Geofence Locations
            item {
                Text(
                    "Locations",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            items(uiState.locations) { location ->
                LocationCard(
                    name = location.name,
                    radius = location.radiusMeters,
                    isActive = location.isActive
                )
            }

            // Spacer for FAB
            item { Spacer(modifier = Modifier.height(80.dp)) }
        }
    }

    uiState.fillReview?.let { review ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissFillReview() },
            title = { Text(if (review.dry) "Timesheet preview (dry run)" else "Timesheet saved - review") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    if (review.lines.isEmpty()) {
                        Text(review.detail, style = MaterialTheme.typography.bodySmall)
                    }
                    review.lines.forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.submitAllTimesheets() },
                    enabled = !uiState.isSubmitting && !review.dry
                ) {
                    Text(
                        when {
                            uiState.isSubmitting -> "Submitting..."
                            review.dry -> "Dry run - nothing to submit"
                            else -> "Submit All"
                        }
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissFillReview() }) {
                    Text("Close")
                }
            }
        )
    }

    // In-App Pop-Up Dialog for Time-Out "Are you about to leave?" prompt
    if (uiState.pendingPrompt == "TIMEOUT") {
        AlertDialog(
            onDismissRequest = { /* wait for user input */ },
            icon = { Icon(Icons.Default.DirectionsWalk, contentDescription = null) },
            title = {
                Text(
                    if (uiState.timeoutIsFirst) "Are you about to leave?"
                    else "Shift Complete: Ready to leave?"
                )
            },
            text = {
                val endTarget = if (uiState.timeoutTargetClock.isNotBlank()) " (shift ends at ${uiState.timeoutTargetClock})" else ""
                Text(
                    if (uiState.timeoutIsFirst)
                        "30 minutes remaining before shift completion$endTarget. Are you about to leave?"
                    else
                        "Shift completed$endTarget. Are you going to leave now?"
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.respondTimeOut(true) }
                ) {
                    Text("Yes, I am leaving")
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { viewModel.respondTimeOut(false) }
                ) {
                    Text("No, still working")
                }
            }
        )
    }

    // In-App Pop-Up Dialog for Morning Briefing & Attendance Choice
    if (uiState.pendingPrompt == "MORNING") {
        AlertDialog(
            onDismissRequest = { /* wait for user input */ },
            icon = { Icon(Icons.Default.WbSunny, contentDescription = null) },
            title = { Text("Going to work today?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (uiState.pendingPromptNotice.isNotBlank()) {
                        Text(
                            uiState.pendingPromptNotice,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text("Are you going to the office today, working from home, or taking the day off?")
                }
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Button(
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                        onClick = { viewModel.respondMorning(com.automate.engine.TaskRunner.MorningChoice.OFFICE) }
                    ) {
                        Text("Office", maxLines = 1)
                    }
                    FilledTonalButton(
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                        onClick = { viewModel.respondMorning(com.automate.engine.TaskRunner.MorningChoice.WFH) }
                    ) {
                        Text("WFH", maxLines = 1)
                    }
                    OutlinedButton(
                        modifier = Modifier.weight(1.2f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                        onClick = { viewModel.respondMorning(com.automate.engine.TaskRunner.MorningChoice.HOME) }
                    ) {
                        Text("Stay Home", maxLines = 1)
                    }
                }
            }
        )
    }

    // In-App Pop-Up Dialog for Metro QR Ticket Display
    if (uiState.pendingPrompt.startsWith("METRO_")) {
        val mode = when (uiState.pendingPrompt) {
            "METRO_OUTWARD_EXIT" -> "EXIT"
            "METRO_RETURN" -> "RETURN"
            else -> "ENTRY"
        }
        val qrTitle = when (mode) {
            "EXIT" -> "🚇 Azad Nagar Exit Scan"
            "RETURN" -> "🚇 Return Journey (Azad Nagar → Andheri)"
            else -> "🚇 Outward Journey (Andheri → Azad Nagar)"
        }
        val qrSubtitle = when (mode) {
            "EXIT" -> "3-minute transit completed. Scan at the destination exit turnstile."
            "RETURN" -> "Movement detected after shift completion. Scan at Azad Nagar entry turnstile."
            else -> "Scan this QR code at Andheri station entry turnstile."
        }

        AlertDialog(
            onDismissRequest = { viewModel.dismissMetroQr() },
            icon = { Icon(Icons.Default.ConfirmationNumber, contentDescription = null) },
            title = {
                Text(
                    text = qrTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = qrSubtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )

                    Box(
                        modifier = Modifier
                            .size(240.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White)
                            .padding(12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (uiState.qrBitmap != null) {
                            Image(
                                bitmap = uiState.qrBitmap!!.asImageBitmap(),
                                contentDescription = "Metro QR Code",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit
                            )
                        } else {
                            Text(
                                text = "Loading ticket QR...",
                                color = Color.Black,
                                fontSize = 14.sp
                            )
                        }
                    }
                }
            },
            confirmButton = {
                when (mode) {
                    "EXIT" -> {
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { viewModel.onMetroExitScanned() }
                        ) {
                            Text("🏁 Exit Scanned (Journey Complete)")
                        }
                    }
                    "RETURN" -> {
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { viewModel.onMetroReturnScanned() }
                        ) {
                            Text("✅ Return Scanned")
                        }
                    }
                    else -> {
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { viewModel.onMetroEntryScanned() }
                        ) {
                            Text("✅ I Have Scanned at Entry")
                        }
                    }
                }
            },
            dismissButton = {
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { viewModel.dismissMetroQr() }
                ) {
                    Text("Dismiss (Keep on Watch / Notification)")
                }
            }
        )
    }
}

@Composable
fun StatusCard(
    isGeofenceEnabled: Boolean,
    isArmed: Boolean,
    isClockedIn: Boolean = false,
    attendanceStatusText: String = "Not Clocked In"
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                "System Status",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))

            StatusRow(
                label = "Beehive Attendance",
                isEnabled = isClockedIn,
                statusText = attendanceStatusText
            )
            StatusRow(
                label = "Direct REST Engine",
                isEnabled = true,
                statusText = "Headless API Active"
            )
            StatusRow(
                label = "Location Tracking",
                isEnabled = isGeofenceEnabled
            )
            StatusRow(
                label = "Armed for Check-in",
                isEnabled = isArmed
            )
        }
    }
}

@Composable
fun StatusRow(
    label: String,
    isEnabled: Boolean,
    statusText: String? = null,
    onClick: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.padding(vertical = 4.dp) else Modifier),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (statusText != null) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isEnabled) StatusGreen else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = if (isEnabled) Icons.Default.CheckCircle else Icons.Default.Cancel,
                contentDescription = null,
                tint = if (isEnabled) StatusGreen else StatusRed,
                modifier = Modifier.size(20.dp)
            )
            if (onClick != null && !isEnabled) {
                TextButton(onClick = onClick) {
                    Text("Enable")
                }
            }
        }
    }
}

@Composable
fun FullWidthActionButton(
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    isArmed: Boolean,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp),
        shape = RoundedCornerShape(14.dp),
        colors = if (isArmed) {
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer
            )
        } else {
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary
            )
        }
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun QuickActionButton(
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(
            onClick = onClick,
            onLongClick = onLongClick
        )
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Surface(
        modifier = modifier.then(clickModifier),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shadowElevation = 1.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 14.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
        }
    }
}

@Composable
fun TaskCard(
    name: String,
    isEnabled: Boolean,
    triggerDescription: String,
    actionSummary: String?,
    lastRun: String?,
    onClick: () -> Unit,
    onToggle: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(name, fontWeight = FontWeight.Bold)
                    Text(
                        triggerDescription,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (actionSummary != null) {
                        Text(
                            actionSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (lastRun != null) {
                        Text(
                            "Last used: $lastRun",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Switch(checked = isEnabled, onCheckedChange = { onToggle() })
            }
        }
    }
}

@Composable
fun LocationCard(name: String, radius: Float, isActive: Boolean) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(name, fontWeight = FontWeight.Bold)
                Text(
                    "Radius: ${radius.toInt()}m",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = if (isActive) Icons.Default.CheckCircle else Icons.Default.LocationOff,
                contentDescription = null,
                tint = if (isActive) StatusGreen else StatusRed
            )
        }
    }
}

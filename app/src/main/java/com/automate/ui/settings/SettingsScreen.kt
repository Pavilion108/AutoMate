package com.automate.ui.settings

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onNavigateBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    var showWorkHoursDialog by remember { mutableStateOf(false) }
    var showMorningTimeDialog by remember { mutableStateOf(false) }
    var showGeofenceRadiusDialog by remember { mutableStateOf(false) }
    var showExitDistanceDialog by remember { mutableStateOf(false) }
    var showMetroPromptDelayDialog by remember { mutableStateOf(false) }
    var showGithubTokenDialog by remember { mutableStateOf(false) }
    var showTracePathDialog by remember { mutableStateOf(false) }
    var showScreenLockPinDialog by remember { mutableStateOf(false) }
    var showBeehiveLoginDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.Default.ArrowBack, "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            Text(
                "System",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(16.dp)
            )

            ListItem(
                headlineContent = { Text("Direct REST API") },
                supportingContent = { Text("Active — headless punches directly to Beehive HRMS") },
                leadingContent = { Icon(Icons.Default.CloudDone, null) }
            )

            HorizontalDivider()

            ListItem(
                headlineContent = { Text("Work Hours") },
                supportingContent = { Text("${uiState.workHours} hours") },
                leadingContent = { Icon(Icons.Default.Schedule, null) }
            )
            TextButton(
                onClick = { showWorkHoursDialog = true },
                modifier = Modifier.padding(start = 72.dp)
            ) { Text("Change") }

            HorizontalDivider()

            ListItem(
                headlineContent = { Text("Screen Lock PIN") },
                supportingContent = {
                    val pin = uiState.screenLockPin
                    Text(if (pin.isBlank()) "Not set — screen will not auto-unlock on location triggers" else "Saved (••••)")
                },
                leadingContent = { Icon(Icons.Default.Lock, null) }
            )
            TextButton(
                onClick = { showScreenLockPinDialog = true },
                modifier = Modifier.padding(start = 72.dp)
            ) { Text(if (uiState.screenLockPin.isBlank()) "Set PIN" else "Change PIN") }

            HorizontalDivider()

            ListItem(
                headlineContent = { Text("Beehive Punch Engine") },
                supportingContent = {
                    Text("Direct REST API (~300ms, screen stays off or locked)")
                },
                leadingContent = { Icon(Icons.Default.Bolt, null) }
            )

            HorizontalDivider()

            Text(
                "Beehive Account",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(16.dp)
            )

            ListItem(
                headlineContent = { Text("Employee Login") },
                supportingContent = {
                    val user = uiState.beehiveUser
                    Text(
                        if (user.isBlank()) "Not set — timesheets and punches use the default account"
                        else "$user (password saved)"
                    )
                },
                leadingContent = { Icon(Icons.Default.Person, null) }
            )
            TextButton(
                onClick = { showBeehiveLoginDialog = true },
                modifier = Modifier.padding(start = 72.dp)
            ) { Text(if (uiState.beehiveUser.isBlank()) "Set Login" else "Change Login") }

            HorizontalDivider()

            Text(
                "Notifications",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(16.dp)
            )

            ListItem(
                headlineContent = { Text("Morning Prompt") },
                supportingContent = {
                    val h = uiState.morningHour
                    val m = uiState.morningMinute
                    val period = if (h < 12) "AM" else "PM"
                    val displayH = when { h == 0 -> 12; h > 12 -> h - 12; else -> h }
                    Text("Daily at $displayH:${String.format("%02d", m)} $period, Mon-Fri")
                },
                leadingContent = { Icon(Icons.Default.Alarm, null) },
                trailingContent = {
                    Switch(
                        checked = uiState.morningPromptEnabled,
                        onCheckedChange = { viewModel.toggleMorningPrompt() }
                    )
                }
            )
            TextButton(
                onClick = { showMorningTimeDialog = true },
                modifier = Modifier.padding(start = 72.dp)
            ) { Text("Change Time") }

            HorizontalDivider()

            // Metro Prompt
            ListItem(
                headlineContent = { Text("Metro Ticket Prompt") },
                supportingContent = {
                    val delay = uiState.metroPromptDelayMinutes
                    Text("Ask $delay min after saying Yes to morning prompt")
                },
                leadingContent = { Icon(Icons.Default.Train, null) }
            )
            TextButton(
                onClick = { showMetroPromptDelayDialog = true },
                modifier = Modifier.padding(start = 72.dp)
            ) { Text("Change Delay") }

            HorizontalDivider()

            Text(
                "Location",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(16.dp)
            )

            ListItem(
                headlineContent = { Text("Geofence Radius") },
                supportingContent = { Text("${uiState.geofenceRadius.toInt()}m — applies to all saved locations") },
                leadingContent = { Icon(Icons.Default.LocationOn, null) }
            )
            TextButton(
                onClick = { showGeofenceRadiusDialog = true },
                modifier = Modifier.padding(start = 72.dp)
            ) { Text("Change") }

            ListItem(
                headlineContent = { Text("Exit Watch Distance") },
                supportingContent = { Text("${uiState.exitWatchDistance.toInt()}m exit radius from office location") },
                leadingContent = { Icon(Icons.Default.LocationOff, null) }
            )
            TextButton(
                onClick = { showExitDistanceDialog = true },
                modifier = Modifier.padding(start = 72.dp)
            ) { Text("Change") }

            HorizontalDivider()

            Text(
                "Codespace Pipeline",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(16.dp)
            )

            ListItem(
                headlineContent = { Text("GitHub Token") },
                supportingContent = {
                    val t = uiState.githubToken
                    Text(
                        if (t.isBlank()) "Not set - codespace must already be running"
                        else "Saved (${t.take(4)}...${t.takeLast(4)})"
                    )
                },
                leadingContent = { Icon(Icons.Default.Key, null) }
            )
            TextButton(
                onClick = { showGithubTokenDialog = true },
                modifier = Modifier.padding(start = 72.dp)
            ) { Text("Set Token") }

            HorizontalDivider()

            ListItem(
                headlineContent = { Text("Trace File Path") },
                supportingContent = { Text(uiState.traceFilePath) },
                leadingContent = { Icon(Icons.Default.Description, null) }
            )
            TextButton(
                onClick = { showTracePathDialog = true },
                modifier = Modifier.padding(start = 72.dp)
            ) { Text("Change") }

            HorizontalDivider()

            Text(
                "About",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(16.dp)
            )

            ListItem(
                headlineContent = { Text("AutoMate") },
                supportingContent = { Text("Version 2.3.0") },
                leadingContent = { Icon(Icons.Default.Info, null) }
            )
        }
    }

    if (showBeehiveLoginDialog) {
        BeehiveLoginDialog(
            initialUser = uiState.beehiveUser,
            initialPassword = uiState.beehivePassword,
            onConfirm = { user, password ->
                viewModel.setBeehiveCredentials(user, password)
                showBeehiveLoginDialog = false
            },
            onDismiss = { showBeehiveLoginDialog = false }
        )
    }

    if (showGithubTokenDialog) {
        TextInputDialog(
            title = "GitHub Token",
            initialValue = uiState.githubToken,
            onConfirm = { token ->
                viewModel.setGithubToken(token)
                showGithubTokenDialog = false
            },
            onDismiss = { showGithubTokenDialog = false }
        )
    }

    if (showTracePathDialog) {
        TextInputDialog(
            title = "Trace File Path",
            initialValue = uiState.traceFilePath,
            onConfirm = { path ->
                viewModel.setTraceFilePath(path)
                showTracePathDialog = false
            },
            onDismiss = { showTracePathDialog = false }
        )
    }

    if (showScreenLockPinDialog) {
        TextInputDialog(
            title = "Screen Lock PIN",
            initialValue = uiState.screenLockPin,
            isPassword = true,
            keyboardType = KeyboardType.NumberPassword,
            onConfirm = { pin ->
                viewModel.setScreenLockPin(pin)
                showScreenLockPinDialog = false
            },
            onDismiss = { showScreenLockPinDialog = false }
        )
    }

    if (showMorningTimeDialog) {
        SimpleTimePickerDialog(
            initialHour = uiState.morningHour,
            initialMinute = uiState.morningMinute,
            onConfirm = { hour, minute ->
                viewModel.setMorningTime(hour, minute)
                showMorningTimeDialog = false
            },
            onDismiss = { showMorningTimeDialog = false }
        )
    }

    if (showWorkHoursDialog) {
        SliderDialog(
            title = "Work Hours",
            initialValue = uiState.workHours,
            valueRange = 4f..12f,
            step = 0.5f,
            format = { "${it.toInt()} hours" },
            onConfirm = { viewModel.setWorkHours(it) },
            onDismiss = { showWorkHoursDialog = false }
        )
    }

    if (showGeofenceRadiusDialog) {
        SliderDialog(
            title = "Geofence Radius",
            initialValue = uiState.geofenceRadius,
            valueRange = 50f..1200f,
            step = 25f,
            format = { "${it.toInt()}m" },
            onConfirm = { viewModel.setGeofenceRadius(it) },
            onDismiss = { showGeofenceRadiusDialog = false }
        )
    }

    if (showExitDistanceDialog) {
        SliderDialog(
            title = "Exit Watch Distance",
            initialValue = uiState.exitWatchDistance,
            valueRange = 50f..1000f,
            step = 25f,
            format = { "${it.toInt()}m" },
            onConfirm = { viewModel.setExitWatchDistance(it) },
            onDismiss = { showExitDistanceDialog = false }
        )
    }

    if (showMetroPromptDelayDialog) {
        SliderDialog(
            title = "Metro Prompt Delay",
            initialValue = uiState.metroPromptDelayMinutes.toFloat(),
            valueRange = 15f..180f,
            step = 15f,
            format = { "${it.toInt()} min" },
            onConfirm = { viewModel.setMetroPromptDelay(it.toInt()) },
            onDismiss = { showMetroPromptDelayDialog = false }
        )
    }
}

@Composable
fun BeehiveLoginDialog(
    initialUser: String,
    initialPassword: String,
    onConfirm: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    var user by remember { mutableStateOf(initialUser) }
    var password by remember { mutableStateOf(initialPassword) }
    var reveal by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Beehive Login") },
        text = {
            Column {
                Text(
                    "Employee ID and password used to sign in to the Beehive portal. Stored only on this phone.",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = user,
                    onValueChange = { user = it },
                    singleLine = true,
                    label = { Text("Employee ID (e.g. E0099)") },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    label = { Text("Password") },
                    visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { reveal = !reveal }) {
                            Text(if (reveal) "Hide" else "Show")
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(user, password) },
                enabled = user.isNotBlank() && password.isNotBlank()
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun TextInputDialog(
    title: String,
    initialValue: String,
    isPassword: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var value by remember { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value) }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun SimpleTimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    onConfirm: (Int, Int) -> Unit,
    onDismiss: () -> Unit
) {
    var hour by remember { mutableIntStateOf(initialHour) }
    var minute by remember { mutableIntStateOf(initialMinute) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Morning Prompt Time") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "When should AutoMate ask if you're going to work?",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 16.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Hour selector
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        IconButton(onClick = { if (hour < 23) hour++ }) {
                            Icon(Icons.Default.KeyboardArrowUp, "Increase hour")
                        }
                        Text(
                            String.format("%02d", hour),
                            style = MaterialTheme.typography.headlineLarge,
                            fontWeight = FontWeight.Bold
                        )
                        IconButton(onClick = { if (hour > 0) hour-- }) {
                            Icon(Icons.Default.KeyboardArrowDown, "Decrease hour")
                        }
                        Text("Hour", style = MaterialTheme.typography.bodySmall)
                    }

                    Text(
                        ":",
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp)
                    )

                    // Minute selector
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        IconButton(onClick = { if (minute < 55) minute += 5 else minute = 0 }) {
                            Icon(Icons.Default.KeyboardArrowUp, "Increase minute")
                        }
                        Text(
                            String.format("%02d", minute),
                            style = MaterialTheme.typography.headlineLarge,
                            fontWeight = FontWeight.Bold
                        )
                        IconButton(onClick = { if (minute > 0) minute -= 5 else minute = 55 }) {
                            Icon(Icons.Default.KeyboardArrowDown, "Decrease minute")
                        }
                        Text("Minute", style = MaterialTheme.typography.bodySmall)
                    }

                    // AM/PM toggle
                    Column(
                        modifier = Modifier.padding(start = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        val isPM = hour >= 12
                        AssistChip(
                            onClick = {
                                hour = if (isPM) hour - 12 else hour + 12
                            },
                            label = { Text(if (isPM) "PM" else "AM") }
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(hour, minute) }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun SliderDialog(
    title: String,
    initialValue: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    step: Float,
    format: (Float) -> String,
    onConfirm: (Float) -> Unit,
    onDismiss: () -> Unit
) {
    var sliderValue by remember { mutableFloatStateOf(initialValue) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(
                    format(sliderValue),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 16.dp)
                )
                Slider(
                    value = sliderValue,
                    onValueChange = { sliderValue = it },
                    valueRange = valueRange,
                    steps = ((valueRange.endInclusive - valueRange.start) / step - 1).toInt(),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(format(valueRange.start), style = MaterialTheme.typography.bodySmall)
                    Text(format(valueRange.endInclusive), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(sliderValue); onDismiss() }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

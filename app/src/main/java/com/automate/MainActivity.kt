package com.automate

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.navigation.compose.rememberNavController
import com.automate.engine.JobApplyBridge
import com.automate.engine.KeepAliveService
import com.automate.engine.TaskRunner
import com.automate.engine.TriggerManager
import com.automate.ui.navigation.AppNavHost
import com.automate.ui.navigation.Screen
import com.automate.ui.theme.AutoMateTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var taskRunner: TaskRunner

    /** Set when the QS tile / app shortcut wants the Voice screen opened (and listening). */
    private var openVoiceRequest by mutableStateOf(false)

    /** Set when the regularization notification wants the review screen opened. */
    private var openRegularizationRequest by mutableStateOf(false)

    /** Set when the job verification notification is tapped or verification is requested. */
    private var showJobVerificationDialog by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.values.all { it }
        if (allGranted) {
            // Permissions granted, can proceed with location-based features
        }
        requestOverlayPermissionOnce()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestPermissions()

        setContent {
            AutoMateTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val navController = rememberNavController()
                    LaunchedEffect(openVoiceRequest) {
                        if (openVoiceRequest) {
                            navController.navigate(Screen.Voice.createRoute(auto = true))
                            openVoiceRequest = false
                        }
                    }
                    LaunchedEffect(openRegularizationRequest) {
                        if (openRegularizationRequest) {
                            navController.navigate(Screen.Regularization.route)
                            openRegularizationRequest = false
                        }
                    }
                    AppNavHost(navController = navController)

                    val jobStatus by JobApplyBridge.status.collectAsState()
                    val uiScope = rememberCoroutineScope()
                    val manualOpen by JobApplyBridge.manualOpenCounter.collectAsState()
                    var dismissedPrompt by remember { mutableStateOf<String?>(null) }
                    LaunchedEffect(manualOpen) {
                        if (manualOpen > 0) {
                            dismissedPrompt = null
                            showJobVerificationDialog = true
                        }
                    }
                    LaunchedEffect(jobStatus.needsHuman) {
                        if (!jobStatus.needsHuman) {
                            dismissedPrompt = null
                        }
                    }
                    val shouldShowVerification =
                        showJobVerificationDialog || (jobStatus.needsHuman && jobStatus.humanPrompt != dismissedPrompt)

                    if (shouldShowVerification) {
                        var otpInput by remember { mutableStateOf("") }
                        var isSubmitting by remember { mutableStateOf(false) }
                        AlertDialog(
                            onDismissRequest = {
                                dismissedPrompt = jobStatus.humanPrompt
                                showJobVerificationDialog = false
                            },
                            title = { Text("Job Verification Required") },
                            text = {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 420.dp)
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = jobStatus.humanPrompt.ifBlank { "Verification needed on the active job application." },
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    if (jobStatus.currentUrl.isNotBlank()) {
                                        Text(
                                            text = jobStatus.currentUrl,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    val bmp = jobStatus.screenshotBitmap
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp.asImageBitmap(),
                                            contentDescription = "Verification Screen",
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(210.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp)),
                                            contentScale = ContentScale.Fit
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(100.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "No live frame yet — tap Refresh View",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        TextButton(
                                            enabled = !isSubmitting,
                                            onClick = {
                                                uiScope.launch {
                                                    JobApplyBridge.pollAndNotify(this@MainActivity)
                                                    Toast.makeText(this@MainActivity, "View refreshed", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        ) {
                                            Text("Refresh View")
                                        }
                                    }
                                    OutlinedTextField(
                                        value = otpInput,
                                        onValueChange = { otpInput = it },
                                        label = { Text("Enter OTP / CAPTCHA / Answer") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            },
                            confirmButton = {
                                Button(
                                    enabled = !isSubmitting,
                                    onClick = {
                                        val valToSend = otpInput.trim()
                                        isSubmitting = true
                                        uiScope.launch {
                                            val ok = JobApplyBridge.submitHumanAction(
                                                this@MainActivity,
                                                if (valToSend.isNotEmpty()) "input" else "done",
                                                valToSend
                                            )
                                            isSubmitting = false
                                            Toast.makeText(
                                                this@MainActivity,
                                                if (ok) "Sent to Job Engine" else "Engine unreachable",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                            if (ok) {
                                                otpInput = ""
                                                dismissedPrompt = null
                                                showJobVerificationDialog = false
                                            }
                                        }
                                    }
                                ) {
                                    Text(if (isSubmitting) "Sending..." else if (otpInput.isNotBlank()) "Submit Code" else "Solved / Done")
                                }
                            },
                            dismissButton = {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(
                                        enabled = !isSubmitting,
                                        onClick = {
                                            isSubmitting = true
                                            uiScope.launch {
                                                val ok = JobApplyBridge.submitHumanAction(this@MainActivity, "skip", "")
                                                isSubmitting = false
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    if (ok) "Skipped current job" else "Skip failed (engine offline)",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                                if (ok) {
                                                    dismissedPrompt = null
                                                    showJobVerificationDialog = false
                                                }
                                            }
                                        }
                                    ) {
                                        Text("Skip")
                                    }
                                    OutlinedButton(
                                        enabled = !isSubmitting,
                                        onClick = {
                                            dismissedPrompt = jobStatus.humanPrompt
                                            showJobVerificationDialog = false
                                        }
                                    ) {
                                        Text("Hide")
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }

        // Handle notification actions
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        when (intent?.action) {
            "com.automate.OPEN_VOICE" -> {
                openVoiceRequest = true
            }
            "MORNING_PROMPT" -> {
                Log.i("MainActivity", "Opened from MORNING_PROMPT — displaying morning choice dialog")
            }
            "OPEN_REGULARIZATION" -> {
                Log.i("MainActivity", "Opened from OPEN_REGULARIZATION — loading review screen")
                openRegularizationRequest = true
            }
            "TIME_OUT_PROMPT" -> {
                Log.i("MainActivity", "Opened from TIME_OUT_PROMPT — displaying 'Are you about to leave?' dialog")
            }
            "METRO_PROMPT" -> {
                taskRunner.sendMetroPrompt()
            }
            JobApplyBridge.ACTION_JOB_VERIFICATION -> {
                showJobVerificationDialog = true
                lifecycleScope.launch { JobApplyBridge.pollAndNotify(this@MainActivity) }
            }
            Intent.ACTION_SEND -> {
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
                val urlMatch = Regex("https?://\\S+").find(sharedText)?.value ?: sharedText.trim()
                if (urlMatch.startsWith("http")) {
                    lifecycleScope.launch {
                        val (ok, msg) = JobApplyBridge.submitLead(this@MainActivity, urlMatch)
                        Toast.makeText(
                            this@MainActivity,
                            if (ok) "Lead sent to Job Engine ($msg)" else "Failed to queue lead: $msg",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            TriggerManager.ACTION_SHOW_NEARBY_MAP -> {
                openNearbyMap()
            }
        }
    }

    /** Opens the live arrival mini-map from the notification fallback. */
    private fun openNearbyMap() {
        try {
            val intent = Intent(this, com.automate.geofence.NearbyMapActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(com.automate.geofence.NearbyMapActivity.EXTRA_MANUAL, true)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w("MainActivity", "Could not open the nearby map", e)
        }
    }

    private fun requestPermissions() {
        val permissions = mutableListOf<String>()

        // Location permissions
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
            permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }

        // Background location
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) !=
                PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
        }

        // Notification permission (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permissions.isNotEmpty()) {
            permissionLauncher.launch(permissions.toTypedArray())
        } else {
            requestOverlayPermissionOnce()
        }
    }

    /**
     * The live arrival mini-map is a background activity start, which Android blocks
     * unless the app may draw over other apps. Ask once (special access screen) and
     * remember that we did, so the user is not nagged on every launch.
     */
    private fun requestOverlayPermissionOnce() {
        if (Settings.canDrawOverlays(this)) return
        val prefs = getSharedPreferences("automate_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("overlay_permission_asked", false)) return
        prefs.edit().putBoolean("overlay_permission_asked", true).apply()
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            Log.w("MainActivity", "Could not open the overlay permission screen", e)
        }
    }
}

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
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.navigation.compose.rememberNavController
import com.automate.engine.AutoMateAccessibilityService
import com.automate.engine.KeepAliveService
import com.automate.engine.TaskRunner
import com.automate.engine.TriggerManager
import com.automate.ui.navigation.AppNavHost
import com.automate.ui.navigation.Screen
import com.automate.ui.theme.AutoMateTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var taskRunner: TaskRunner

    /** Set when the QS tile / app shortcut wants the Voice screen opened (and listening). */
    private var openVoiceRequest by mutableStateOf(false)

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
                    AppNavHost(navController = navController)
                }
            }
        }

        // Handle notification actions
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Recover accessibility service if it was killed
        if (AutoMateAccessibilityService.instance == null) {
            val serviceEnabled = isAccessibilityServiceEnabled()
            if (serviceEnabled) {
                // Service is enabled in settings but not bound — system may have killed it
                // KeepAliveService will handle rebinding, just make sure it's running
                KeepAliveService.checkAndRebind(this)
            }
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val serviceComponent = ComponentName(this, AutoMateAccessibilityService::class.java).flattenToShortString()
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
        return enabledServices.contains(serviceComponent)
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
                taskRunner.sendMorningPrompt()
            }
            "TIME_OUT_PROMPT" -> {
                taskRunner.sendTimeOutPrompt()
            }
            "METRO_PROMPT" -> {
                taskRunner.sendMetroPrompt()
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

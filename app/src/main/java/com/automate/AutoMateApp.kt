package com.automate

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.automate.engine.AccessibilityWatchdogWorker
import com.automate.engine.KeepAliveService
import com.automate.engine.TriggerManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@HiltAndroidApp
class AutoMateApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        initDefaultPrefs()
        requestBatteryOptimization()
        restoreLocationAutomation()
    }

    /**
     * Brings location automation back only when the day is actually switched on.
     *
     * This used to re-register geofences and start GPS on every launch, which was the
     * fix for "geofences not registered" but meant the app ran all day even on days the
     * user never went to the office. The morning prompt is now the only thing that arms
     * the day, so startup just has to honour that flag.
     */
    private fun restoreLocationAutomation() {
        try {
            val entryPoint = EntryPointAccessors.fromApplication(
                applicationContext, AutomationEntryPoint::class.java
            )
            val triggerManager = entryPoint.triggerManager()
            CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                try {
                    // The fence is cheap (Play Services does the geolocation math) and is
                    // what wakes the app when a person crosses into the office on foot, by
                    // car or on a bike. It must be alive even on days that were never
                    // armed, so it is registered first, unconditionally.
                    triggerManager.enableGeofences()

                    if (!triggerManager.isArmed()) {
                        Log.i(TAG, "Idle (not armed) — office fence active, skipping GPS tracking and watchdog")
                        return@launch
                    }
                    // The watchdog only exists to keep the accessibility service bound while
                    // automation is live, so it is armed-only too.
                    AccessibilityWatchdogWorker.enqueue(applicationContext)
                    triggerManager.startLocationTracking()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to restore location automation", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not resolve TriggerManager for startup restore", e)
        }
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AutomationEntryPoint {
        fun triggerManager(): TriggerManager
    }

    private fun requestBatteryOptimization() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                // Can't automatically request, but we store the intent for later use
                // The app will prompt user on first launch
                val prefs = getSharedPreferences("automate_prefs", MODE_PRIVATE)
                prefs.edit().putBoolean("needs_battery_optimization", true).apply()
            }
        } catch (e: Exception) {
            // Ignore — not critical
        }
    }

    private fun initDefaultPrefs() {
        val prefs = getSharedPreferences("automate_prefs", MODE_PRIVATE)
        if (!prefs.contains("initialized")) {
            prefs.edit()
                .putInt("work_hours", 9)
                .putBoolean("morning_prompt_enabled", true)
                .putFloat("geofence_radius", 200f)
                .putFloat("exit_watch_distance", 150f)
                .putBoolean("initialized", true)
                .apply()
        }
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java)

        val morningPrompt = NotificationChannel(
            CHANNEL_MORNING_PROMPT,
            "Morning Check-in Prompt",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Daily prompt asking if you're going to work"
            enableVibration(true)
        }

        val taskStatus = NotificationChannel(
            CHANNEL_TASK_STATUS,
            "Task Status",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifications about automation task status"
        }

        val locationAlert = NotificationChannel(
            CHANNEL_LOCATION_ALERT,
            "Location Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerts about geofence events and location errors"
            enableVibration(true)
        }

        val keepAlive = NotificationChannel(
            CHANNEL_KEEP_ALIVE,
            "Keep Alive",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps AutoMate running in background"
            setShowBadge(false)
        }

        manager.createNotificationChannels(
            listOf(morningPrompt, taskStatus, locationAlert, keepAlive)
        )
    }

    companion object {
        private const val TAG = "AutoMateApp"
        const val CHANNEL_MORNING_PROMPT = "morning_prompt"
        const val CHANNEL_TASK_STATUS = "task_status"
        const val CHANNEL_LOCATION_ALERT = "location_alert"
        const val CHANNEL_KEEP_ALIVE = "keep_alive"
    }
}

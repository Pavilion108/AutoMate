package com.automate

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.automate.engine.TaskRunner
import com.automate.engine.TriggerManager
import com.automate.engine.VariableStore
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
        syncPipelinePrefs()
        purgeStaleMetroTickets()
        com.automate.engine.MorningPromptScheduler.scheduleNext(this)
    }

    /**
     * Pushes the codespace pipeline prefs (GitHub token, trace path) into the variable
     * store at startup. The Settings screen writes them too, but relying on the user
     * opening Settings once meant Fill Timesheet could run without a token.
     */
    private fun syncPipelinePrefs() {
        try {
            val prefs = getSharedPreferences("automate_prefs", MODE_PRIVATE)
            val token = prefs.getString("github_token", "") ?: ""
            val tracePath = prefs.getString("trace_file_path", "/sdcard/Download/trace.csv")
                ?: "/sdcard/Download/trace.csv"
            val dry = prefs.getString("pipeline_dry", "1") ?: "1"
            val go = prefs.getString("pipeline_go", "2") ?: "2"
            val entryPoint = EntryPointAccessors.fromApplication(
                applicationContext, AutomationEntryPoint::class.java
            )
            val store = entryPoint.variableStore()
            CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                try {
                    store.setVariable("github_token", token.trim(), "STRING")
                    store.setVariable("trace_file_path", tracePath.trim(), "STRING")
                    store.setVariable("pipeline_dry", dry.trim(), "STRING")
                    store.setVariable("pipeline_go", go.trim(), "STRING")
                    Log.i(TAG, "Pipeline prefs synced to variables")
                } catch (e: Exception) {
                    Log.e(TAG, "Pipeline prefs sync failed", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not resolve VariableStore for pipeline sync", e)
        }
    }

    /**
     * Restores only the work today's state needs. The decision lives in
     * [TaskRunner.reconcileOnStartup] so that a launch and a
     * package update all converge on the same rules:
     *  - commute watch before the punch
     *  - dormant between time-in and the leave question
     *  - nothing at all once the day is finished
     */
    private fun restoreLocationAutomation() {
        try {
            val entryPoint = EntryPointAccessors.fromApplication(
                applicationContext, AutomationEntryPoint::class.java
            )
            val taskRunner = entryPoint.taskRunner()
            CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
                try {
                    taskRunner.reconcileOnStartup()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to reconcile automation state at startup", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not resolve TaskRunner for startup reconcile", e)
        }
    }

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AutomationEntryPoint {
        fun taskRunner(): TaskRunner
        fun triggerManager(): TriggerManager
        fun variableStore(): VariableStore
        fun metroTicketFlow(): com.automate.profiles.metro.MetroTicketFlow
        fun briefingSpeaker(): com.automate.voice.BriefingSpeaker
    }

    private fun purgeStaleMetroTickets() {
        try {
            val entryPoint = EntryPointAccessors.fromApplication(
                applicationContext, AutomationEntryPoint::class.java
            )
            entryPoint.metroTicketFlow().purgeStaleTickets()
        } catch (e: Exception) {
            Log.w(TAG, "Could not purge stale metro tickets", e)
        }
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
                .putFloat("work_hours", 6f)
                .putBoolean("morning_prompt_enabled", true)
                .putFloat("geofence_radius", 500f)
                .putFloat("exit_watch_distance", 500f)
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

        val metroTicket = NotificationChannel(
            CHANNEL_METRO_TICKET,
            "Metro Ticket & Watch",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Metro tickets and QR code for scanning and Noise Halo Smartwatch"
            enableVibration(true)
            setShowBadge(true)
        }

        val regularization = NotificationChannel(
            CHANNEL_REGULARIZATION,
            "Attendance Regularization",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Prompts to review and apply attendance regularization"
            enableVibration(true)
            setShowBadge(true)
        }

        val jobVerification = NotificationChannel(
            CHANNEL_JOB_VERIFICATION,
            "Job Verification & OTP",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerts when the job application engine needs OTP, CAPTCHA, or verification"
            enableVibration(true)
            setShowBadge(true)
        }

        manager.createNotificationChannels(
            listOf(morningPrompt, taskStatus, locationAlert, keepAlive, metroTicket, regularization, jobVerification)
        )
    }

    companion object {
        private const val TAG = "AutoMateApp"
        const val CHANNEL_MORNING_PROMPT = "morning_prompt"
        const val CHANNEL_TASK_STATUS = "task_status"
        const val CHANNEL_LOCATION_ALERT = "location_alert"
        const val CHANNEL_JOB_VERIFICATION = "job_verification"
        const val CHANNEL_KEEP_ALIVE = "keep_alive"
        const val CHANNEL_METRO_TICKET = "metro_ticket"
        const val CHANNEL_REGULARIZATION = "attendance_regularization"
    }
}

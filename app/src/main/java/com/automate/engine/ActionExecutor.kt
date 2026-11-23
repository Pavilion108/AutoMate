package com.automate.engine

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.automate.AutoMateApp
import com.automate.MainActivity
import com.automate.domain.model.Action
import com.automate.domain.model.ActionType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ActionExecutor @Inject constructor(
    @ApplicationContext private val context: Context,
    private val variableStore: VariableStore
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private var notificationId = 1000

    suspend fun executeActions(actions: List<Action>): Boolean {
        for ((index, action) in actions.withIndex()) {
            Log.i(TAG, "Executing action ${index + 1}/${actions.size}: ${action.type}")
            val result = executeAction(action)
            if (!result && !action.retryOnFailure) {
                Log.w(TAG, "Action failed: ${action.type}")
                return false
            }
        }
        return true
    }

    suspend fun executeAction(action: Action): Boolean {
        return withContext(Dispatchers.IO) {
            when (action.type) {
                ActionType.LAUNCH_APP -> launchApp(action.packageName)
                ActionType.KILL_APP -> killApp(action.packageName)
                ActionType.SHOW_NOTIFICATION -> showNotification(action.title, action.message)
                ActionType.SHOW_DIALOG -> showDialog(action.title, action.message, action.positiveButton, action.negativeButton)
                ActionType.SET_VARIABLE -> {
                    variableStore.setVariable(action.variableName, action.variableValue)
                    true
                }
                ActionType.CHECK_VARIABLE -> {
                    val currentValue = variableStore.getVariable(action.variableName)
                    currentValue == action.variableValue
                }
                ActionType.REFRESH_LOCATION -> refreshLocation()
                ActionType.POPUP_HANDLER -> handlePopups(action)
                ActionType.SCHEDULE_TIME_OUT -> scheduleTimeOut(action.seconds)
                ActionType.HTTP_REQUEST -> HttpActionRunner.httpRequest(action, variableStore)
                ActionType.UPLOAD_FILE -> HttpActionRunner.uploadFile(action, variableStore)
                ActionType.CODESPACE_PIPELINE ->
                    CodespacePipeline.run(variableStore) { title, text -> showNotification(title, text) }.ok
                ActionType.WAIT -> {
                    delay(action.seconds * 1000L)
                    true
                }
                ActionType.CLICK_ELEMENT,
                ActionType.CLICK_COORDINATES,
                ActionType.TYPE_TEXT,
                ActionType.SWIPE -> {
                    Log.i(TAG, "UI tap/swipe action skipped (using Direct REST API)")
                    true
                }
                ActionType.GLOBAL_ACTION -> {
                    if (action.globalActionType.equals("home", ignoreCase = true)) {
                        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                            addCategory(Intent.CATEGORY_HOME)
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                        context.startActivity(homeIntent)
                    }
                    true
                }
            }
        }
    }

    private fun launchApp(packageName: String): Boolean {
        val knownActivities = mapOf(
            "com.app.beehivehrms" to "com.tns.NativeScriptActivity"
        )

        // Check if app is installed first. getLaunchIntentForPackage() is subject to
        // package-visibility filtering, so it can report "not installed" for an app that
        // is present. getPackageInfo() is the authoritative answer.
        val pm = context.packageManager
        val installed = try {
            pm.getPackageInfo(packageName, 0)
            true
        } catch (e: Exception) {
            false
        }
        if (!installed) {
            Log.w(TAG, "App not installed: $packageName")
            showAppNotInstalledNotification(packageName)
            return false
        }

        val activityClass = knownActivities[packageName]

        // Strategy 1: Shell am start (most reliable on MIUI)
        if (activityClass != null) {
            try {
                val process = Runtime.getRuntime().exec(arrayOf(
                    "am", "start", "-n", "$packageName/$activityClass",
                    "--activity-brought-to-front"
                ))
                val exitCode = process.waitFor()
                if (exitCode == 0) {
                    Log.i(TAG, "Launched app via am start: $packageName/$activityClass")
                    return true
                }
            } catch (e: Exception) {
                Log.w(TAG, "am start failed for $packageName", e)
            }
        }

        // Strategy 2: Standard launch intent
        try {
            val intent = pm.getLaunchIntentForPackage(packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                context.startActivity(intent)
                Log.i(TAG, "Launched app via intent: $packageName")
                return true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Launch intent failed for $packageName", e)
        }

        // Strategy 3: Direct component intent
        if (activityClass != null) {
            try {
                val intent = Intent().apply {
                    setClassName(packageName, activityClass)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(intent)
                Log.i(TAG, "Launched app via component: $packageName/$activityClass")
                return true
            } catch (e: Exception) {
                Log.w(TAG, "Component intent failed for $packageName", e)
            }
        }

        Log.w(TAG, "App launch failed: $packageName")
        showLaunchFailedNotification(packageName)
        return false
    }

    private fun showAppNotInstalledNotification(packageName: String) {
        val intent = Intent(context, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_TASK_STATUS)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("App Not Installed")
            .setContentText("$packageName is not installed on this device.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(9995, notification)
    }

    private fun showLaunchFailedNotification(packageName: String) {
        val intent = Intent(context, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_TASK_STATUS)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Launch Failed")
            .setContentText("Could not open $packageName. Is it installed?")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(9994, notification)
    }

    private fun killApp(packageName: String): Boolean {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.killBackgroundProcesses(packageName)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to kill app: $packageName", e)
            false
        }
    }

    private fun showNotification(title: String, text: String): Boolean {
        return try {
            val intent = Intent(context, MainActivity::class.java)
            val pendingIntent = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_TASK_STATUS)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setOnlyAlertOnce(true)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

            val notifId = if (title.contains("Timesheet", ignoreCase = true)) 4001 else notificationId++
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(notifId, notification)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show notification", e)
            false
        }
    }

    private fun showDialog(title: String, message: String, positive: String, negative: String): Boolean {
        // For now, return true - dialog handling will be implemented in UI layer
        return true
    }

    private fun refreshLocation(): Boolean {
        // Trigger a location refresh
        return try {
            val intent = Intent("com.automate.REFRESH_LOCATION")
            context.sendBroadcast(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun handlePopups(action: Action): Boolean {
        return true
    }

    private fun scheduleTimeOut(delayMinutes: Int): Boolean {
        // Schedule a time-out notification after delayMinutes
        return try {
            val intent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
                action = "TIME_OUT_TRIGGER"
                putExtra("delay_minutes", delayMinutes)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context, 9999, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            alarmManager.setExactAndAllowWhileIdle(
                android.app.AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + (delayMinutes * 60 * 1000L),
                pendingIntent
            )
            Log.i(TAG, "Time-out scheduled in $delayMinutes minutes")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to schedule time-out", e)
            false
        }
    }

    companion object {
        private const val TAG = "ActionExecutor"
    }
}

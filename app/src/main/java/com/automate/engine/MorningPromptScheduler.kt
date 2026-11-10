package com.automate.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.automate.MainActivity
import com.automate.geofence.GeofenceBroadcastReceiver
import java.util.Calendar

/**
 * Robust, exact alarm scheduler for AutoMate's morning check-in prompt.
 *
 * Uses AlarmManager.setAlarmClock() which:
 *  - Wakes the device up from deep sleep / Doze without batching or delay
 *  - Survives battery saver and background restrictions on MIUI
 *  - Shows the alarm clock icon in the status bar so the user knows an alarm is active
 *  - Never skips Saturday (Saturday is a working day with a 7h shift)
 *  - Skips only Sunday (weekly off)
 */
object MorningPromptScheduler {
    private const val TAG = "MorningPromptScheduler"
    const val REQUEST_CODE = 8888

    fun scheduleNext(context: Context) {
        val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean("morning_prompt_enabled", true)
        if (!enabled) {
            Log.i(TAG, "Morning prompt is disabled in settings; not scheduling")
            cancel(context)
            return
        }

        val hour = prefs.getInt("morning_hour", 9)
        val minute = prefs.getInt("morning_minute", 20)
        schedule(context, hour, minute)
    }

    fun schedule(context: Context, hour: Int, minute: Int) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        val intent = Intent(context, GeofenceBroadcastReceiver::class.java).apply {
            action = "MORNING_PROMPT"
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val calendar = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)

            // If time has already passed today, advance to tomorrow
            if (timeInMillis <= System.currentTimeMillis()) {
                add(Calendar.DAY_OF_YEAR, 1)
            }

            // Skip Sunday only! Saturday is a working day (7h shift).
            if (get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) {
                add(Calendar.DAY_OF_YEAR, 1) // Sunday -> Monday
            }
        }

        val triggerAtMs = calendar.timeInMillis
        Log.i(TAG, "Scheduling exact morning prompt alarm for ${java.util.Date(triggerAtMs)} (epoch=$triggerAtMs)")

        val showIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE,
            Intent(context, MainActivity::class.java).apply {
                action = "MORNING_PROMPT"
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        try {
            alarmManager.setAlarmClock(
                AlarmManager.AlarmClockInfo(triggerAtMs, showIntent),
                pendingIntent
            )
            Log.i(TAG, "Successfully scheduled alarm clock for morning prompt")
        } catch (e: SecurityException) {
            Log.w(TAG, "setAlarmClock security exception, falling back to setExactAndAllowWhileIdle", e)
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMs,
                pendingIntent
            )
        }
    }

    fun cancel(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, GeofenceBroadcastReceiver::class.java).apply {
            action = "MORNING_PROMPT"
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pendingIntent)
        Log.i(TAG, "Cancelled morning prompt alarm")
    }
}

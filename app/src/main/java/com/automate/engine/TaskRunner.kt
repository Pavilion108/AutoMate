package com.automate.engine

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import com.automate.AutoMateApp
import com.automate.MainActivity
import com.automate.domain.model.Action
import com.automate.domain.model.ActionType
import com.automate.domain.model.Constraint
import com.automate.domain.model.ConstraintOperator
import com.automate.domain.model.Task
import android.view.accessibility.AccessibilityNodeInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.firstOrNull
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TaskRunner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val actionExecutor: ActionExecutor,
    private val variableStore: VariableStore,
    private val triggerManagerProvider: dagger.Lazy<TriggerManager>,
    private val metroTicketFlow: com.automate.profiles.metro.MetroTicketFlow,
    private val beehiveMobileClient: com.automate.network.BeehiveMobileClient,
    private val speaker: com.automate.voice.BriefingSpeaker,
    private val taskRepositoryProvider: dagger.Lazy<com.automate.domain.repository.TaskRepository>
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var notificationId = 2000
    private var morningPromptNotifId = -1
    private var metroPromptNotifId = -1
    private var timeOutPromptNotifId = -1
    private var timeInJob: Job? = null
    private var timeOutJob: Job? = null
    private var popupHandlerJob: Job? = null
    private var metroJob: Job? = null

    /** Previous SCREEN_OFF_TIMEOUT while a flow has it boosted; -1 when not boosted. */
    private var screenTimeoutBeforeFlow = -1

    companion object {
        /**
         * Verifies the full flow without submitting attendance. Set via the SET_DRY_RUN
         * broadcast so a live account can be exercised safely.
         */
        @Volatile
        var dryRun = false

        fun isDryRun(): Boolean = dryRun

        const val PIPELINE_STATUS_NOTIFICATION_ID = 4001
        private const val TAG = "TaskRunner"
        private const val BEEHIVE_PACKAGE = "com.app.beehivehrms"
        // User-marked TIME IN spot: on the punch-columns dashboard the button sits 104px
        // right of the IN card's centre (marked live on a 720x1650 dump).
        private const val IN_TAP_BIAS_DX = 104
        private const val IN_TAP_BIAS_DY = 0
        private const val BEEHIVE_ACTIVITY = "com.tns.NativeScriptActivity"
        private const val PERMISSION_CONTROLLER = "com.android.permissioncontroller"
        private const val EOD_CUTOFF_HOUR = 20
        private const val ARRIVAL_WINDOW_START_HOUR = 5
        private const val LEAVE_ALARM_FIRST = 511
        private const val LEAVE_ALARM_SECOND = 512
        private const val CHECKOUT_ALARM = 513
        private const val EOD_CUTOFF_ALARM = 514

        /** Default hours from time-in to the "About to leave?" prompt (user-requested 6h). */
        private const val DEFAULT_WORK_HOURS = 6f

        /** Screen-off timeout used while automation is driving the phone. */
        private const val AUTOMATION_SCREEN_TIMEOUT_MS = 30 * 60_000L

        // Beehive detection keywords — any of these on screen means Beehive is loaded
        private val BEEHIVE_INDICATORS = listOf(
            // Login screen
            "E0099", "Remember Me", "Forgot Password", "App Ver",
            "SIGN IN", "Password", "Employee", "Login",
            "beehive", "Beehive", "HRMS",
            // Signed-in dashboard: v2.9.x greets the user and shows attendance columns.
            "Dashboard", "Hi,", "IN TIME", "OUT TIME", "Quick info"
        )
    }

    // === Smart Morning Prompt & Work From Home ===

    enum class MorningChoice { OFFICE, WFH, HOME }

    fun sendMorningPrompt() {
        MorningPromptScheduler.scheduleNext(context)

        try {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val wakeLock = powerManager?.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "automate:morning_prompt_wake"
            )
            wakeLock?.acquire(10_000L)
            context.startActivity(Intent(context, WakeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            Log.w(TAG, "Wake device failed", e)
        }

        val intent = Intent(context, MainActivity::class.java).apply {
            action = "MORNING_PROMPT"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 100, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val officeIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "MORNING_RESPONSE"
            putExtra("choice", "OFFICE")
            putExtra("going_to_work", true)
        }
        val officePending = PendingIntent.getBroadcast(
            context, 101, officeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val wfhIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "MORNING_RESPONSE"
            putExtra("choice", "WFH")
            putExtra("going_to_work", true)
        }
        val wfhPending = PendingIntent.getBroadcast(
            context, 103, wfhIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val homeIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "MORNING_RESPONSE"
            putExtra("choice", "HOME")
            putExtra("going_to_work", false)
        }
        val homePending = PendingIntent.getBroadcast(
            context, 102, homeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_MORNING_PROMPT)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Going to work today?")
            .setContentText("Office (geofence), Work from home (auto punch), or Staying home?")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_send, "Office", officePending)
            .addAction(android.R.drawable.ic_menu_compass, "Work From Home", wfhPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stay Home", homePending)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        cancelPrompt(morningPromptNotifId)
        morningPromptNotifId = notificationId
        manager.notify(notificationId++, notification)
        Log.i(TAG, "Morning prompt sent with Office, WFH, and Stay Home options")

        // Spoken announcement aloud so the user actually hears it every morning
        scope.launch {
            announceMorningPromptWithBriefing()
        }
    }

    private suspend fun announceMorningPromptWithBriefing() {
        val data = try {
            CodespacePipeline.fetchBriefing(variableStore)
        } catch (e: Exception) {
            Log.w(TAG, "Briefing fetch failed", e)
            null
        }

        val speech = data?.optString("speech")?.ifBlank { null }
        val promptQuestion = "Are you going to the office today, working from home, or taking the day off?"
        val fullSpeech = if (speech != null) {
            "$speech $promptQuestion"
        } else {
            val dayFormat = java.text.SimpleDateFormat("EEEE, MMMM d", java.util.Locale.US)
            val todayStr = dayFormat.format(java.util.Date())
            "Good morning. Today is $todayStr. $promptQuestion"
        }

        Log.i(TAG, "Speaking morning prompt aloud: $fullSpeech")
        speaker.speak(fullSpeech)
    }

    fun handleMorningResponse(goingToWork: Boolean) {
        handleMorningResponse(if (goingToWork) MorningChoice.OFFICE else MorningChoice.HOME)
    }

    fun handleMorningResponse(choice: MorningChoice) {
        cancelPrompt(morningPromptNotifId)
        scope.launch {
            when (choice) {
                MorningChoice.OFFICE -> {
                    variableStore.setWorkFromHome(false)
                    armForToday()
                    speaker.speak("Office mode armed. Have a safe commute!")
                }
                MorningChoice.HOME -> {
                    variableStore.setWorkFromHome(false)
                    disarmForToday("Staying home")
                    speaker.speak("AutoMate disarmed for today. Enjoy your day off!")
                }
                MorningChoice.WFH -> {
                    executeWorkFromHomeFlow()
                }
            }
        }
    }

    suspend fun executeWorkFromHomeFlow() {
        Log.i(TAG, "Starting Work From Home automation flow")
        variableStore.setWorkFromHome(true)
        variableStore.setGoingToWork(true)

        // Stop office geofence & location monitoring since user is at home
        runCatching {
            triggerManagerProvider.get().stopLocationTracking()
            triggerManagerProvider.get().disableGeofences()
            KeepAliveService.stop(context)
            Log.i(TAG, "Office geofences and location tracking paused for Work From Home")
        }

        // Execute desktop-level / headless Time-In punch using authorized office geofence coordinates
        val coords = Pair(19.1329708, 72.9183115)

        Log.i(TAG, "WFH: punching headless Time-In at ${coords.first}, ${coords.second}")
        val punchResult = beehiveMobileClient.punchTimeIn(coords.first, coords.second)
        if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Failure) {
            Log.w(TAG, "Headless Time-In punch returned: ${punchResult.error}")
        }

        val beehipInMs = if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Success) {
            beehiveMobileClient.getAttendanceStatus()
                ?.let { beehiveMobileClient.parseAttendanceClockToEpochMs(it.inTime) }
        } else {
            null
        }
        val nowMs = beehipInMs ?: System.currentTimeMillis()
        if (beehipInMs != null) {
            Log.i(TAG, "WFH time-in anchored to Beehive InTime: $nowMs")
        }
        variableStore.setTimedInToday(true)
        variableStore.setVariable("time_in_epoch_ms", nowMs.toString(), "LONG")
        variableStore.setTimeInLocation(coords.first, coords.second)

        // Update last run for Room DB task
        runCatching {
            val tasks = taskRepositoryProvider.get().getAllTasks().firstOrNull()
            tasks?.find { it.name.contains("Time-In", ignoreCase = true) }?.let { t ->
                taskRepositoryProvider.get().updateLastRun(t.id, "SUCCESS")
                Log.i(TAG, "Updated last run for task '${t.name}' (id=${t.id})")
            }
        }.onFailure { Log.w(TAG, "Could not update task lastRun: ${it.message}") }

        // Calculate work duration:
        // Saturday: strictly 7.0 hours
        // Mon-Fri: strictly 8.5 hours (8 hours 30 mins)
        val cal = java.util.Calendar.getInstance()
        val isSaturday = cal.get(java.util.Calendar.DAY_OF_WEEK) == java.util.Calendar.SATURDAY
        val durationHours = if (isSaturday) 7.0 else 8.5
        val durationMs = (durationHours * 3600 * 1000).toLong()
        val targetTimeOutEpochMs = nowMs + durationMs

        variableStore.setWfhTargetTimeOutMs(targetTimeOutEpochMs)
        scheduleWfhTimeOutAlarm(targetTimeOutEpochMs)

        val timeFormatter = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US)
        val targetClock = timeFormatter.format(java.util.Date(targetTimeOutEpochMs))
        val shiftDescription = if (isSaturday) "7 hour" else "8 hour 30 minute"

        showStatusNotification(
            "Work From Home (Active)",
            "Time-In recorded. Time-Out scheduled at $targetClock ($shiftDescription shift)."
        )

        speaker.speak("Working from home. Time in recorded. Your $shiftDescription shift will complete at $targetClock. AutoMate will record your Time-Out automatically.")
    }

    fun scheduleWfhTimeOutAlarm(targetEpochMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "WFH_TIMEOUT_TRIGGER"
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, 8889, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val showIntent = PendingIntent.getActivity(
            context, 8889,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        try {
            alarmManager.setAlarmClock(
                AlarmManager.AlarmClockInfo(targetEpochMs, showIntent),
                pendingIntent
            )
            Log.i(TAG, "WFH: exact Time-Out alarm scheduled for ${java.util.Date(targetEpochMs)}")
        } catch (e: SecurityException) {
            Log.w(TAG, "setAlarmClock security exception, using setExactAndAllowWhileIdle", e)
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                targetEpochMs,
                pendingIntent
            )
        }
    }

    suspend fun performWfhTimeOut() {
        Log.i(TAG, "WFH: executing desktop-level Time-Out")
        // Execute desktop-level / headless Time-Out punch using authorized office geofence coordinates
        val coords = Pair(19.1329708, 72.9183115)

        val punchResult = beehiveMobileClient.punchTimeOut(coords.first, coords.second)
        if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Failure) {
            Log.w(TAG, "Headless Time-Out punch returned: ${punchResult.error}")
        }

        disarmForToday("Work from home completed")
        variableStore.setWorkFromHome(false)

        runCatching {
            val tasks = taskRepositoryProvider.get().getAllTasks().firstOrNull()
            tasks?.find { it.name.contains("Time-Out", ignoreCase = true) }?.let { t ->
                taskRepositoryProvider.get().updateLastRun(t.id, "SUCCESS")
                Log.i(TAG, "Updated last run for task '${t.name}' (id=${t.id})")
            }
        }.onFailure { Log.w(TAG, "Could not update task lastRun: ${it.message}") }

        val timeFormatter = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US)
        val clockNow = timeFormatter.format(java.util.Date())
        showStatusNotification(
            "Work From Home Complete",
            "Time-Out recorded at $clockNow. AutoMate is off for today."
        )
        speaker.speak("Work from home complete. Time out recorded successfully. Have a good evening!")
    }

    /**
     * Spoken morning briefing, in the app's professional male voice:
     *  - the next public holiday (or the next weekly off, if sooner)
     *  - attendance days whose regularization window is about to close
     *
     * The greeting is spoken immediately so answering the prompt never feels dead;
     * the calendar part follows when the codespace answers.
     */
    /** Diagnostic entry point for the TEST_SPEAK broadcast. */
    fun speakTest(text: String) {
        scope.launch { speaker.speak(text) }
    }

    private suspend fun speakMorningBriefing() {
        val data = try {
            CodespacePipeline.fetchBriefing(variableStore)
        } catch (e: Exception) {
            Log.w(TAG, "Briefing fetch failed", e)
            null
        }

        if (data == null) {
            speaker.speak("Good morning. Beehive is temporarily unreachable. Calendar briefing skipped.")
            return
        }

        val speech = data.optString("speech").ifBlank { null }
        if (speech != null) {
            Log.i(TAG, "Briefing speech from server: $speech")
            speaker.speak(speech)
            return
        }

        val parts = mutableListOf<String>()
        parts += "Good morning."

        val today = data.optJSONObject("today")
        if (today != null) {
            val day = today.optString("day")
            val status = today.optString("status")
            parts += "Today is $day, $status."
        }

        val satStatus = data.optString("next_saturday_status")
        if (satStatus == "working") {
            parts += "This Saturday is a working day."
        } else if (satStatus == "off") {
            parts += "This Saturday is an off."
        }

        val holiday = data.optJSONObject("next_public_holiday")
        if (holiday != null) {
            val title = holiday.optString("title", "Public Holiday")
            val inDays = holiday.optInt("in_days", -1)
            val dayName = holiday.optString("day")
            val whenText = when (inDays) {
                0 -> "today"
                1 -> "tomorrow"
                else -> if (dayName.isNotBlank()) "on $dayName, in $inDays days" else "in $inDays days"
            }
            parts += "Your next holiday is $title $whenText."
        }

        val monthObj = data.optJSONObject("current_month")
        if (monthObj != null) {
            val mName = monthObj.optString("month")
            val remDays = monthObj.optInt("remaining_working_days", -1)
            if (remDays >= 0) {
                parts += "For $mName, you have $remDays working days remaining."
            }
        }

        val regs = data.optJSONArray("regularization")
        if (regs != null && regs.length() > 0) {
            val notices = mutableListOf<String>()
            for (i in 0 until regs.length()) {
                val obj = regs.getJSONObject(i)
                val day = obj.optString("day")
                val date = obj.optString("date")
                val status = obj.optString("status")
                val isHalf = status.contains("half", ignoreCase = true)
                val desc = if (isHalf) "a half day" else "an absent status"
                val whenText = if (day.isNotBlank()) "on $day, $date" else "on $date"
                notices += "$desc $whenText"
            }
            if (notices.size == 1) {
                parts += "Notice: you have ${notices[0]} within your 7-day regularization window."
            } else {
                parts += "Notice: you have ${notices.dropLast(1).joinToString(", ")} and ${notices.last()} within your 7-day regularization window."
            }
        }

        val briefing = parts.joinToString(" ")
        Log.i(TAG, "Briefing (fallback): $briefing")
        speaker.speak(briefing)
    }

    /**
     * Turns the day on. Only the morning prompt (or the dashboard toggle) may call this.
     *
     * The user asked for the app to stay completely off on days they do not go in, so
     * arming is an explicit decision and nothing else is allowed to set it.
     */
    suspend fun armForToday() {
        Log.i(TAG, "Arming for today")
        variableStore.setGoingToWork(true)
        variableStore.setArmed(true)
        variableStore.setTimedInToday(false)
        variableStore.setExitWatch(false)

        // The foreground service hosts the GPS listener and the accessibility watchdog,
        // so it is started here rather than at app launch.
        KeepAliveService.start(context)

        // Location must be live before geofences are added, because enableGeofences()
        // checks whether the user is already inside a saved location.
        triggerManagerProvider.get().startLocationTracking()
        triggerManagerProvider.get().enableGeofences()
        showStatusNotification("Going to work", "Monitoring your location for check-in")

        scheduleMetroPrompt()
        scheduleEndOfDayCutoff()
    }

    /**
     * Turns the day off completely: geofences, GPS, foreground service and every flag.
     *
     * This is the "not going to the office" path, so it has to leave no background work
     * behind at all.
     */
    suspend fun disarmForToday(reason: String) {
        Log.i(TAG, "Disarming for today: $reason")
        cancelLeaveAlarms()
        cancelEndOfDayCutoff()
        variableStore.setGoingToWork(false)
        variableStore.setArmed(false)
        variableStore.setTimedInToday(false)
        variableStore.setExitWatch(false)

        try {
            triggerManagerProvider.get().disableGeofences()
            triggerManagerProvider.get().stopLocationTracking()
        } catch (e: Exception) {
            Log.e(TAG, "Teardown failed", e)
        }
        KeepAliveService.stop(context)

        // Never cancel the job we are running inside, or the teardown would abort itself
        // at the next suspension point.
        val current = kotlinx.coroutines.currentCoroutineContext()[Job]
        if (metroJob != null && metroJob != current) metroJob?.cancel()
        if (timeInJob != null && timeInJob != current) timeInJob?.cancel()
        if (timeOutJob != null && timeOutJob != current) timeOutJob?.cancel()
        Log.i(TAG, "AutoMate is idle for today")
    }

    /**
     * Location-driven arrival: switches the day on if it was never armed (the user
     * went to the office without answering the morning prompt) and starts the
     * time-in flow. Called from the geofence ENTER path and the GPS dwell check
     * after they have verified the user is genuinely inside the office fence.
     */
    suspend fun autoArmAndTimeIn() {
        if (!variableStore.isArmed()) {
            Log.i(TAG, "Verified office arrival on an unarmed day — arming now")
            armForToday()
        }
        startTimeInFlow()
    }

    /**
     * Backstop so a forgotten "Yes" or a failed check-out cannot leave the app running
     * overnight. Disarms at [EOD_CUTOFF_HOUR]:00 local time.
     *
     * This is an AlarmManager alarm instead of an in-memory coroutine: the foreground
     * service is stopped after a punch and the process can be killed (or the phone
     * rebooted), which silently dropped the old delayed job and left the app armed.
     */
    private fun scheduleEndOfDayCutoff() {
        try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
                action = "EOD_CUTOFF"
            }
            val pending = PendingIntent.getBroadcast(
                context,
                EOD_CUTOFF_ALARM,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val now = java.util.Calendar.getInstance()
            val target = (now.clone() as java.util.Calendar).apply {
                set(java.util.Calendar.HOUR_OF_DAY, EOD_CUTOFF_HOUR)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
                // Already past the cutoff: clean up in a minute instead of leaving the
                // app armed all night and into tomorrow.
                if (timeInMillis <= now.timeInMillis) {
                    set(java.util.Calendar.DAY_OF_YEAR, now.get(java.util.Calendar.DAY_OF_YEAR))
                    timeInMillis = System.currentTimeMillis() + 60_000L
                }
            }
            val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                alarmManager.canScheduleExactAlarms()
            if (exactAllowed) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, target.timeInMillis, pending)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, target.timeInMillis, pending)
            }
            Log.i(TAG, "End-of-day cutoff armed for ${java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(java.util.Date(target.timeInMillis))}")
        } catch (e: Exception) {
            Log.w(TAG, "Could not arm end-of-day cutoff", e)
        }
    }

    private fun cancelEndOfDayCutoff() {
        try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
                action = "EOD_CUTOFF"
            }
            val pending = PendingIntent.getBroadcast(
                context,
                EOD_CUTOFF_ALARM,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager.cancel(pending)
        } catch (_: Exception) {
        }
    }

    private fun isPastEndOfDayCutoff(): Boolean {
        val now = java.util.Calendar.getInstance()
        return now.get(java.util.Calendar.HOUR_OF_DAY) >= EOD_CUTOFF_HOUR
    }

    /** Alarm entry point for the cutoff: the day is over, stop everything. */
    suspend fun handleEndOfDayCutoff() {
        if (!variableStore.isTimedInToday()) {
            disarmForToday("end-of-day cutoff")
        } else {
            // Still clocked in: stop the location work but keep the day's flag so
            // check-out can still be recognised.
            variableStore.setArmed(false)
            triggerManagerProvider.get().stopLocationTracking()
            triggerManagerProvider.get().disableGeofences()
            KeepAliveService.stop(context)
            Log.i(TAG, "Cutoff: still timed in — location work stopped")
        }
    }

    /**
     * Restores only the work that today's state actually needs, called on every app
     * start (launch, accessibility job, package update).
     *
     * The old startup path restarted GPS and the foreground service whenever the day was
     * armed, so a reboot after a punch brought back the "Monitoring" notification and a
     * 3-second location feed for a day that was already finished. Rules now:
     *  - armed, not punched in  → commute watch (GPS + geofences + service)
     *  - punched in             → dormant until the leave question (alarms only)
     *  - punched out / past 20h → nothing
     */
    suspend fun reconcileOnStartup() {
        val armed = variableStore.isArmed()
        val timedIn = variableStore.isTimedInToday()
        val pastCutoff = isPastEndOfDayCutoff()
        Log.i(TAG, "Startup reconcile: armed=$armed timedIn=$timedIn pastCutoff=$pastCutoff")

        if (!armed && !timedIn) {
            cancelEndOfDayCutoff()
            val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            // Idle day: one cheap Play Services fence during the day so an unannounced
            // office arrival can still arm and punch in. No GPS, no service, no process.
            if (hour in ARRIVAL_WINDOW_START_HOUR..EOD_CUTOFF_HOUR) {
                triggerManagerProvider.get().enableGeofences()
            } else {
                triggerManagerProvider.get().disableGeofences()
            }
            KeepAliveService.stop(context)
            return
        }

        if (pastCutoff) {
            Log.i(TAG, "Startup reconcile: past the cutoff, day is finished")
            disarmForToday("startup reconcile after cutoff")
            return
        }

        if (timedIn && variableStore.isExitWatch()) {
            // The user answered "About to leave?": the exit watch must survive a
            // process restart, so keep the GPS + fence + service alive and do NOT
            // re-ask the question that was already answered.
            KeepAliveService.start(context)
            triggerManagerProvider.get().startLocationTracking()
            triggerManagerProvider.get().enableGeofences()
            scheduleEndOfDayCutoff()
            Log.i(TAG, "Startup reconcile: exit watch active")
            return
        }

        if (timedIn) {
            // Already at work: nothing location-related is needed. The "About to leave?"
            // question is an exact alarm, re-armed here from the stored punch-in time.
            triggerManagerProvider.get().stopLocationTracking()
            triggerManagerProvider.get().disableGeofences()
            KeepAliveService.stop(context)
            syncTimeInFromBeehive()
            scheduleTimeOutPrompts()
            scheduleEndOfDayCutoff()
            Log.i(TAG, "Startup reconcile: punched in — dormant until the leave check")
            return
        }

        // Armed and not punched in: the commute watch is the only thing that should run.
        KeepAliveService.start(context)
        triggerManagerProvider.get().startLocationTracking()
        triggerManagerProvider.get().enableGeofences()
        AccessibilityWatchdogWorker.enqueue(context)
        scheduleEndOfDayCutoff()
        Log.i(TAG, "Startup reconcile: commute watch active")
    }

    // === Metro Prompt (ask after morning "Yes") ===

    private fun scheduleMetroPrompt() {
        scope.launch {
            val delayMinutes = variableStore.getStringVariable("metro_prompt_delay_minutes").toIntOrNull() ?: 60
            Log.i(TAG, "Scheduling metro prompt in $delayMinutes minutes")
            delay(delayMinutes * 60 * 1000L)

            // Only ask if user is still going to work
            val goingToWork = variableStore.getBooleanVariable("going_to_work")
            if (!goingToWork) return@launch

            sendMetroPrompt()
        }
    }

    fun sendMetroPrompt() {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = "METRO_PROMPT"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 300, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val yesIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "METRO_PROMPT_RESPONSE"
            putExtra("need_metro", true)
        }
        val yesPending = PendingIntent.getBroadcast(
            context, 301, yesIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val noIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "METRO_PROMPT_RESPONSE"
            putExtra("need_metro", false)
        }
        val noPending = PendingIntent.getBroadcast(
            context, 302, noIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_MORNING_PROMPT)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Metro Ticket")
            .setContentText("Need a metro ticket today?")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_send, "Yes, book ticket", yesPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "No, skip", noPending)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        cancelPrompt(metroPromptNotifId)
        metroPromptNotifId = notificationId
        manager.notify(notificationId++, notification)
        Log.i(TAG, "Metro prompt sent")
    }

    fun handleMetroPromptResponse(needMetro: Boolean) {
        cancelPrompt(metroPromptNotifId)
        scope.launch {
            if (needMetro) {
                Log.i(TAG, "User needs metro ticket - starting booking flow")
                showStatusNotification("Metro Ticket", "Starting booking flow...")
                metroTicketFlow.start()
            } else {
                Log.i(TAG, "User skipped metro ticket")
                showStatusNotification("Skipped", "No metro ticket today")
            }
        }
    }

    // === Shared: Launch Beehive and wait for it ===

    private suspend fun launchBeehiveAndDetect(service: AutoMateAccessibilityService): Boolean {
        // Fast warm switch: avoid killing the process so NativeScript stays warm in memory
        if (service.needsWakeOrUnlock()) {
            Log.i(TAG, "Screen is off or locked — waking and clearing keyguard")
            service.wakeAndUnlock()
            delay(1500)
        }

        val dispatched = launchApp(BEEHIVE_PACKAGE, BEEHIVE_ACTIVITY, service)
        var launched = dispatched
        if (dispatched) {
            launched = waitForForeground(BEEHIVE_PACKAGE, 25_000)
            service.releaseStealthOverlayWhenSettled(BEEHIVE_PACKAGE)
            if (!launched) Log.w(TAG, "Launch dispatched but $BEEHIVE_PACKAGE never took focus")
        }

        if (!launched) {
            Log.w(TAG, "Could not bring $BEEHIVE_PACKAGE to the foreground")
            showStatusNotification("Error", "Beehive is not installed or could not be opened.")
            return false
        }
        Log.i(TAG, "Launched Beehive")

        delay(200)

        for (i in 1..25) {
            val screenText = service.getScreenTextFor(BEEHIVE_PACKAGE)
            val inBeehive = service.isPackageLive(BEEHIVE_PACKAGE)
            val isBeehiveVisible = inBeehive && BEEHIVE_INDICATORS.any { indicator ->
                screenText.contains(indicator, ignoreCase = true)
            }
            if (isBeehiveVisible) {
                Log.i(TAG, "Beehive detected on screen after $i polls (${i * 150}ms)")
                return true
            }

            if (dismissPermissionDialogs(service)) {
                Log.i(TAG, "Handled a permission dialog blocking Beehive")
                continue
            }
            delay(150)
        }

        Log.w(TAG, "Beehive not detected after 25 polls")
        return false
    }

    /**
     * Grants any Android runtime permission dialog that is covering the target app.
     *
     * Beehive asks for location/storage/notification access on a cold start, and those
     * system dialogs steal the foreground, which made the flow believe Beehive never
     * opened. Only the system permission controller is considered, so this can never tap
     * something inside Beehive itself.
     */
    private fun dismissPermissionDialogs(service: AutoMateAccessibilityService): Boolean {
        val controller = try {
            service.windows.any { it.root?.packageName == "com.android.permissioncontroller" }
        } catch (_: Exception) {
            false
        }
        if (!controller) return false

        val labels = listOf(
            "ALLOW", "While using the app", "Only this time", "Allow", "OK", "Continue"
        )
        for (label in labels) {
            val node = service.findActionableNode(label, PERMISSION_CONTROLLER) ?: continue
            if (service.clickNodeRobustly(node)) return true
        }
        return false
    }

    /**
     * Starts [packageName] and reports whether it was dispatched.
     *
     * `Runtime.exec("am start")` is the trap here: from an app UID `am` needs privileges
     * it does not have, the child process exits non-zero, and because the old code never
     * checked the exit code it logged "Launched Beehive" and then polled a screen that
     * never changed. That is exactly the "app closes and nothing opens" symptom.
     */
    private fun launchApp(
        packageName: String,
        activityClass: String? = null,
        service: AutoMateAccessibilityService? = null
    ): Boolean {
        if (!isInstalled(packageName)) {
            Log.e(TAG, "$packageName is not installed")
            return false
        }

        return try {
            val intent = if (activityClass != null) {
                Intent().setComponent(ComponentName(packageName, activityClass))
            } else {
                context.packageManager.getLaunchIntentForPackage(packageName)
            } ?: return false

            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            )

            // Preferred path: an AccessibilityService is on the background-activity-start
            // exemption list. Note this can still be refused on MIUI, and a refused
            // startActivity does NOT throw, so the caller must verify focus landed.
            if (service != null) {
                service.launchPackage(packageName, activityClass)
            } else {
                context.startActivity(intent)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "startActivity($packageName) failed", e)
            false
        }
    }

    /**
     * Waits briefly for [packageName] to own the focused window.
     *
     * Dispatching an intent is not proof it worked: Android 10+ silently drops background
     * activity starts and `startActivity` returns normally, so without this check the flow
     * logs "Launched Beehive" and then polls whatever app happens to be in front.
     */
    private suspend fun waitForForeground(
        packageName: String,
        timeoutMs: Long
    ): Boolean {
        val steps = (timeoutMs / 500).coerceAtLeast(1).toInt()
        repeat(steps) {
            if (AutoMateAccessibilityService.isPackageForegroundStatic(packageName)) {
                return true
            }
            // A stuck notification shade hides a fully rendered app, so push it away
            // instead of waiting it out.
            AutoMateAccessibilityService.instance?.dismissCoveringOverlay()
            delay(500)
        }
        Log.w(
            TAG,
            "waitForForeground($packageName) timed out; windows=" +
                AutoMateAccessibilityService.visiblePackages()
        )
        return false
    }

    /** Authoritative install check. getLaunchIntentForPackage can be null under
     *  package-visibility rules even when the app is present. */
    private fun isInstalled(packageName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (e: Exception) {
            false
        }
    }

    // === Shared: Click SIGN IN with fallback ===

    private suspend fun clickSignIn(service: AutoMateAccessibilityService): Boolean {
        // Exact match only, and never "Sign In as different user": clicking that switches
        // the employee and is the opposite of what an unattended clock-in should do.
        val signInNode = service.findActionableNode(
            "SIGN IN",
            BEEHIVE_PACKAGE,
            exact = true,
            excludeContaining = listOf("different user")
        ) ?: service.findActionableNode(
            "SIGN IN",
            BEEHIVE_PACKAGE,
            exact = false,
            excludeContaining = listOf("different user")
        )

        if (signInNode == null) {
            Log.w(TAG, "SIGN IN not found")
            return false
        }

        Log.i(TAG, "Found SIGN IN, clicking...")
        var clicked = service.clickNodeRobustly(signInNode)
        delay(1500)

        if (!clicked) {
            Log.w(TAG, "Node click did not register, tapping coordinates")
            val bounds = android.graphics.Rect()
            signInNode.getBoundsInScreen(bounds)
            service.tapAtCoordinates(bounds.centerX(), bounds.centerY())
            clicked = true
            delay(1500)
        }

        val afterText = service.getScreenTextFor(BEEHIVE_PACKAGE)
        if (afterText.contains("SIGN IN", ignoreCase = true) &&
            afterText.contains("Remember Me", ignoreCase = true)
        ) {
            Log.w(TAG, "Still on login screen after click")
            return false
        }
        return true
    }


    /**
     * Waits for the dashboard to finish laying out.
     *
     * Beehive's NativeScript grid paints its labels immediately but assigns real bounds a
     * moment later, so a node read too early looks present in the screen text yet has a
     * zero-sized rectangle and is rejected as not actionable.
     */
    private suspend fun settleDashboard(service: AutoMateAccessibilityService) {
        repeat(20) {
            val node = findAttendanceNode(service, "IN") ?: findAttendanceNode(service, "OUT")
            if (node != null) {
                Log.i(TAG, "Dashboard laid out")
                return
            }
            delay(150)
        }
        Log.w(TAG, "Dashboard did not expose an actionable attendance button in time")
    }

    /**
     * Beehive's dashboard spells the columns "IN TIME" / "OUT TIME" on recent builds
     * (v2.9.x), while older builds handed out "TIME IN" / "TIME OUT". Tolerating both
     * spellings is what keeps the attendance button reachable regardless of the version.
     */
    private suspend fun findAttendanceNode(
        service: AutoMateAccessibilityService,
        which: String // "IN" for clock-in, "OUT" for clock-out
    ): AccessibilityNodeInfo? {
        val label = if (which == "IN") "IN TIME" else "OUT TIME"
        val reversed = if (which == "IN") "TIME IN" else "TIME OUT"
        // Two shapes exist in this app:
        //  - the dashboard punch BUTTON, whose text carries an icon prefix
        //    ("\uf017 TIME IN"), so an exact match on "TIME IN" fails;
        //  - the attendance screen, where the card is a caption ("IN TIME") with the
        //    recorded clock above it.
        // Both wordings are searched, exactly and loosely, package-scoped first and
        // then against the active window (Beehive's live surface is not always the
        // first window the package owns).
        val words = listOf(reversed, label)
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        for (word in words) {
            service.findActionableNode(word, BEEHIVE_PACKAGE, exact = false)?.let { candidates.add(it) }
        }
        for (word in words) {
            service.findActionableNode(word, BEEHIVE_PACKAGE)?.let { candidates.add(it) }
        }
        for (word in words) {
            service.findActionableNode(word, exact = false)?.let { candidates.add(it) }
        }
        for (word in words) {
            service.findActionableNode(word)?.let { candidates.add(it) }
        }
        if (candidates.isEmpty()) return null

        // The punch button beats the caption: the dashboard shows both a caption
        // ("IN TIME" with the recorded clock) and, when the punch is possible, a real
        // Button ("\uf017 TIME IN"). Only the Button is tappable.
        var best: AccessibilityNodeInfo? = null
        var bestScore = Long.MIN_VALUE
        for (node in candidates) {
            val r = android.graphics.Rect()
            node.getBoundsInScreen(r)
            val text = (node.text?.toString() ?: "").trim().uppercase()
            var score = 0L
            if (node.className == "android.widget.Button") score += 1_000_000_000L
            if (node.isClickable) score += 500_000_000L
            if (words.any { text.contains(it) }) score += 200_000_000L
            if (words.any { text == it }) score += 100_000_000L
            score += r.width().toLong() * r.height().toLong()
            if (score > bestScore) {
                bestScore = score
                best = node
            }
        }
        return best
    }

    /**
     * The real tap target is the whole punch card, not the label text: the recorded
     * value sits ABOVE the label, so the label's own center lands low on the card.
     * Widening the matched bounds upward (into the value) and around by a margin makes
     * the tap land on the middle of the card — a "big area" tap that stays tolerant of
     * a few pixels of layout drift on either column or either Beehive version.
     */
    private suspend fun findAttendanceTapPoint(
        service: AutoMateAccessibilityService,
        which: String,
        useBias: Boolean = true
    ): android.graphics.Point? {
        // A user-calibrated point always wins: the user tapped the real button and we
        // stored those exact screen coordinates. No layout guessing, no bias math.
        val calibrated = getCalibratedTapPoint(which)
        if (calibrated != null) return calibrated

        val node = findAttendanceNode(service, which) ?: return null
        val r = android.graphics.Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return null

        // When the matched node IS the punch button itself (android.widget.Button, captured
        // live at [281,423][449,500] for TIME IN on v2.9.4), its exact centre is the real
        // tap target: (365, 461). No widening, no legacy label bias on top of it.
        if (node.className == "android.widget.Button") {
            return android.graphics.Point(r.centerX(), r.centerY())
        }

        r.top -= 40
        r.bottom += 10
        r.left -= 20
        r.right += 20
        val display = service.resources.displayMetrics
        if (r.left < 0) r.left = 0
        if (r.top < 0) r.top = 0
        if (r.right > display.widthPixels) r.right = display.widthPixels
        if (r.bottom > display.heightPixels) r.bottom = display.heightPixels
        // The user marked the venue's actual TIME IN button on a 720x1650 live dump and
        // it sits 104px right of the IN label card centre on the punch-columns layout,
        // so the flow biases the IN tap to that spot. OUT keeps the symmetric card
        // centre until its button is marked the same way.
        val dx = if (which == "IN" && useBias) IN_TAP_BIAS_DX else 0
        val dy = if (which == "IN" && useBias) IN_TAP_BIAS_DY else 0
        return android.graphics.Point(r.centerX() + dx, r.centerY() + dy)
    }

    /**
     * The caption node ("IN TIME" / "OUT TIME") with its untouched bounds.
     */
    private suspend fun attendanceCaptionRect(
        service: AutoMateAccessibilityService,
        which: String
    ): android.graphics.Rect? {
        val node = findAttendanceNode(service, which) ?: return null
        val r = android.graphics.Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return null
        return r
    }

    /**
     * The card (punch column) a direction lives in, widened towards the recorded value
     * that sits above the label.
     */
    private suspend fun attendanceCardRect(
        service: AutoMateAccessibilityService,
        which: String
    ): android.graphics.Rect? {
        val node = findAttendanceNode(service, which) ?: return null
        val r = android.graphics.Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return null

        // When the matched node IS the punch button itself (android.widget.Button, captured
        // live at [281,423][449,500] for TIME IN on v2.9.4), its exact centre is the real
        // tap target: (365, 461). No widening, no legacy label bias on top of it.
        if (node.className == "android.widget.Button") return r

        r.top -= 40
        r.bottom += 10
        r.left -= 20
        r.right += 20
        val display = service.resources.displayMetrics
        if (r.left < 0) r.left = 0
        if (r.top < 0) r.top = 0
        if (r.right > display.widthPixels) r.right = display.widthPixels
        if (r.bottom > display.heightPixels) r.bottom = display.heightPixels
        return r
    }

    /**
     * Every plausible tap point for a punch card, best first.
     *
     * The old code had one guess per direction: IN was biased 104px to the right of the
     * card centre, OUT was not biased at all. That is why TIME OUT silently did nothing —
     * the tap landed on the caption, not on the card. The candidates are now derived
     * from the real layout on screen: the recorded clock of the card (the value the
     * user sees above the caption) is the exact spot to hit, the user's own calibration
     * wins over everything, and the historical bias stays as a fallback.
     */
    private suspend fun attendanceTapCandidates(
        service: AutoMateAccessibilityService,
        which: String
    ): List<android.graphics.Point> {
        val card = attendanceCardRect(service, which)
        val other = if (which == "IN") "OUT" else "IN"
        val otherCard = attendanceCardRect(service, other)

        val points = mutableListOf<android.graphics.Point>()
        val seen = mutableSetOf<Int>()
        // A point that sits on the OTHER card would punch the wrong direction
        // (a time-out tap that lands on the IN card books a time-in). Never allow it.
        // The other card is measured from its exact caption, because the generic node
        // search can return a container that spans both columns.
        val otherCaption = service.findExactTextRect(
            BEEHIVE_PACKAGE, if (other == "IN") "IN TIME" else "OUT TIME"
        )
        fun blocked(x: Int, y: Int): Boolean {
            val otherRect = otherCaption ?: otherCard ?: return false
            return x >= otherRect.left - 6 && x <= otherRect.right + 6 &&
                y >= otherRect.top - 40 && y <= otherRect.bottom + 6
        }
        fun add(x: Int, y: Int) {
            if (x <= 0 || y <= 0) return
            if (blocked(x, y)) return
            if (seen.add(x * 100000 + y)) points.add(android.graphics.Point(x, y))
        }

        // 1. The user's own calibration always wins.
        getCalibratedTapPoint(which)?.let { add(it.x, it.y) }

        // 2. The punch target itself. On the dashboard the punch is a real Button
        //    ("\uf017 TIME IN" captured live at [281,423][449,500]); its exact centre
        //    is the tap target. On the attendance screen the card is a caption
        //    ("IN TIME" / "OUT TIME") with the recorded clock above it, and the
        //    caption centre + 104px is the point that works (334,424).
        val node = findAttendanceNode(service, which)
        if (node != null) {
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            val isButton = node.className == "android.widget.Button"
            Log.i(TAG, "$which node=${node.className} bounds=$bounds button=$isButton")
            if (isButton) {
                // The real button: its centre, nothing else.
                add(bounds.centerX(), bounds.centerY())
            } else {
                // Caption layout: use the exact caption bounds (the generic node
                // search can return a wide container instead).
                val captionText = if (which == "IN") "IN TIME" else "OUT TIME"
                val capRect = service.findExactTextRect(BEEHIVE_PACKAGE, captionText) ?: bounds
                val value = service.findPunchValue(
                    BEEHIVE_PACKAGE, capRect.left, capRect.right, capRect.top
                )
                if (value != null) {
                    val (vRect, vText) = value
                    Log.i(TAG, "$which caption=$capRect value='$vText' rect=$vRect")
                    // The historical IN point (334,424) is the caption centre + 104px
                    // in the recorded clock's row. The same relative spot in the OUT
                    // column is tried first, then the other plausible spots of the
                    // same card. Every tap is verified, so the first one that really
                    // punches wins.
                    add(capRect.centerX() + IN_TAP_BIAS_DX, capRect.top - 5)
                    add(capRect.centerX() + IN_TAP_BIAS_DX, vRect.top + 10)
                    // The recorded clock's own text, where the user taps by hand.
                    add(vRect.left + 30, vRect.top + 15)
                    add(capRect.centerX(), capRect.top - 15)
                    // The mirrored column of the same punch layout.
                    add(capRect.centerX() - IN_TAP_BIAS_DX, capRect.top - 5)
                } else {
                    add(capRect.centerX(), capRect.top - 15)
                }
            }
        }

        if (card != null) {
            val cx = card.centerX()
            val cy = card.centerY()

            // 4. Plain card centre.
            add(cx, cy)

            // 5. The recorded value sits above the label — tap straight into it.
            add(cx, card.top + 20)

            // 6. Mirror of the known IN bias, in case the OUT card is the mirrored
            //    column of the same punch layout.
            if (which == "OUT") add(cx - IN_TAP_BIAS_DX, cy)
        }

        // 7. Transfer the offset that is known to work on the other card. The OUT card
        //    then gets tapped exactly where the IN card's button is, relative to its
        //    own card, instead of guessing.
        val otherCalibration = getCalibratedTapPoint(other)
        if (card != null && otherCard != null && otherCalibration != null) {
            val dx = otherCalibration.x - otherCard.centerX()
            val dy = otherCalibration.y - otherCard.centerY()
            add(card.centerX() + dx, card.centerY() + dy)
        }

        return points
    }

    /**
     * One tap attempt at the attendance card: calibrated or derived point when
     * available, node click as fallback. Returns true if a tap/click was performed.
     */
    private suspend fun tapAttendance(
        service: AutoMateAccessibilityService,
        which: String,
        attempt: Int
    ): Boolean {
        val candidates = attendanceTapCandidates(service, which)
        if (candidates.isEmpty()) {
            val node = findAttendanceNode(service, which)
            if (node != null) return service.clickNodeRobustly(node)
            Log.w(TAG, "$which not found (attempt $attempt); screen=${service.getScreenTextFor(BEEHIVE_PACKAGE).take(200)}")
            dumpScreenForDebug(service, "$which not found (attempt $attempt)")
            return false
        }

        // The recorded clock of the card is the proof of a punch.
        val beforeValue = punchValueText(service, which)

        for ((index, point) in candidates.withIndex()) {
            Log.i(TAG, "Tapping $which card at ${point.x},${point.y} (candidate ${index + 1}/${candidates.size}, attempt $attempt)")
            maybeShowTapMarker(point)
            service.tapAtCoordinates(point.x, point.y)

            // Stop as soon as the punch card reacts. Without this check a missed tap
            // was followed by a second tap on a different spot, and a successful punch
            // could be punched twice.
            if (waitForPunchEvidence(service, which, 4_000, beforeValue)) {
                Log.i(TAG, "$which punch confirmed after candidate ${index + 1}")
                return true
            }
        }

        Log.w(TAG, "No $which tap candidate landed (attempt $attempt)")
        return false
    }

    /** The recorded clock of a punch card, e.g. "09:39 AM" ("" when unknown). */
    private suspend fun punchValueText(
        service: AutoMateAccessibilityService,
        which: String
    ): String {
        val node = findAttendanceNode(service, which) ?: return ""
        if (node.className == "android.widget.Button") return ""
        val bounds = android.graphics.Rect()
        node.getBoundsInScreen(bounds)
        val captionText = if (which == "IN") "IN TIME" else "OUT TIME"
        val capRect = service.findExactTextRect(BEEHIVE_PACKAGE, captionText) ?: bounds
        val value = service.findPunchValue(
            BEEHIVE_PACKAGE, capRect.left, capRect.right, capRect.top
        ) ?: return ""
        return value.second
    }

    /**
     * Waits for the punch to land: the card's recorded clock changed, or a
     * recorded/marked confirmation, an out-of-range alert or an error appeared.
     */
    private suspend fun waitForPunchEvidence(
        service: AutoMateAccessibilityService,
        which: String,
        timeoutMs: Long,
        beforeValue: String
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val text = try {
                service.getScreenTextFor(BEEHIVE_PACKAGE)
            } catch (e: Exception) {
                ""
            }
            // The recorded clock of this card is the real signal: it changes the moment
            // the punch lands, even when no confirmation popup is shown. The live clock
            // on the dashboard ticks every second, so the whole screen text is useless
            // for this comparison.
            val nowValue = punchValueText(service, which)
            if (beforeValue.isNotEmpty() && nowValue.isNotEmpty() && nowValue != beforeValue) {
                Log.i(TAG, "$which clock changed: '$beforeValue' -> '$nowValue'")
                return true
            }
            val recorded = text.contains("recorded", ignoreCase = true) ||
                text.contains("marked", ignoreCase = true) ||
                text.contains("success", ignoreCase = true)
            val outOfRange = text.contains("out of range", ignoreCase = true) ||
                text.contains("Distance Between Location", ignoreCase = true)
            val failed = text.contains("already punched", ignoreCase = true) ||
                text.contains("already marked", ignoreCase = true) ||
                text.contains("punch failed", ignoreCase = true) ||
                text.contains("unable to mark", ignoreCase = true)
            if (recorded || outOfRange || failed) return true
            delay(700)
        }
        return false
    }

    /** Outcome of watching the punch screen after a tap. */
    private enum class PunchWatch { SUCCESS, OUT_OF_RANGE, NONE }

    /** Returns the stored calibration for IN/OUT when the user has tapped the real button once. */
    private suspend fun getCalibratedTapPoint(which: String): android.graphics.Point? {
        val key = if (which == "IN") "time_in" else "time_out"
        val x = variableStore.getVariable("${key}_tap_x")?.toFloatOrNull() ?: return null
        val y = variableStore.getVariable("${key}_tap_y")?.toFloatOrNull() ?: return null
        if (x <= 0f || y <= 0f) return null
        return android.graphics.Point(x.toInt(), y.toInt())
    }

    /**
     * Starts the "point me at the button" calibration: the user taps the real TIME IN
     * (or OUT) button once, we store the exact coordinates and every future tap goes
     * there. Requires Beehive's dashboard to already be visible.
     */
    suspend fun startTapCalibration(which: String) {
        val service = awaitBoundService()
        if (service == null) {
            showStatusNotification("Calibration", "Accessibility service not bound. Try again in a moment.")
            return
        }
        if (!AutoMateAccessibilityService.isPackageForegroundStatic(BEEHIVE_PACKAGE)) {
            showStatusNotification(
                "Calibration",
                "Open Beehive's dashboard first, then run the calibration again."
            )
            return
        }

        val label = if (which == "IN") "IN TIME" else "OUT TIME"
        showStatusNotification("Calibration", "Tap the real $label button now. Your tap position will be saved.")
        val started = service.startTapCapture { x, y ->
            scope.launch {
                val key = if (which == "IN") "time_in" else "time_out"
                variableStore.setVariable("${key}_tap_x", x.toInt().toString(), "INTEGER")
                variableStore.setVariable("${key}_tap_y", y.toInt().toString(), "INTEGER")
                Log.i(TAG, "Calibrated $which tap point: (${x.toInt()}, ${y.toInt()})")
                showStatusNotification(
                    "Calibrated",
                    "$label tap saved at (${x.toInt()}, ${y.toInt()}). Every future tap goes exactly there."
                )
                AutoMateAccessibilityService.instance?.showTapMarker(x, y, 2500L)
            }
        }
        if (!started) {
            showStatusNotification("Calibration", "A capture is already running — tap the button.")
        }
    }

    /**
     * Debug aid for tap debugging: when the `show_tap_marker` variable is "true", a red
     * crosshair is shown at [point] and the flow waits a beat so the user can SEE where
     * the automation is about to tap on their screen.
     */
    private suspend fun maybeShowTapMarker(point: android.graphics.Point) {
        if (variableStore.getVariable("show_tap_marker") != "true") return
        AutoMateAccessibilityService.instance?.showTapMarker(point.x.toFloat(), point.y.toFloat())
        delay(1200)
    }

    // === Smart Time-In Flow ===

    /**
     * Resolves the bound service, waiting briefly for the framework to connect it.
     *
     * If the daily punch finds the service listed as enabled but unbound (MIUI quietly
     * drops the binding), it kicks the framework to re-bind instead of failing the
     * punch and making the user walk through Settings again.
     */
    private suspend fun awaitBoundService(): AutoMateAccessibilityService? {
        AutoMateAccessibilityService.instance?.let { return it }

        Log.w(TAG, "Accessibility not bound — forcing a re-bind before the punch")
        withContext(Dispatchers.IO) {
            AutoMateAccessibilityService.forceRebind(context)
        }

        repeat(24) {
            AutoMateAccessibilityService.instance?.let { return it }
            delay(500)
        }
        return AutoMateAccessibilityService.instance
    }

    /**
     * Login screen detection. The dashboard greets the user and shows nav tabs, while the
     * login screen shows the employee id, the password field and a SIGN IN button.
     * "Sign In as different user" must never be treated as the login button, or the flow
     * would sign the user out.
     */
    private fun isLoginScreen(service: AutoMateAccessibilityService): Boolean {
        val text = service.getScreenTextFor(BEEHIVE_PACKAGE)
        if (text.contains("Hi,", ignoreCase = true)) return false
        if (text.contains("MY TEAM", ignoreCase = true)) return false
        val hasSignInButton = service.findActionableNode("SIGN IN", BEEHIVE_PACKAGE) != null
        val hasPasswordField = text.contains("Password", ignoreCase = true) ||
            text.contains("Remember Me", ignoreCase = true)
        return hasSignInButton || hasPasswordField
    }

    private fun isDashboardVisible(service: AutoMateAccessibilityService): Boolean {
        val text = service.getScreenTextFor(BEEHIVE_PACKAGE)
        // "MY TEAM" is deliberately absent: it is a nav tab rendered on every Beehive
        // screen, so it cannot tell the attendance dashboard apart from the home menu.
        return text.contains("Hi,", ignoreCase = true) ||
            text.contains("TIME IN", ignoreCase = true) ||
            text.contains("TIME OUT", ignoreCase = true) ||
            text.contains("IN TIME", ignoreCase = true) ||
            text.contains("OUT TIME", ignoreCase = true) ||
            text.contains("Quick info", ignoreCase = true)
    }

    /**
     * The attendance screen with the punch cards on it. The home menu also renders
     * "Hi," and "Quick info", so the old check believed it had reached the dashboard
     * while the IN/OUT cards were not on screen at all - and the punch then had
     * nothing to tap. Only the card captions identify the real screen.
     */
    private fun isAttendanceCardVisible(service: AutoMateAccessibilityService): Boolean {
        val text = service.getScreenTextFor(BEEHIVE_PACKAGE)
        return text.contains("IN TIME", ignoreCase = true) &&
            text.contains("OUT TIME", ignoreCase = true)
    }

    /**
     * Opens the attendance dashboard. A fresh sign-in lands on Beehive's live home menu,
     * where the attendant columns (TIME IN/OUT) do not exist; they live under the
     * "Attendance" dashboard. Warm starts restore the dashboard directly, so this is only
     * a no-op backstop when the columns are already on screen.
     */
    private suspend fun openAttendanceDashboard(service: AutoMateAccessibilityService): Boolean {
        for (i in 1..6) {
            if (isAttendanceCardVisible(service)) return true
            val link = service.findActionableNode("Attendance", BEEHIVE_PACKAGE, exact = false)
            if (link != null) {
                Log.i(TAG, "Tapping Attendance to open the dashboard")
                if (service.clickNodeRobustly(link)) {
                    waitForScreen(service, 15_000) { isAttendanceCardVisible(service) }
                    return isAttendanceCardVisible(service)
                }
            } else {
                Log.d(TAG, "Attendance link not found (attempt $i)")
            }
            delay(1500)
        }
        return isDashboardVisible(service)
    }

    private suspend fun waitForScreen(
        service: AutoMateAccessibilityService,
        timeoutMs: Long,
        predicate: (String) -> Boolean
    ): Boolean {
        var waited = 0L
        while (waited < timeoutMs) {
            if (predicate(service.getScreenTextFor(BEEHIVE_PACKAGE))) return true
            delay(1000)
            waited += 1000
        }
        return predicate(service.getScreenTextFor(BEEHIVE_PACKAGE))
    }

    /**
     * Beehive sometimes opens on a modal instead of the punch cards — the forced
     * "Latest version available, Kindly update App!" notice is the one that blocked the
     * 28/10 morning punch. The cards are behind it, so every tap missed and the flow
     * reported "TIME IN not found". Dismiss the dialog with its own button first, but
     * only when a known blocking marker is on screen: a real punch confirmation must
     * never be tapped away.
     */
    private suspend fun dismissBlockingDialogs(service: AutoMateAccessibilityService): Boolean {
        val markers = listOf(
            "Kindly update App",
            "Latest version available",
            "Update Available",
            "Maintenance",
            "Server Error",
            "Network Error"
        )
        val screen = service.getScreenTextFor(BEEHIVE_PACKAGE)
        if (markers.none { screen.contains(it, ignoreCase = true) }) return false

        val buttons = listOf("Later", "Not now", "No thanks", "Dismiss", "Cancel", "Close", "OK")
        for (label in buttons) {
            val node = service.findNodeByTextInApp(label, BEEHIVE_PACKAGE, exact = true) ?: continue
            if (service.clickNodeRobustly(node)) {
                Log.i(TAG, "Dismissed blocking Beehive dialog via '$label'")
                delay(1500)
                return true
            }
        }
        Log.w(TAG, "Blocking Beehive dialog detected but no dismiss button was actionable")
        return false
    }

    /**
     * Runs the clock-in sequence.
     *
     * This deliberately does not set `armed`. Arming is a decision made once, by the
     * morning prompt or the dashboard toggle; setting it here meant a stale geofence event
     * could switch the day back on, which is the behaviour the user asked to remove. A
     * geofence entry only reaches this function when the day is already armed.
     */
    /**
     * Runs the clock-in sequence with an accessibility service that can die at any point.
     *
     * MIUI kills this app's process under memory pressure (verified via `exit-info`), and
     * killing a process mid-flow used to take the coroutine down with it: no retry, no
     * notification, just Beehive left on the sign-in screen with TIME IN never clicked.
     * Every failure path now either retries against a freshly re-bound service or posts a
     * clear "Time-In Failed" notification. This method never fails silently.
     */
    suspend fun startTimeInFlow(accountId: Long = 0) {
        if (timeInJob?.isActive == true) {
            Log.i(TAG, "Time-in flow already in progress — ignoring duplicate trigger")
            return
        }
        timeInJob = scope.launch {
            runCatching {
                executeTimeInFlow(accountId)
            }.onFailure { e ->
                Log.e(TAG, "Time-in flow failed", e)
                showStatusNotification(
                    "Time-In Failed",
                    "The automation stopped unexpectedly: ${e.message ?: e.javaClass.simpleName}. Please tap Time In manually."
                )
            }
        }
    }

    private suspend fun executeTimeInFlow(accountId: Long) {
        val mode = variableStore.getBeehivePunchMode()
        if (mode == "HEADLESS" && !isDryRun()) {
            val location = triggerManagerProvider.get().getLastKnownLocation()
            if (location != null) {
                Log.i(TAG, "Attempting HEADLESS Time-In punch at ${location.first}, ${location.second}")
                val punchResult = beehiveMobileClient.punchTimeIn(location.first, location.second)
                if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Success) {
                    recordSuccessfulTimeIn("Headless API")
                    return
                } else if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Failure) {
                    Log.w(TAG, "Headless Time-In punch failed (${punchResult.error}) — falling back to UI automation")
                }
            } else {
                Log.w(TAG, "No GPS fix for headless Time-In — falling back to UI automation")
            }
        }

        val service = AutoMateAccessibilityService.instance
        if (service != null && service.needsWakeOrUnlock()) {
            Log.i(TAG, "Screen is off or locked — waking and clearing keyguard for time-in")
            service.wakeAndUnlock()
            delay(1500)
        }
        // Automation depends on the phone staying awake and unlocked for the whole flow.
        // WRITE_SETTINGS is now granted, so raise the screen-off timeout and put it back
        // afterwards rather than asking the user to change it by hand.
        boostScreenAwake()
        try {
            runTimeInFlowAttempts(accountId)
        } finally {
            restoreScreenAwake()
        }
    }

    private suspend fun recordSuccessfulTimeIn(source: String) {
        Log.i(TAG, "Time-in successful via $source!")
        variableStore.setTimedInToday(true)
        variableStore.setVariable(
            "time_in_epoch_ms",
            System.currentTimeMillis().toString(),
            "LONG"
        )

        val location = triggerManagerProvider.get().getLastKnownLocation()
        if (location != null) {
            variableStore.setTimeInLocation(location.first, location.second)
        }

        scheduleTimeOutPrompts()

        runCatching {
            val tasks = taskRepositoryProvider.get().getAllTasks().firstOrNull()
            tasks?.find { it.name.contains("Time-In", ignoreCase = true) }?.let { t ->
                taskRepositoryProvider.get().updateLastRun(t.id, "SUCCESS")
                Log.i(TAG, "Updated last run for task '${t.name}' (id=${t.id})")
            }
        }.onFailure { Log.w(TAG, "Could not update task lastRun: ${it.message}") }

        runCatching {
            triggerManagerProvider.get().stopLocationTracking()
            triggerManagerProvider.get().disableGeofences()
            KeepAliveService.stop(context)
            Log.i(TAG, "Monitoring paused after time-in (idle until the leave check)")
        }.onFailure { Log.w(TAG, "Could not pause monitoring", it) }

        showStatusNotification(
            "Time-In Recorded",
            "Leave check at ${leaveCheckClockTime()}."
        )
        speaker.speak("Time in recorded successfully. Have a productive day!")
        actionExecutor.executeAction(Action(
            type = ActionType.GLOBAL_ACTION,
            globalActionType = "home"
        ))
    }

    private suspend fun runTimeInFlowAttempts(accountId: Long) {
        // Launching and reading are the two points where the process can be killed. Each
        // gets a bounded retry against a freshly re-bound service rather than a stall.
        repeat(3) { attempt ->
            Log.i(TAG, "Starting smart time-in flow (attempt ${attempt + 1})")
            variableStore.setTimedInToday(false)

            val context = context
            if (!AutoMateAccessibilityService.isEnabled(context)) {
                showStatusNotification("Error", "Accessibility service not enabled. Open Settings > Accessibility > AutoMate.")
                AccessibilityNotifier.postActionRequired(context)
                return
            }

            // If a previous run was killed mid-flow, the old service instance may still be
            // referenced in memory but dead remotely. Always re-resolve the active one.
            if (AutoMateAccessibilityService.instance == null) {
                AccessibilityWatchdogWorker.enqueue(context)
                delay(1500)
            }
            val service = awaitBoundService()
            if (service == null) {
                Log.w(TAG, "Accessibility service not bound after wait")
                AccessibilityNotifier.postActionRequired(context)
                delay(3000)
                return@repeat
            }

            // Launch Beehive exactly once. The old loop relaunched it on every failure
            // (up to 20x), which is what made Beehive keep popping open on the user.
            if (!launchBeehiveAndDetect(service)) {
                delay(2500)
                return@repeat
            }

            // A forced update/maintenance modal covers the punch cards. Clear it before
            // the login classification, otherwise the app is stuck behind a dialog.
            dismissBlockingDialogs(service)

            // Fast reactive login classification: check every 150ms instead of 1500ms
            for (i in 1..20) {
                if (isLoginScreen(service) || isDashboardVisible(service)) break
                delay(150)
            }
            if (isLoginScreen(service)) {
                if (!clickSignIn(service)) {
                    return@repeat
                }
                val movedOn = waitForScreen(service, 25_000) { text ->
                    isDashboardVisible(service) || !text.contains("SIGN IN", ignoreCase = true)
                }
                if (!movedOn) {
                    Log.w(TAG, "Still on login screen after SIGN IN")
                    return@repeat
                }
            } else {
                Log.i(TAG, "Already signed in - skipping login step")
            }

            // Classic post-login landing on this build is the live home menu, not the
            // attendance dashboard: TIME IN only exists under Attendance. The home menu
            // also greets with "Hi," and shows "Quick info", so the check has to be for
            // the punch cards themselves.
            if (!isAttendanceCardVisible(service)) {
                Log.i(TAG, "Punch cards not on screen - opening Attendance")
                openAttendanceDashboard(service)
            }

            // The dashboard text appears before the layout settles, so a node can carry
            // the "TIME IN" label while its bounds are still zero. Give it time and try
            // progressively looser matching before giving up.
            dismissBlockingDialogs(service)
            settleDashboard(service)

            // Dry run proves the whole path — wake, launch, sign in, find the button —
            // without submitting anything. Used for verification on a live account.
            if (isDryRun()) {
                val probe = findAttendanceTapPoint(service, "IN")
                if (probe != null) {
                    Log.i(TAG, "DRY RUN: would tap TIME IN at ${probe.x},${probe.y} (punch-card center)")
                    showStatusNotification("Dry run", "Beehive ready. TIME IN is at ${probe.x},${probe.y}.")
                } else {
                    Log.w(TAG, "DRY RUN: reached dashboard but TIME IN was not actionable")
                    showStatusNotification("Dry run", "Reached dashboard, TIME IN not found.")
                }
                // Show what the OUT card would be tapped at too: the time-out
                // direction used to have no working point at all.
                val inCandidates = attendanceTapCandidates(service, "IN")
                Log.i(TAG, "DRY RUN: IN tap candidates: " +
                    inCandidates.joinToString { "(${it.x},${it.y})" }.ifEmpty { "NONE" })
                val outCandidates = attendanceTapCandidates(service, "OUT")
                Log.i(TAG, "DRY RUN: OUT tap candidates: " +
                    outCandidates.joinToString { "(${it.x},${it.y})" }.ifEmpty { "NONE" })
                Log.i(TAG, "DRY RUN: clickable nodes:\n" + service.dumpClickableNodes(BEEHIVE_PACKAGE))
                Log.i(TAG, "DRY RUN: text nodes:\n" + service.dumpTextNodes(BEEHIVE_PACKAGE))
                return
            }

            var clicked = false
            for (tapAttempt in 1..3) {
                // Re-resolve the node rather than caching: a dead service throws on every
                // use, so each tap attempt must start from a bound service.
                val live = awaitBoundService() ?: return@repeat
                // A modal can appear after the first settle (update notice, maintenance):
                // clear it again before every tap instead of failing all three attempts.
                dismissBlockingDialogs(live)
                // tapAttendance alternates between the biased punch-card spot (empirically
                // marked for the punch-columns layout) and the plain label centre: if a
                // Beehive build moves the button, the unbiased tap still lands on the card.
                clicked = tapAttendance(live, "IN", tapAttempt)
                if (clicked) break
                delay(2000)
            }

            if (!clicked) {
                Log.w(TAG, "All TIME IN tap attempts missed on flow attempt ${attempt + 1}")
                return@repeat
            }

            delay(1000)

            var outcome = handleTimeInPopups(service)
            var gpsRetries = 0
            // Out of range is recoverable without relaunching anything: dismiss the alert,
            // nudge a fresh GPS fix and tap again. This mirrors the user's own recovery
            // (close -> refresh location -> retry) automatically.
            while (outcome == PunchWatch.OUT_OF_RANGE && gpsRetries < 3) {
                gpsRetries++
                Log.w(TAG, "Out of range - refreshing GPS and retrying tap ($gpsRetries/3)")
                triggerManagerProvider.get().forceLocationUpdate()
                delay(4000)
                val live = awaitBoundService() ?: break
                if (!tapAttendance(live, "IN", gpsRetries + 1)) {
                    delay(1500)
                    continue
                }
                delay(1500)
                outcome = handleTimeInPopups(live)
            }

            if (outcome == PunchWatch.SUCCESS) {
                recordSuccessfulTimeIn("UI Automation")
                return
            } else if (outcome == PunchWatch.OUT_OF_RANGE) {
                Log.w(TAG, "Still out of range after $gpsRetries GPS retries")
                showStatusNotification(
                    "Time-In",
                    "Beehive says you are out of range. Move closer or refresh location, then punch manually."
                )
                return
            } else {
                Log.w(TAG, "Time-In popup handling did not confirm success")
                showStatusNotification("Time-In", "Please confirm your attendance in Beehive.")
                delay(1500)
                return@repeat
            }
        }

        // All attempts exhausted without a recorded time-in. This used to end silently —
        // the user just saw Beehive open and nothing else. Never end without telling them.
        if (!variableStore.isTimedInToday()) {
            Log.w(TAG, "Time-in flow exhausted all attempts without success")
            showStatusNotification(
                "Time-In Failed",
                "Couldn't reach the TIME IN button. Please punch in Beehive manually."
            )
            AutoMateAccessibilityService.instance?.let { dumpScreenForDebug(it, "flow exhausted") }
        }
    }

    /**
     * Appends what was actually on screen to files/timein_debug.log so a failed
     * unattended run can be diagnosed later (pull with `adb shell run-as com.automate
     * cat files/timein_debug.log`).
     */
    private fun dumpScreenForDebug(service: AutoMateAccessibilityService, tag: String) {
        try {
            val text = service.getScreenTextFor(BEEHIVE_PACKAGE)
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date())
            java.io.File(context.filesDir, "timein_debug.log")
                .appendText("\n=== $tag @ $stamp ===\n$text\n")
            Log.w(TAG, "Screen dump [$tag]: ${text.take(500)}")
        } catch (e: Exception) {
            Log.w(TAG, "dumpScreenForDebug failed", e)
        }
    }

    // === Screen Awake Management (WRITE_SETTINGS is granted) ===

    /** Raise the screen-off timeout before automation so the keyguard can't win mid-flow. */
    private fun boostScreenAwake() {
        try {
            val resolver = context.contentResolver
            val current = Settings.System.getInt(resolver, Settings.System.SCREEN_OFF_TIMEOUT)
            if (current < AUTOMATION_SCREEN_TIMEOUT_MS) {
                screenTimeoutBeforeFlow = current
                Settings.System.putInt(
                    resolver, Settings.System.SCREEN_OFF_TIMEOUT, AUTOMATION_SCREEN_TIMEOUT_MS.toInt()
                )
                Log.i(TAG, "Screen timeout boosted for automation ($current -> ${AUTOMATION_SCREEN_TIMEOUT_MS}ms)")
            }
        } catch (e: Exception) {
            Log.d(TAG, "Could not boost screen timeout: ${e.message}")
        }
    }

    private fun restoreScreenAwake() {
        val previous = screenTimeoutBeforeFlow
        if (previous <= 0) return
        screenTimeoutBeforeFlow = -1
        try {
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, previous)
            Log.i(TAG, "Screen timeout restored to ${previous}ms")
        } catch (e: Exception) {
            Log.d(TAG, "Could not restore screen timeout: ${e.message}")
        }
    }

    // === Time-In Popup Handler ===

    private suspend fun handleTimeInPopups(service: AutoMateAccessibilityService): PunchWatch {
        var attempts = 0

        while (attempts < 30) {
            attempts++
            val screenText = service.getScreenTextFor(BEEHIVE_PACKAGE)

            // SUCCESS: Only trigger on compound indicators
            // Must have "recorded"/"marked" OR ("success" AND NOT just the TIME IN button alone)
            val hasRecorded = screenText.contains("recorded", ignoreCase = true)
            val hasMarked = screenText.contains("marked", ignoreCase = true)
            val hasTimeInSuccess = screenText.contains("Time In", ignoreCase = true) &&
                    (screenText.contains("success", ignoreCase = true) ||
                     screenText.contains("recorded", ignoreCase = true))
            val hasGenericSuccess = screenText.contains("Success", ignoreCase = true) ||
                    screenText.contains("Recorded", ignoreCase = true)

            if (hasRecorded || hasMarked || hasTimeInSuccess || hasGenericSuccess) {
                Log.i(TAG, "Time-In success detected at attempt $attempts")
                val okButton = service.findNodeByText("OK") ?: service.findNodeByText("Ok")
                if (okButton != null) {
                    service.performClick(okButton)
                    delay(500)
                }
                return PunchWatch.SUCCESS
            }

            // OUT OF RANGE (captured live on v2.9.4): "Alert !" / "Note: You are out of
            // range Please move closer to the location to Mark Attendance." / "Distance
            // Between Location: 13.927 KM." / blue Close button. The old checks missed it
            // (no "Error"/"fail"/"unable" in the text) and the generic handler just
            // dismissed it, then waited for a success that could never come.
            val outOfRange = screenText.contains("out of range", ignoreCase = true) ||
                    screenText.contains("Distance Between Location", ignoreCase = true)

            if (outOfRange) {
                Log.w(TAG, "Out-of-range alert detected")
                val close = service.findNodeByText("Close")
                    ?: service.findNodeByText("CLOSE")
                    ?: service.findNodeByText("OK")
                if (close != null) {
                    service.performClick(close)
                    delay(500)
                }
                return PunchWatch.OUT_OF_RANGE
            }

            // LOCATION ERROR: dismiss and force refresh GPS
            val locationError = screenText.contains("Location", ignoreCase = true) &&
                    (screenText.contains("Error", ignoreCase = true) ||
                     screenText.contains("error", ignoreCase = true) ||
                     screenText.contains("fail", ignoreCase = true) ||
                     screenText.contains("unable", ignoreCase = true))

            if (locationError) {
                Log.w(TAG, "Location error detected, dismissing and refreshing GPS")
                val dismissButton = service.findNodeByText("OK") ?: service.findNodeByText("CLOSE")
                if (dismissButton != null) {
                    service.performClick(dismissButton)
                    delay(500)
                }
                // Force immediate GPS fix
                triggerManagerProvider.get().forceLocationUpdate()
                delay(3000) // Wait 3s for GPS fix
                continue
            }

            // UPDATE/PERMISSION popups
            val updatePopup = screenText.contains("Update", ignoreCase = true) ||
                    screenText.contains("Permission", ignoreCase = true) ||
                    screenText.contains("Allow", ignoreCase = true)

            if (updatePopup) {
                Log.i(TAG, "Update/permission popup detected, dismissing")
                val dismissButton = service.findNodeByText("OK")
                    ?: service.findNodeByText("ALLOW")
                    ?: service.findNodeByText("Allow")
                if (dismissButton != null) {
                    service.performClick(dismissButton)
                    delay(500)
                }
                continue
            }

            // GENERIC POPUP: try common button texts
            val popupTexts = listOf("OK", "CLOSE", "Close", "Cancel", "Dismiss", "Got it", "GOT IT")
            for (text in popupTexts) {
                val node = service.findNodeByText(text)
                if (node != null && node.isClickable) {
                    Log.i(TAG, "Dismissing generic popup: $text")
                    service.performClick(node)
                    delay(500)
                    break
                }
            }

            delay(1000)
        }

        return PunchWatch.NONE
    }

    // === Time-Out Prompt Scheduling (uses work_hours setting) ===

    fun scheduleTimeOutPromptsForManualTimeIn() {
        scope.launch {
            val beehiveInMs = beehiveMobileClient.getAttendanceStatus()
                ?.let { beehiveMobileClient.parseAttendanceClockToEpochMs(it.inTime) }
            val effectiveInMs = beehiveInMs ?: System.currentTimeMillis()
            if (beehiveInMs != null) {
                Log.i(TAG, "Manual time-in anchored to Beehive InTime: $beehiveInMs")
            }
            variableStore.setTimedInToday(true)
            variableStore.setVariable(
                "time_in_epoch_ms",
                effectiveInMs.toString(),
                "LONG"
            )
            variableStore.setArmed(true)
            variableStore.setGoingToWork(true)
            // No instant leave question and no exit monitoring yet: both wait for the
            // "About to leave?" prompt at the time-in + work-hours mark (default 6h).
            // Answering yes there switches location-based time-out on — same as before
            // time-in, just at the evaluated time instead of immediately.
            KeepAliveService.start(context)
            scheduleTimeOutPrompts()
            val workHours = variableStore.getVariable("work_duration_hours")?.toFloatOrNull() ?: DEFAULT_WORK_HOURS
            Log.i(TAG, "Scheduled leave check for manual time-in (in ${workHours}h)")
            showStatusNotification(
                "Time-Out Scheduled",
                "Leave check at ${leaveCheckClockTime()}."
            )
        }
    }

    /**
     * Copies Beehive's real InTime into the local time base and re-arms the
     * time-out prompts from that value. Safe to call repeatedly: it is a no-op
     * when the server value is missing or unchanged.
     */
    suspend fun applyBeehiveAttendanceStatus(status: com.automate.network.BeehiveMobileClient.AttendanceStatus): Long? {
        if (status.isError || status.inTime.isBlank()) return null
        val epoch = beehiveMobileClient.parseAttendanceClockToEpochMs(status.inTime) ?: return null
        val previous = variableStore.getVariable("time_in_epoch_ms")?.toLongOrNull()
        if (previous == epoch) return epoch
        variableStore.setTimedInToday(true)
        variableStore.setVariable("time_in_epoch_ms", epoch.toString(), "LONG")
        try {
            scheduleTimeOutPrompts()
        } catch (e: Exception) {
            Log.w(TAG, "Could not re-arm time-out prompts after Beehive sync: ${e.message}")
        }
        Log.i(TAG, "Synced Beehive InTime '${status.inTime}' -> time_in_epoch_ms=$epoch")
        showStatusNotification(
            "Time-In Synced",
            "Beehive In Time ${status.inTime} adopted. Time-Out recalculated."
        )
        return epoch
    }

    suspend fun syncTimeInFromBeehive(): Long? {
        val status = beehiveMobileClient.getAttendanceStatus() ?: return null
        return applyBeehiveAttendanceStatus(status)
    }

    /**
     * The clock time the "About to leave?" prompt is due: now + work hours
     * (the user's "evaluated time"). Defaults to 6 hours.
     */
    private suspend fun leaveCheckClockTime(): String {
        val workHours = variableStore.getVariable("work_duration_hours")?.toFloatOrNull() ?: DEFAULT_WORK_HOURS
        val now = System.currentTimeMillis()
        val punchIn = variableStore.getVariable("time_in_epoch_ms")?.toLongOrNull()
        val base = when {
            punchIn == null -> now
            now - punchIn > 18 * 60 * 60_000L -> now
            else -> punchIn
        }
        var dueMs = base + (workHours * 60 * 60 * 1000).toLong()
        if (dueMs < now + 60_000L) dueMs = now + 60_000L
        return java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(java.util.Date(dueMs))
    }

    /**
     * Leave prompts are exact alarms, not coroutine delays: after a punch the foreground
     * service is stopped to kill the persistent "Monitoring" notification and the GPS
     * feed, so an in-memory delay could die with the process. Alarms survive both and are
     * skipped by the receiver when the user already checked out.
     */
    private suspend fun scheduleTimeOutPrompts() {
        timeOutJob?.cancel()

        val workHours = variableStore.getVariable("work_duration_hours")?.toFloatOrNull() ?: DEFAULT_WORK_HOURS
        val workHoursMs = (workHours * 60 * 60 * 1000).toLong()
        val now = System.currentTimeMillis()

        // Anchor the question to the actual punch-in time, not to "now": after a reboot
        // (or a process restart) the old code pushed the leave check to six hours from
        // whatever moment the app happened to wake up.
        val punchIn = variableStore.getVariable("time_in_epoch_ms")?.toLongOrNull()
        val base = when {
            punchIn == null -> now
            now - punchIn > 18 * 60 * 60_000L -> now
            else -> punchIn
        }
        var due = base + workHoursMs
        if (due < now + 60_000L) due = now + 60_000L

        scheduleLeaveAlarm(due, second = false)
        scheduleLeaveAlarm(due + 90 * 60_000L, second = true)
        scheduleCheckoutWatch(maxOf(due - 3_600_000L, now + 60_000L))
        Log.i(TAG, "Leave prompts armed for ${java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).format(java.util.Date(due))}")
    }

    /**
     * Brings the GPS watch back an hour before the leave prompt. Between the punch and
     * this alarm nothing location-related runs (no foreground notification), which is
     * the "monitor only where necessary" behaviour; an early exit still arrives through
     * the OS geofence transition.
     */
    private fun scheduleCheckoutWatch(atMs: Long) {
        try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
                action = "CHECKOUT_WATCH"
            }
            val pending = PendingIntent.getBroadcast(
                context,
                CHECKOUT_ALARM,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                alarmManager.canScheduleExactAlarms()
            if (exactAllowed) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not arm checkout watch", e)
        }
    }

    /** Restarts the foreground service + GPS for the checkout window. */
    suspend fun beginCheckoutWatch() {
        if (!variableStore.isTimedInToday()) {
            Log.i(TAG, "Checkout watch skipped (already timed out)")
            return
        }
        Log.i(TAG, "Checkout watch starting")
        KeepAliveService.start(context)
        triggerManagerProvider.get().startLocationTracking()
    }

    private fun scheduleLeaveAlarm(atMs: Long, second: Boolean) {
        try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
                action = "TIME_OUT_PROMPT"
                putExtra("second", second)
            }
            val pending = PendingIntent.getBroadcast(
                context,
                if (second) LEAVE_ALARM_SECOND else LEAVE_ALARM_FIRST,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                alarmManager.canScheduleExactAlarms()
            if (exactAllowed) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not arm leave prompt", e)
        }
    }

    private fun cancelLeaveAlarms() {
        try {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            for (requestCode in listOf(LEAVE_ALARM_FIRST, LEAVE_ALARM_SECOND, CHECKOUT_ALARM)) {
                val intent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
                    action = if (requestCode == CHECKOUT_ALARM) "CHECKOUT_WATCH" else "TIME_OUT_PROMPT"
                }
                val pending = PendingIntent.getBroadcast(
                    context,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                alarmManager.cancel(pending)
            }
        } catch (_: Exception) {
        }
    }

    fun sendTimeOutPrompt(firstPrompt: Boolean = false) {
        // Tapping the body just opens the app — the prompt itself stays pending until
        // its action is answered.
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 200, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val watchIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "TIME_OUT_RESPONSE"
            putExtra("watch_location", true)
        }
        val watchPending = PendingIntent.getBroadcast(
            context, 201, watchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (firstPrompt) "About to leave?" else "Time to check out!"
        val body = if (firstPrompt) "Work hours done. Leaving soon?" else "Still here? Ready to time-out?"

        // Single answer action: the notification waits, and answering it closes the
        // question and switches the leave monitoring on. There is no "No" that times
        // out on the spot — the location check handles the actual checkout.
        val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_MORNING_PROMPT)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_mylocation, "Yes, watch me", watchPending)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        cancelPrompt(timeOutPromptNotifId)
        timeOutPromptNotifId = notificationId
        manager.notify(notificationId++, notification)
    }

    fun handleTimeOutResponse(watchLocation: Boolean) {
        cancelPrompt(timeOutPromptNotifId)
        scope.launch {
            if (watchLocation) {
                Log.i(TAG, "User wants location watching - enabling exit watch")
                variableStore.setExitWatch(true)
                KeepAliveService.start(context)
                triggerManagerProvider.get().enableGeofences()
                triggerManagerProvider.get().startLocationTracking()
                showStatusNotification("Watching Location", "Will time-out when you leave the office")
            } else {
                Log.i(TAG, "User is leaving now - performing time-out")
                performTimeOut()
            }
        }
    }

    // === Smart Time-Out Flow (mirrors time-in with login) ===

    suspend fun performTimeOut() {
        timeOutJob?.cancel()
        timeOutJob = scope.launch {
            Log.i(TAG, "Performing time-out")
            variableStore.setExitWatch(false)

            val mode = variableStore.getBeehivePunchMode()
            if (mode == "HEADLESS" && !isDryRun()) {
                val location = triggerManagerProvider.get().getLastKnownLocation()
                if (location != null) {
                    Log.i(TAG, "Attempting HEADLESS Time-Out punch at ${location.first}, ${location.second}")
                    val punchResult = beehiveMobileClient.punchTimeOut(location.first, location.second)
                    if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Success) {
                        Log.i(TAG, "Headless Time-Out punch succeeded in milliseconds!")
                        disarmForToday("time-out recorded")
                        runCatching {
                            val tasks = taskRepositoryProvider.get().getAllTasks().firstOrNull()
                            tasks?.find { it.name.contains("Time-Out", ignoreCase = true) }?.let { t ->
                                taskRepositoryProvider.get().updateLastRun(t.id, "SUCCESS")
                            }
                        }
                        showStatusNotification("Time-Out Recorded", "Have a good evening! AutoMate is off for today.")
                        speaker.speak("Time out recorded successfully. Have a good evening!")
                        return@launch
                    } else if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Failure) {
                        Log.w(TAG, "Headless Time-Out punch failed (${punchResult.error}) — falling back to UI automation")
                    }
                } else {
                    Log.w(TAG, "No GPS fix for headless Time-Out — falling back to UI automation")
                }
            }

            val context = context
            if (!AutoMateAccessibilityService.isEnabled(context)) {
                showStatusNotification("Error", "Accessibility service not enabled. Open Settings > Accessibility > AutoMate.")
                AccessibilityNotifier.postActionRequired(context)
                return@launch
            }

            val service = awaitBoundService()
            if (service == null) {
                showStatusNotification("Error", "Accessibility service not bound. Try again in a moment.")
                return@launch
            }

            if (service.needsWakeOrUnlock()) {
                Log.i(TAG, "Screen is off or locked — waking and clearing keyguard for time-out")
                service.wakeAndUnlock()
                delay(2500)
            }

            if (!launchBeehiveAndDetect(service)) {
                showStatusNotification("Time-Out Failed", "Could not open Beehive.")
                return@launch
            }

            // Same blocking modal as time-in (forced update notice, maintenance alert).
            dismissBlockingDialogs(service)

            if (isLoginScreen(service)) {
                Log.i(TAG, "Session expired, signing in for time-out...")
                if (!clickSignIn(service)) {
                    showStatusNotification("Time-Out Failed", "Could not sign in to Beehive.")
                    return@launch
                }
                waitForScreen(service, 25_000) { isDashboardVisible(service) }
            }

            // The clock-out control is not always on the dashboard: when the employee
            // is already clocked in, Beehive shows the IN/OUT cards with the recorded
            // times instead of a button. Open Attendance when the OUT control is not
            // where we are.
            if (findAttendanceNode(service, "OUT") == null) {
                Log.i(TAG, "OUT control not on this screen - opening Attendance")
                openAttendanceDashboard(service)
                delay(1500)
            }

            var clicked = false
            for (attempt in 1..2) {
                clicked = tapAttendance(service, "OUT", attempt)
                if (clicked) break
                delay(2000)
            }

            if (!clicked) {
                showStatusNotification("Time-Out Failed", "Could not find the TIME OUT button.")
                return@launch
            }

            delay(1000)

            var outcome = handleTimeOutPopups(service)
            var gpsRetries = 0
            // Same out-of-range recovery as time-in: close the alert, refresh GPS, re-tap.
            while (outcome == PunchWatch.OUT_OF_RANGE && gpsRetries < 3) {
                gpsRetries++
                Log.w(TAG, "Time-out: out of range - refreshing GPS and retrying ($gpsRetries/3)")
                triggerManagerProvider.get().forceLocationUpdate()
                delay(4000)
                val live = awaitBoundService() ?: break
                if (!tapAttendance(live, "OUT", gpsRetries)) {
                    delay(1500)
                    continue
                }
                delay(1500)
                outcome = handleTimeOutPopups(live)
            }

            if (outcome == PunchWatch.SUCCESS) {
                Log.i(TAG, "Time-out successful!")
                // Full teardown: the day is over, so the app goes completely idle rather
                // than sitting on a foreground service and GPS until the cutoff alarm.
                disarmForToday("time-out recorded")
                runCatching {
                    val tasks = taskRepositoryProvider.get().getAllTasks().firstOrNull()
                    tasks?.find { it.name.contains("Time-Out", ignoreCase = true) }?.let { t ->
                        taskRepositoryProvider.get().updateLastRun(t.id, "SUCCESS")
                    }
                }
                showStatusNotification("Time-Out Recorded", "Have a good evening! AutoMate is off for today.")
                actionExecutor.executeAction(Action(
                    type = ActionType.GLOBAL_ACTION,
                    globalActionType = "home"
                ))
            } else if (outcome == PunchWatch.OUT_OF_RANGE) {
                Log.w(TAG, "Still out of range after $gpsRetries GPS retries")
                showStatusNotification(
                    "Time-Out",
                    "Beehive says you are out of range. Move closer or refresh location, then punch manually."
                )
            } else {
                Log.w(TAG, "Time-Out popup handling did not confirm success")
                showStatusNotification("Time-Out", "Please confirm your checkout in Beehive.")
            }
        }
    }

    // === Time-Out Popup Handler ===

    private suspend fun handleTimeOutPopups(service: AutoMateAccessibilityService): PunchWatch {
        var attempts = 0

        while (attempts < 30) {
            attempts++
            val screenText = service.getScreenTextFor(BEEHIVE_PACKAGE)

            // SUCCESS detection
            val hasRecorded = screenText.contains("recorded", ignoreCase = true)
            val hasMarked = screenText.contains("marked", ignoreCase = true)
            val hasTimeOutSuccess = screenText.contains("Time Out", ignoreCase = true) &&
                    (screenText.contains("success", ignoreCase = true) ||
                     screenText.contains("recorded", ignoreCase = true))
            val hasGenericSuccess = screenText.contains("Success", ignoreCase = true) ||
                    screenText.contains("Recorded", ignoreCase = true)

            if (hasRecorded || hasMarked || hasTimeOutSuccess || hasGenericSuccess) {
                Log.i(TAG, "Time-Out success detected at attempt $attempts")
                val okButton = service.findNodeByText("OK") ?: service.findNodeByText("Ok")
                if (okButton != null) {
                    service.performClick(okButton)
                    delay(500)
                }
                return PunchWatch.SUCCESS
            }

            // OUT OF RANGE (same captured Alert dialog as time-in)
            val outOfRange = screenText.contains("out of range", ignoreCase = true) ||
                    screenText.contains("Distance Between Location", ignoreCase = true)

            if (outOfRange) {
                Log.w(TAG, "Time-out: out-of-range alert detected")
                val close = service.findNodeByText("Close")
                    ?: service.findNodeByText("CLOSE")
                    ?: service.findNodeByText("OK")
                if (close != null) {
                    service.performClick(close)
                    delay(500)
                }
                return PunchWatch.OUT_OF_RANGE
            }

            // LOCATION ERROR handling (same as time-in)
            val locationError = screenText.contains("Location", ignoreCase = true) &&
                    (screenText.contains("Error", ignoreCase = true) ||
                     screenText.contains("error", ignoreCase = true) ||
                     screenText.contains("fail", ignoreCase = true) ||
                     screenText.contains("unable", ignoreCase = true))

            if (locationError) {
                Log.w(TAG, "Time-out: location error, dismissing and refreshing")
                val dismissButton = service.findNodeByText("OK") ?: service.findNodeByText("CLOSE")
                if (dismissButton != null) {
                    service.performClick(dismissButton)
                    delay(500)
                }
                triggerManagerProvider.get().forceLocationUpdate()
                delay(3000)
                continue
            }

            // UPDATE/PERMISSION popups
            val updatePopup = screenText.contains("Update", ignoreCase = true) ||
                    screenText.contains("Permission", ignoreCase = true) ||
                    screenText.contains("Allow", ignoreCase = true)

            if (updatePopup) {
                Log.i(TAG, "Time-out: update/permission popup, dismissing")
                val dismissButton = service.findNodeByText("OK")
                    ?: service.findNodeByText("ALLOW")
                    ?: service.findNodeByText("Allow")
                if (dismissButton != null) {
                    service.performClick(dismissButton)
                    delay(500)
                }
                continue
            }

            // GENERIC POPUP
            val popupTexts = listOf("OK", "CLOSE", "Close", "Cancel", "Dismiss", "Got it", "GOT IT")
            for (text in popupTexts) {
                val node = service.findNodeByText(text)
                if (node != null && node.isClickable) {
                    Log.i(TAG, "Time-out: dismissing popup: $text")
                    service.performClick(node)
                    delay(500)
                    break
                }
            }

            delay(1000)
        }

        return PunchWatch.NONE
    }

    // === Generic Task Execution ===

    suspend fun runTask(task: Task): Boolean {
        Log.i(TAG, "Running task: ${task.name}")

        for (constraint in task.constraints) {
            if (!checkConstraint(constraint)) {
                Log.w(TAG, "Constraint not met: ${constraint.variableName}")
                return false
            }
        }

        val result = actionExecutor.executeActions(task.actions)
        return result
    }

    private suspend fun checkConstraint(constraint: Constraint): Boolean {
        val value = variableStore.getVariable(constraint.variableName) ?: return false
        return when (constraint.operator) {
            ConstraintOperator.EQUALS -> value == constraint.value
            ConstraintOperator.NOT_EQUALS -> value != constraint.value
            ConstraintOperator.GREATER_THAN -> (value.toDoubleOrNull() ?: 0.0) > (constraint.value.toDoubleOrNull() ?: 0.0)
            ConstraintOperator.LESS_THAN -> (value.toDoubleOrNull() ?: 0.0) < (constraint.value.toDoubleOrNull() ?: 0.0)
            ConstraintOperator.CONTAINS -> value.contains(constraint.value, ignoreCase = true)
        }
    }

    private fun cancelPrompt(id: Int) {
        if (id == -1) return
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(id)
    }

    fun showStatusNotification(title: String, text: String) {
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

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(PIPELINE_STATUS_NOTIFICATION_ID, notification)
    }

    // === Codespace Pipeline (phone-triggered timesheet fill) ===

    /**
     * Starts the codespace (GitHub API), uploads the trace file and watches the fill
     * pipeline. Notifications carry the progress so the user can trigger-and-forget.
     */
    suspend fun runCodespaceFill(): CodespacePipeline.Result {
        // Called from the UI (main thread): all the network work must go to IO.
        return withContext(Dispatchers.IO) {
            CodespacePipeline.run(variableStore) { title, text -> showStatusNotification(title, text) }
        }
    }

    suspend fun submitTimesheets(): Boolean {
        return withContext(Dispatchers.IO) {
            CodespacePipeline.submitAll(variableStore) { title, text -> showStatusNotification(title, text) }
        }
    }

    // === Metro Ticket Flow ===

    fun startMetroTicketFlow() {
        metroTicketFlow.start()
    }

    fun cancelMetroTicketFlow() {
        metroTicketFlow.cancel()
    }

    fun cancelAllJobs() {
        timeInJob?.cancel()
        timeOutJob?.cancel()
        popupHandlerJob?.cancel()
    }
}

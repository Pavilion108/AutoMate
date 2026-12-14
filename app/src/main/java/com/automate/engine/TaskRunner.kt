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
    private val regularizationManager: com.automate.engine.RegularizationManager,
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
    private var metroJob: Job? = null

    /**
     * True when the user has NOT switched the named automation off.
     * The dashboard toggle writes [Task.isEnabled]. Absence of a matching task
     * means "allowed" so deleting a row can never brick punching.
     */
    private suspend fun isAutomationEnabled(keyword: String): Boolean = runCatching {
        val tasks = taskRepositoryProvider.get().getAllTasks().firstOrNull().orEmpty()
        tasks.find { it.name.contains(keyword, ignoreCase = true) }?.isEnabled ?: true
    }.getOrDefault(true)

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
        private const val EOD_CUTOFF_HOUR = 20
        private const val ARRIVAL_WINDOW_START_HOUR = 5
        private const val LEAVE_ALARM_FIRST = 511
        private const val LEAVE_ALARM_SECOND = 512
        private const val CHECKOUT_ALARM = 513
        private const val EOD_CUTOFF_ALARM = 514

        fun isSaturday(): Boolean {
            val cal = java.util.Calendar.getInstance()
            return cal.get(java.util.Calendar.DAY_OF_WEEK) == java.util.Calendar.SATURDAY
        }

        fun getShiftDurationHours(): Float = if (isSaturday()) 7.0f else 8.5f

        fun getShiftDurationMs(): Long = if (isSaturday()) 7L * 3600_000L else 8L * 3600_000L + 30L * 60_000L

        fun getShiftLabel(): String = if (isSaturday()) "7h Saturday" else "8h 30m"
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
        val fullScreenPending = PendingIntent.getActivity(
            context, 105, intent,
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
            .setFullScreenIntent(fullScreenPending, true)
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

        // Speech runs in a short foreground service so a cold, backgrounded process
        // still has time to fetch the briefing and start the TTS engine.
        MorningPromptService.start(context)
    }

    suspend fun announceMorningPromptWithBriefing(isPostPunch: Boolean = false) {
        val promptQuestion = "Are you going to the office today, working from home, or taking the day off?"
        val dayFormat = java.text.SimpleDateFormat("EEEE, MMMM d", java.util.Locale.US)
        val todayStr = dayFormat.format(java.util.Date())

        val data = try {
            CodespacePipeline.fetchBriefing(variableStore)
        } catch (e: Exception) {
            Log.w(TAG, "Briefing fetch failed", e)
            null
        }

        var speech = data?.optString("speech")?.ifBlank { null }
        if (speech == null) {
            // Direct query from Beehive calendar for regularization items (half days, absent within 7 days)
            val regItems = try {
                beehiveMobileClient.getCalendarRegularization()
            } catch (e: Exception) {
                Log.w(TAG, "Direct calendar regularization query failed: ${e.message}")
                emptyList()
            }

            speech = if (regItems.isNotEmpty()) {
                val notices = regItems.map { item ->
                    val isHalf = item.status.contains("half", ignoreCase = true)
                    val desc = if (isHalf) "a Half Day" else "an Absent status"
                    "$desc on ${item.day} with ${item.daysLeft} days left to regularize"
                }
                val regText = if (notices.size == 1) {
                    "Notice: you have ${notices[0]}."
                } else {
                    "Notice: you have ${notices.dropLast(1).joinToString(", ")} and ${notices.last()}."
                }
                "Today is $todayStr. $regText"
            } else {
                "Today is $todayStr. Your timesheets and attendance are up to date."
            }
        }

        variableStore.setVariable("morning_prompt_notice", speech)

        val fullSpeech = if (isPostPunch) {
            val leaveClock = leaveCheckClockTime()
            "Time in recorded successfully. Evaluated time out is at $leaveClock. Have a productive day!"
        } else {
            if (!speech.contains("going", ignoreCase = true) && !speech.contains("office", ignoreCase = true)) {
                "$speech $promptQuestion"
            } else {
                speech
            }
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
            variableStore.setVariable("pending_prompt", "")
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
            promptForRegularization()
        }
    }

    private suspend fun promptForRegularization() {
        val candidates = try {
            regularizationManager.buildCandidates()
        } catch (e: Exception) {
            Log.w(TAG, "Regularization candidate build failed: ${e.message}")
            return
        }
        if (candidates.isEmpty()) {
            Log.i(TAG, "No regularizable days in the 7-day window")
            return
        }
        val dates = candidates.joinToString(", ") { "${it.day} ${it.date}" }
        val word = if (candidates.size == 1) "day" else "days"
        speaker.speakQueued(
            "You have ${candidates.size} attendance $word to regularize: $dates. " +
                "Please review and approve in AutoMate."
        )
        showRegularizationNotification(candidates.size)
    }

    private fun showRegularizationNotification(count: Int) {
        val intent = android.content.Intent(context, com.automate.MainActivity::class.java).apply {
            action = "OPEN_REGULARIZATION"
            flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = android.app.PendingIntent.getActivity(
            context,
            110,
            intent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val notification = androidx.core.app.NotificationCompat.Builder(
            context,
            com.automate.AutoMateApp.CHANNEL_REGULARIZATION
        )
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Regularization needed")
            .setContentText(
                "$count attendance ${if (count == 1) "day" else "days"} in the 7-day window. " +
                    "Tap to review and apply."
            )
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_edit, "Review", pendingIntent)
            .build()
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        manager.notify(notificationId++, notification)
        Log.i(TAG, "Regularization notification posted for $count day(s)")
    }

    private fun todayKey(): String = java.time.LocalDate.now().toString()

    suspend fun executeWorkFromHomeFlow() {
        if (!isAutomationEnabled("Time-In")) {
            Log.i(TAG, "Time-In task is switched OFF on the dashboard — skipping WFH punch")
            return
        }
        Log.i(TAG, "Starting Work From Home automation flow (Direct Beehive API)")
        val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val wakeLock = pm.newWakeLock(
            android.os.PowerManager.PARTIAL_WAKE_LOCK,
            "AutoMate::WfhTimeInWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(90_000L)
        }
        try {
            // Stop office geofence & location monitoring since user is at home, but keep notification active
            runCatching {
                triggerManagerProvider.get().stopLocationTracking()
                triggerManagerProvider.get().disableGeofences()
                KeepAliveService.start(context)
                KeepAliveService.refreshNotification(context)
                Log.i(TAG, "Office geofences and location tracking paused for Work From Home; KeepAliveService active")
            }

            // Obtain coordinates (device location or fallback office coordinates)
            val location = triggerManagerProvider.get().getLastKnownLocation()
            val coords = location ?: Pair(19.1329708, 72.9183115)

            var attempt = 1
            var success = false
            var lastError = ""

            while (kotlinx.coroutines.currentCoroutineContext().isActive && !success && attempt <= 3) {
                Log.i(TAG, "Attempting Direct Beehive WFH Time-In punch (attempt #$attempt) at ${coords.first}, ${coords.second}")
                showStatusNotification("WFH Time-In Attempting", "Attempt #$attempt: recording time-in on Beehive server...", locked = false)

                val punchResult = beehiveMobileClient.punchTimeIn(coords.first, coords.second)
                if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Success) {
                    success = true
                    Log.i(TAG, "Direct Beehive WFH Time-In succeeded on attempt #$attempt: ${punchResult.message}")
                    break
                } else if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Failure) {
                    lastError = punchResult.error
                    Log.e(TAG, "Direct Beehive WFH Time-In attempt #$attempt failed: $lastError")
                    showStatusNotification("WFH Time-In Retrying", "Attempt #$attempt failed: $lastError. Retrying...", locked = false)
                    attempt++
                    if (attempt <= 3) {
                        delay(15_000L)
                    }
                }
            }

            if (success) {
                variableStore.setWorkFromHome(true)
                variableStore.setGoingToWork(true)
                variableStore.setTimedInToday(true)
                val nowMs = System.currentTimeMillis()
                variableStore.setVariable("time_in_epoch_ms", nowMs.toString(), "LONG")
                variableStore.setTimeInLocation(coords.first, coords.second)
                variableStore.setPunchLocation(todayKey(), "Home")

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

                KeepAliveService.refreshNotification(context)

                val timeFormatter = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US)
                val targetClock = timeFormatter.format(java.util.Date(targetTimeOutEpochMs))
                val shiftDescription = if (isSaturday) "7 hour" else "8 hour 30 minute"

                showStatusNotification(
                    "Work From Home (Active)",
                    "Time-In recorded. Time-Out scheduled at $targetClock ($shiftDescription shift).",
                    locked = true
                )

                speaker.speak("Working from home. Time in recorded on Beehive server. Your $shiftDescription shift will complete at $targetClock. AutoMate will record your Time-Out automatically.")
            } else {
                Log.e(TAG, "All WFH Time-In punch attempts failed on Beehive server: $lastError")
                variableStore.setWorkFromHome(false)
                variableStore.setGoingToWork(false)
                variableStore.setTimedInToday(false)

                showStatusNotification(
                    "WFH Time-In Failed",
                    "Server error: $lastError. Please punch manually in Beehive app.",
                    locked = false
                )
                speaker.speak("Work from home time-in could not be recorded on Beehive server: $lastError. Please punch manually.")
            }
        } finally {
            try {
                if (wakeLock.isHeld) wakeLock.release()
            } catch (_: Exception) {}
        }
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
        if (!isAutomationEnabled("Time-Out")) {
            Log.i(TAG, "Time-Out task is switched OFF on the dashboard — skipping WFH time-out punch")
            return
        }
        Log.i(TAG, "WFH: executing Direct Beehive Time-Out punch")
        val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val wakeLock = pm.newWakeLock(
            android.os.PowerManager.PARTIAL_WAKE_LOCK,
            "AutoMate::WfhTimeOutWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(90_000L)
        }
        try {
            val location = triggerManagerProvider.get().getLastKnownLocation()
            val coords = location ?: Pair(19.1329708, 72.9183115)

            var attempt = 1
            var success = false
            var lastError = ""

            while (kotlinx.coroutines.currentCoroutineContext().isActive && !success && attempt <= 3) {
                Log.i(TAG, "Attempting Direct Beehive WFH Time-Out punch (attempt #$attempt) at ${coords.first}, ${coords.second}")
                showStatusNotification("WFH Time-Out Attempting", "Attempt #$attempt: recording time-out...", locked = false)

                val punchResult = beehiveMobileClient.punchTimeOut(coords.first, coords.second)
                if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Success) {
                    success = true
                    Log.i(TAG, "Direct Beehive WFH Time-Out punch succeeded on attempt #$attempt!")
                    break
                } else if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Failure) {
                    lastError = punchResult.error
                    Log.e(TAG, "WFH Time-Out punch attempt #$attempt failed: $lastError. Retrying in 15s...")
                    showStatusNotification("WFH Time-Out Retrying", "Attempt #$attempt failed: $lastError. Retrying...", locked = false)
                    attempt++
                    if (attempt <= 3) {
                        delay(15_000L)
                    }
                }
            }

            if (success) {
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
                    "Time-Out recorded at $clockNow. AutoMate is off for today.",
                    locked = false
                )
                speaker.speak("Work from home complete. Time out recorded successfully. Have a good evening!")
            } else {
                Log.e(TAG, "All WFH Time-Out punch attempts failed on Beehive server: $lastError")
                showStatusNotification(
                    "WFH Time-Out Failed",
                    "Server error: $lastError. Please punch out manually in Beehive app.",
                    locked = false
                )
                speaker.speak("Work from home time out could not be recorded on Beehive server: $lastError. Please punch out manually.")
            }
        } finally {
            try {
                if (wakeLock.isHeld) wakeLock.release()
            } catch (_: Exception) {}
        }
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
        variableStore.setWorkFromHome(false)
        variableStore.setTimedInToday(false)
        variableStore.setExitWatch(false)

        // The foreground service hosts the GPS listener and keeps the process active,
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
        variableStore.setWorkFromHome(false)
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
     * start (launch, package update).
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
            scheduleTimeOutPrompts()
            scheduleEndOfDayCutoff()
            Log.i(TAG, "Startup reconcile: punched in — dormant until the leave check")
            return
        }

        // Armed and not punched in: the commute watch is the only thing that should run.
        KeepAliveService.start(context)
        triggerManagerProvider.get().startLocationTracking()
        triggerManagerProvider.get().enableGeofences()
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

        // Option 1: Single Journey (One Way)
        val singleIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "METRO_PROMPT_RESPONSE"
            putExtra("need_metro", true)
            putExtra("trip_type", "Single")
        }
        val singlePending = PendingIntent.getBroadcast(
            context, 301, singleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Option 2: Return Journey (Round Trip)
        val returnIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "METRO_PROMPT_RESPONSE"
            putExtra("need_metro", true)
            putExtra("trip_type", "Return")
        }
        val returnPending = PendingIntent.getBroadcast(
            context, 303, returnIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Option 3: Skip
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
            .setContentTitle("🚇 Mumbai Metro Ticket")
            .setContentText("Need a metro ticket today? Choose Single or Return journey:")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_directions, "Single (One Way)", singlePending)
            .addAction(android.R.drawable.ic_menu_rotate, "Return (Round Trip)", returnPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Skip", noPending)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        cancelPrompt(metroPromptNotifId)
        metroPromptNotifId = notificationId
        manager.notify(notificationId++, notification)
        Log.i(TAG, "Metro prompt sent with Single, Return, and Skip options")
    }

    fun handleMetroPromptResponse(needMetro: Boolean, tripType: String = "Single") {
        cancelPrompt(metroPromptNotifId)
        scope.launch {
            if (needMetro) {
                Log.i(TAG, "User selected $tripType Metro ticket - starting booking flow")
                variableStore.setVariable("metro_trip_type", tripType, "STRING")
                showStatusNotification("Metro Ticket ($tripType)", "Starting booking for $tripType journey...")
                speaker.speak("Booking $tripType Mumbai Metro ticket for you")
                metroTicketFlow.start(tripType)
            } else {
                Log.i(TAG, "User skipped metro ticket")
                showStatusNotification("Skipped", "No metro ticket today")
            }
        }
    }

    // === Headless Direct REST Time-In Flow ===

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
                    "The direct punch failed: ${e.message ?: e.javaClass.simpleName}."
                )
            }
        }
    }

    private suspend fun executeTimeInFlow(accountId: Long) {
        if (!isAutomationEnabled("Time-In")) {
            Log.i(TAG, "Time-In task is switched OFF on the dashboard — skipping punch")
            return
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val wakeLock = pm.newWakeLock(
            android.os.PowerManager.PARTIAL_WAKE_LOCK,
            "AutoMate::DirectTimeInWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(180_000L) // 3 min to survive screen-off / Doze
        }
        try {
            var attempt = 1
            while (kotlinx.coroutines.currentCoroutineContext().isActive && !variableStore.isTimedInToday()) {
                val location = triggerManagerProvider.get().getLastKnownLocation()
                val coords = location ?: Pair(19.1329708, 72.9183115)
                Log.i(TAG, "Attempting Direct REST Time-In punch (attempt #$attempt) at ${coords.first}, ${coords.second}")
                showStatusNotification("Time-In Attempting", "Attempt #$attempt: recording time-in...", locked = false)

                val punchResult = beehiveMobileClient.punchTimeIn(coords.first, coords.second)
                if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Success) {
                    recordSuccessfulTimeIn("Direct Headless API")
                    break
                } else if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Failure) {
                    Log.e(TAG, "Direct REST Time-In punch attempt #$attempt failed (${punchResult.error}). Retrying in 20s while inside radius...")
                    showStatusNotification("Time-In Retrying", "Attempt #$attempt failed: ${punchResult.error}. Retrying shortly...", locked = false)
                    attempt++
                    delay(20_000L)
                }
            }
        } finally {
            try {
                if (wakeLock.isHeld) wakeLock.release()
            } catch (_: Exception) {}
        }
    }

    private suspend fun recordSuccessfulTimeIn(source: String) {
        Log.i(TAG, "Time-in successful via $source!")
        variableStore.setTimedInToday(true)
        val nowMs = System.currentTimeMillis()
        variableStore.setVariable(
            "time_in_epoch_ms",
            nowMs.toString(),
            "LONG"
        )

        val location = triggerManagerProvider.get().getLastKnownLocation()
        if (location != null) {
            variableStore.setTimeInLocation(location.first, location.second)
        }

        val pendingName = variableStore.consumePendingTimeInLocationName()
        val locationName = pendingName
            ?: (if (location != null) triggerManagerProvider.get().nearestGeofenceName(location) else null)
            ?: "Office"
        variableStore.setPunchLocation(todayKey(), locationName)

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
            KeepAliveService.start(context)
            KeepAliveService.refreshNotification(context)
            Log.i(TAG, "KeepAliveService refreshed with evaluated Time-Out")
        }.onFailure { Log.w(TAG, "Could not pause monitoring / refresh KeepAliveService", it) }

        val leaveClock = leaveCheckClockTime()
        showStatusNotification(
            "Time-In Recorded",
            "Evaluated Time-Out at $leaveClock. AutoMate active.",
            locked = true
        )
        // Clean direct confirmation — NO regularization warnings after time-in!
        speaker.speak("Time in recorded successfully. Evaluated time out is at $leaveClock. Have a productive day!")
    }

    // === Time-Out Prompt Scheduling (uses evaluated shift duration) ===

    fun scheduleTimeOutPromptsForManualTimeIn() {
        scope.launch {
            variableStore.setTimedInToday(true)
            val nowMs = System.currentTimeMillis()
            variableStore.setVariable(
                "time_in_epoch_ms",
                nowMs.toString(),
                "LONG"
            )
            variableStore.setArmed(true)
            variableStore.setGoingToWork(true)
            KeepAliveService.start(context)
            KeepAliveService.refreshNotification(context)
            scheduleTimeOutPrompts()
            val shiftLabel = getShiftLabel()
            Log.i(TAG, "Scheduled leave check for manual time-in ($shiftLabel)")
            showStatusNotification(
                "Time-Out Scheduled",
                "Leave check at ${leaveCheckClockTime()} ($shiftLabel shift)."
            )
        }
    }

    /**
     * The clock time the 'About to leave?' prompt is due: time in + evaluated shift duration.
     * Saturday: 7h, Mon-Fri: 8h 30m.
     */
    private suspend fun leaveCheckClockTime(): String {
        val punchIn = variableStore.getVariable("time_in_epoch_ms")?.toLongOrNull() ?: System.currentTimeMillis()
        val dueMs = punchIn + getShiftDurationMs()
        return java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(java.util.Date(dueMs))
    }

    private suspend fun scheduleTimeOutPrompts() {
        timeOutJob?.cancel()

        val workHoursMs = getShiftDurationMs()
        val now = System.currentTimeMillis()

        val punchIn = variableStore.getVariable("time_in_epoch_ms")?.toLongOrNull()
        val base = when {
            punchIn == null -> now
            now - punchIn > 18 * 60 * 60_000L -> now
            else -> punchIn
        }
        var due = base + workHoursMs
        if (due < now + 60_000L) due = now + 60_000L

        // Primary "Are you about to leave?" prompt is scheduled 30 MINUTES BEFORE evaluated shift completion
        val prompt30MinBefore = maxOf(due - 30 * 60_000L, now + 15_000L)
        scheduleLeaveAlarm(prompt30MinBefore, second = false)

        // Secondary prompt at shift completion
        scheduleLeaveAlarm(due, second = true)

        // Wake checkout window ahead of the 30-minute prompt
        scheduleCheckoutWatch(maxOf(prompt30MinBefore - 30 * 60_000L, now + 15_000L))

        val sdf = java.text.SimpleDateFormat("hh:mm a", java.util.Locale.US)
        Log.i(TAG, "Leave prompts armed: 30-min warning at ${sdf.format(java.util.Date(prompt30MinBefore))}, shift ends at ${sdf.format(java.util.Date(due))}")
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
        val intent = Intent(context, MainActivity::class.java).apply {
            action = "TIME_OUT_PROMPT"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 200, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val fullScreenPending = PendingIntent.getActivity(
            context, 205, intent,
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

        val cancelIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "TIME_OUT_RESPONSE"
            putExtra("watch_location", false)
        }
        val cancelPending = PendingIntent.getBroadcast(
            context, 202, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val punchIn = runBlocking { variableStore.getVariable("time_in_epoch_ms")?.toLongOrNull() }
        val shiftMs = getShiftDurationMs()
        val targetOutMs = if (punchIn != null) punchIn + shiftMs else System.currentTimeMillis() + 30 * 60_000L
        val targetClock = java.text.SimpleDateFormat("hh:mm a", java.util.Locale.US).format(java.util.Date(targetOutMs))

        val title = if (firstPrompt) "Are you about to leave?" else "Shift Complete: Ready to leave?"
        val body = if (firstPrompt) {
            "30 minutes remaining (shift ends at $targetClock). Are you about to leave?"
        } else {
            "Shift completed at $targetClock. Are you going to leave now?"
        }

        val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_MORNING_PROMPT)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(pendingIntent)
            .setFullScreenIntent(fullScreenPending, true)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_mylocation, "Yes, I am leaving", watchPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "No, still working", cancelPending)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        cancelPrompt(timeOutPromptNotifId)
        timeOutPromptNotifId = notificationId
        manager.notify(notificationId++, notification)

        // Wake screen
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            val wl = pm?.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "automate:timeout_prompt_wake"
            )
            wl?.acquire(8_000L)
        } catch (_: Exception) {}

        // Persist prompt state so in-app UI popup dialog displays waiting for user
        scope.launch {
            variableStore.setVariable("pending_prompt", "TIMEOUT")
            variableStore.setVariable("timeout_target_clock", targetClock)
            variableStore.setVariable("timeout_is_first", firstPrompt.toString())
        }

        speaker.speak(if (firstPrompt) "Thirty minutes remaining until time out. Are you about to leave?" else "Your shift is complete. Are you about to leave?")
    }

    fun handleTimeOutResponse(watchLocation: Boolean) {
        cancelPrompt(timeOutPromptNotifId)
        scope.launch {
            variableStore.setVariable("pending_prompt", "")
            if (watchLocation) {
                Log.i(TAG, "User answered 'Yes, I am leaving' — enabling exit watch")
                variableStore.setExitWatch(true)
                variableStore.setVariable("timeout_response_epoch_ms", System.currentTimeMillis().toString(), "LONG")
                val loc = triggerManagerProvider.get().getLastKnownLocation()
                if (loc != null) {
                    variableStore.setVariable("timeout_response_lat", loc.first.toString(), "STRING")
                    variableStore.setVariable("timeout_response_lng", loc.second.toString(), "STRING")
                }
                variableStore.setVariable("return_qr_movement_shown", "false", "BOOLEAN")

                KeepAliveService.start(context)
                triggerManagerProvider.get().enableGeofences()
                triggerManagerProvider.get().startLocationTracking()
                showStatusNotification("Watching Location", "Exit watch active. Will record time-out when you exit the office.", locked = true)
                speaker.speak("Exit watch started. I will record your time-out when you exit the office.")

                // Trigger Return Ticket on Watch if ready
                if (metroTicketFlow.isReturnTicketReady()) {
                    Log.i(TAG, "Return ticket available — displaying on watch for commute back")
                    metroTicketFlow.showReturnTicketOnWatch()
                }
            } else {
                Log.i(TAG, "User answered 'No, still working' — exit watch NOT armed")
                variableStore.setExitWatch(false)
                showStatusNotification("Still Working", "Exit watch disarmed. Shift continues.", locked = true)
                speaker.speak("Continuing work. Exit watch is not armed.")
            }
        }
    }

    // === Headless Direct REST Time-Out Flow ===

    suspend fun performTimeOut(force: Boolean = false) {
        if (!isAutomationEnabled("Time-Out")) {
            Log.i(TAG, "Time-Out task is switched OFF on the dashboard — skipping punch")
            return
        }
        if (timeOutJob?.isActive == true) {
            Log.i(TAG, "performTimeOut already running — ignoring duplicate trigger")
            return
        }
        timeOutJob = scope.launch {
            val isExitWatch = variableStore.isExitWatch()

            if (!force && !isExitWatch) {
                Log.w(TAG, "performTimeOut blocked: Exit watch is not active (user did not respond to 'Yes' prompt)")
                return@launch
            }

            val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val wakeLock = pm.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK,
                "AutoMate::DirectTimeOutWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(180_000L)
            }
            try {
                var attempt = 1
                var success = false
                while (kotlinx.coroutines.currentCoroutineContext().isActive && !success) {
                    val location = triggerManagerProvider.get().getLastKnownLocation()
                    val coords = location ?: Pair(19.1329708, 72.9183115)
                    Log.i(TAG, "Attempting HEADLESS Time-Out punch (attempt #$attempt) at ${coords.first}, ${coords.second}")
                    showStatusNotification("Time-Out Attempting", "Attempt #$attempt: recording time-out...", locked = false)

                    val punchResult = beehiveMobileClient.punchTimeOut(coords.first, coords.second)
                    if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Success) {
                        Log.i(TAG, "Headless Time-Out punch succeeded on attempt #$attempt!")
                        variableStore.setExitWatch(false)
                        disarmForToday("time-out recorded")
                        runCatching {
                            val tasks = taskRepositoryProvider.get().getAllTasks().firstOrNull()
                            tasks?.find { it.name.contains("Time-Out", ignoreCase = true) }?.let { t ->
                                taskRepositoryProvider.get().updateLastRun(t.id, "SUCCESS")
                            }
                        }
                        showStatusNotification("Time-Out Recorded", "Have a good evening! AutoMate is off for today.", locked = false)
                        speaker.speak("Time out recorded successfully. Have a good evening!")
                        success = true
                        break
                    } else if (punchResult is com.automate.network.BeehiveMobileClient.PunchResult.Failure) {
                        Log.e(TAG, "Headless Time-Out attempt #$attempt failed: ${punchResult.error}. Retrying in 20s...")
                        showStatusNotification("Time-Out Retrying", "Attempt #$attempt failed: ${punchResult.error}. Retrying shortly...", locked = false)
                        attempt++
                        delay(20_000L)
                    }
                }
            } finally {
                try {
                    if (wakeLock.isHeld) wakeLock.release()
                } catch (_: Exception) {}
            }
        }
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

    fun showStatusNotification(title: String, text: String, locked: Boolean = false) {
        val intent = Intent(context, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_TASK_STATUS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .setOngoing(locked)
            .setAutoCancel(!locked)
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

    @JvmOverloads
    fun startMetroTicketFlow(tripType: String? = null) {
        metroTicketFlow.start(tripType)
    }

    fun cancelMetroTicketFlow() {
        metroTicketFlow.cancel()
    }

    fun cancelAllJobs() {
        timeInJob?.cancel()
        timeOutJob?.cancel()
        metroJob?.cancel()
    }
}

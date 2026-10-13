package com.automate.engine

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TaskRunner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val actionExecutor: ActionExecutor,
    private val variableStore: VariableStore,
    private val triggerManagerProvider: dagger.Lazy<TriggerManager>,
    private val metroTicketFlow: com.automate.profiles.metro.MetroTicketFlow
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
    private var endOfDayCutoffJob: Job? = null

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

        private const val TAG = "TaskRunner"
        private const val BEEHIVE_PACKAGE = "com.app.beehivehrms"
        // User-marked TIME IN spot: on the punch-columns dashboard the button sits 104px
        // right of the IN card's centre (marked live on a 720x1650 dump).
        private const val IN_TAP_BIAS_DX = 104
        private const val IN_TAP_BIAS_DY = 0
        private const val BEEHIVE_ACTIVITY = "com.tns.NativeScriptActivity"
        private const val PERMISSION_CONTROLLER = "com.android.permissioncontroller"
        private const val EOD_CUTOFF_HOUR = 20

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

    // === Smart Morning Prompt ===

    fun sendMorningPrompt() {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = "MORNING_PROMPT"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 100, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val yesIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "MORNING_RESPONSE"
            putExtra("going_to_work", true)
        }
        val yesPending = PendingIntent.getBroadcast(
            context, 101, yesIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val noIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "MORNING_RESPONSE"
            putExtra("going_to_work", false)
        }
        val noPending = PendingIntent.getBroadcast(
            context, 102, noIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_MORNING_PROMPT)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Going to the office today?")
            .setContentText("Yes turns on location check-in. No keeps AutoMate off all day.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_send, "Yes, going!", yesPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "No, staying home", noPending)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        cancelPrompt(morningPromptNotifId)
        morningPromptNotifId = notificationId
        manager.notify(notificationId++, notification)
        Log.i(TAG, "Morning prompt sent")
    }

    fun handleMorningResponse(goingToWork: Boolean) {
        cancelPrompt(morningPromptNotifId)
        scope.launch {
            if (goingToWork) {
                armForToday()
            } else {
                disarmForToday("Staying home")
            }
        }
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
        if (endOfDayCutoffJob != null && endOfDayCutoffJob != current) endOfDayCutoffJob?.cancel()
        if (timeInJob != null && timeInJob != current) timeInJob?.cancel()
        if (timeOutJob != null && timeOutJob != current) timeOutJob?.cancel()
        Log.i(TAG, "AutoMate is idle for today")
    }

    /**
     * Backstop so a forgotten "Yes" or a failed check-out cannot leave the app running
     * overnight. Disarms at [EOD_CUTOFF_HOUR]:00 local time.
     */
    private suspend fun scheduleEndOfDayCutoff() {
        endOfDayCutoffJob?.cancel()
        endOfDayCutoffJob = scope.launch {
            val now = java.util.Calendar.getInstance()
            val target = (now.clone() as java.util.Calendar).apply {
                set(java.util.Calendar.HOUR_OF_DAY, EOD_CUTOFF_HOUR)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
                if (timeInMillis <= now.timeInMillis) add(java.util.Calendar.DAY_OF_YEAR, 1)
            }
            val waitMs = target.timeInMillis - now.timeInMillis
            Log.i(TAG, "End-of-day cutoff scheduled in ${waitMs / 60000} min")
            delay(waitMs)
            if (!variableStore.isTimedInToday()) {
                disarmForToday("end-of-day cutoff")
                showStatusNotification("AutoMate off", "Nothing to do today. Back on tomorrow morning.")
            } else {
                // Still clocked in: stop the location work but keep the day's flag so
                // check-out can still be recognised.
                variableStore.setArmed(false)
                triggerManagerProvider.get().stopLocationTracking()
                KeepAliveService.stop(context)
            }
        }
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
        // Clean slate. "am force-stop" via Runtime.exec() needs shell privileges and
        // silently no-ops for a normal app UID, so use the supported API instead.
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.killBackgroundProcesses(BEEHIVE_PACKAGE)
            delay(500)
        } catch (e: Exception) {
            Log.w(TAG, "killBackgroundProcesses failed: ${e.message}")
        }

        // A geofence almost always fires with the phone in a pocket, so wake it and get
        // past the keyguard first. Without this every read below returns the lock screen
        // and the flow fails no matter how correct the rest of it is.
        if (service.needsWakeOrUnlock()) {
            Log.i(TAG, "Screen is off or locked — waking and clearing keyguard")
            service.wakeAndUnlock()
            // Give the keyguard animation time to finish; reading during the transition
            // returns the lock screen and looks like a launch failure.
            delay(3000)
        }

        // Launch through the accessibility service, which attaches a transient overlay
        // window so Android's background-activity-start check passes. No
        // performGlobalHome() here: going home first is what guaranteed we were in the
        // background when the launch was rejected.
        //
        // A full-screen intent was tried as a fallback and must not come back: on an
        // unlocked screen Android only raises it as a heads-up notification, and on this
        // MIUI build it left the notification shade stuck open and unusable.
        val dispatched = launchApp(BEEHIVE_PACKAGE, BEEHIVE_ACTIVITY, service)
        var launched = dispatched
        if (dispatched) {
            // Beehive is a NativeScript app; on a cold process start it can take 15-20s to
            // draw its first frame, so the wait has to be generous or every launch looks
            // like a failure. The overlay is held until the switch has settled rather than
            // dropped on a timer, which raced the transition and wedged SystemUI.
            launched = waitForForeground(BEEHIVE_PACKAGE, 35_000)
            service.releaseStealthOverlayWhenSettled(BEEHIVE_PACKAGE)
            if (!launched) Log.w(TAG, "Launch dispatched but $BEEHIVE_PACKAGE never took focus")
        }

        if (!launched) {
            Log.w(TAG, "Could not bring $BEEHIVE_PACKAGE to the foreground")
            showStatusNotification("Error", "Beehive is not installed or could not be opened.")
            return false
        }
        Log.i(TAG, "Launched Beehive")

        delay(2000)

        for (i in 1..15) {
            val screenText = service.getScreenTextFor(BEEHIVE_PACKAGE)
            val inBeehive = service.isPackageLive(BEEHIVE_PACKAGE)
            Log.i(TAG, "Beehive detect poll $i (pkg=$inBeehive): ${screenText.take(160)}")

            val isBeehiveVisible = inBeehive && BEEHIVE_INDICATORS.any { indicator ->
                screenText.contains(indicator, ignoreCase = true)
            }
            if (isBeehiveVisible) {
                Log.i(TAG, "Beehive detected on screen after $i polls")
                return true
            }

            // On a cold start Beehive puts up Android runtime permission dialogs, which
            // take the foreground away from it. Grant them so the app can finish loading
            // instead of timing out on a screen that is not Beehive.
            if (dismissPermissionDialogs(service)) {
                Log.i(TAG, "Handled a permission dialog blocking Beehive")
                continue
            }
            delay(1000)
        }

        Log.w(TAG, "Beehive not detected after 15 polls")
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
        repeat(10) {
            val node = findAttendanceNode(service, "IN") ?: findAttendanceNode(service, "OUT")
            if (node != null) {
                Log.i(TAG, "Dashboard laid out")
                return
            }
            delay(1000)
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
        // Beehive's foreground surface is not always the first window the package owns, so
        // the package-scoped search can miss the live WebView. Re-run against
        // rootInActiveWindow when that happens.
        return service.findActionableNode(reversed, BEEHIVE_PACKAGE)
            ?: service.findActionableNode(label, BEEHIVE_PACKAGE)
            ?: service.findActionableNode(label, BEEHIVE_PACKAGE, exact = false)
            ?: service.findActionableNode(reversed)
            ?: service.findActionableNode(label)
            ?: service.findActionableNode(label, exact = false)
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
        which: String
    ): android.graphics.Point? {
        val node = findAttendanceNode(service, which) ?: return null
        val r = android.graphics.Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return null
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
        val dx = if (which == "IN") IN_TAP_BIAS_DX else 0
        val dy = if (which == "IN") IN_TAP_BIAS_DY else 0
        return android.graphics.Point(r.centerX() + dx, r.centerY() + dy)
    }

    // === Smart Time-In Flow ===

    /** Resolves the bound service, waiting briefly for the framework to connect it. */
    private suspend fun awaitBoundService(): AutoMateAccessibilityService? {
        repeat(20) {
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
     * Opens the attendance dashboard. A fresh sign-in lands on Beehive's live home menu,
     * where the attendant columns (TIME IN/OUT) do not exist; they live under the
     * "Attendance" dashboard. Warm starts restore the dashboard directly, so this is only
     * a no-op backstop when the columns are already on screen.
     */
    private suspend fun openAttendanceDashboard(service: AutoMateAccessibilityService): Boolean {
        for (i in 1..6) {
            if (isDashboardVisible(service)) return true
            val link = service.findActionableNode("Attendance", BEEHIVE_PACKAGE, exact = false)
            if (link != null) {
                Log.i(TAG, "Tapping Attendance to open the dashboard")
                if (service.clickNodeRobustly(link)) {
                    waitForScreen(service, 15_000) { isDashboardVisible(service) }
                    return isDashboardVisible(service)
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
        timeInJob?.cancel()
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

            // Sign in only when genuinely on the login screen. On a cold start Beehive
            // renders the employee-id field ("E0099") well before the SIGN IN button, so
            // classify only once the page has settled: misreading a still-loading login
            // page as "already signed in" skips authentication and lands on a screen
            // without any TIME IN node.
            for (i in 1..8) {
                if (isLoginScreen(service) || isDashboardVisible(service)) break
                delay(1500)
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
            // attendance dashboard: TIME IN only exists under Attendance. Warm starts
            // restore the dashboard itself, so only navigate when it isn't on screen.
            if (!isDashboardVisible(service)) {
                openAttendanceDashboard(service)
            }

            // The dashboard text appears before the layout settles, so a node can carry
            // the "TIME IN" label while its bounds are still zero. Give it time and try
            // progressively looser matching before giving up.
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
                return
            }

            var clicked = false
            for (tapAttempt in 1..6) {
                // Re-resolve the node rather than caching: a dead service throws on every
                // use, so each tap attempt must start from a bound service.
                val live = awaitBoundService() ?: return@repeat
                val point = findAttendanceTapPoint(live, "IN")
                val node = if (point == null) findAttendanceNode(live, "IN") else null
                if (point != null) {
                    Log.i(TAG, "Tapping TIME IN card at ${point.x},${point.y} (attempt $tapAttempt)")
                    live.tapAtCoordinates(point.x, point.y)
                    clicked = true
                } else if (node != null) {
                    clicked = live.clickNodeRobustly(node)
                } else {
                    Log.w(TAG, "TIME IN not found (attempt $tapAttempt); screen=${live.getScreenTextFor(BEEHIVE_PACKAGE).take(200)}")
                }
                if (clicked) break
                delay(2000)
            }

            if (!clicked) {
                return@repeat
            }

            delay(1000)

            if (handleTimeInPopups(service)) {
                Log.i(TAG, "Time-in successful!")
                variableStore.setTimedInToday(true)

                val location = triggerManagerProvider.get().getLastKnownLocation()
                if (location != null) {
                    variableStore.setTimeInLocation(location.first, location.second)
                }

                scheduleTimeOutPrompts()

                showStatusNotification(
                    "Time-In Recorded",
                    "Work hours started. You'll be asked about leaving at 7h."
                )
                actionExecutor.executeAction(Action(
                    type = ActionType.GLOBAL_ACTION,
                    globalActionType = "home"
                ))

                triggerManagerProvider.get().startLocationTracking()
                return
            } else {
                Log.w(TAG, "Time-In popup handling did not confirm success")
                showStatusNotification("Time-In", "Please confirm your attendance in Beehive.")
                delay(1500)
                return@repeat
            }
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

    private suspend fun handleTimeInPopups(service: AutoMateAccessibilityService): Boolean {
        var attempts = 0

        while (attempts < 30) {
            attempts++
            val screenText = service.getScreenTextFor(BEEHIVE_PACKAGE)

            // SUCCESS: Only trigger on compound indicators
            // Must have "recorded" OR ("success" AND NOT just the TIME IN button alone)
            val hasRecorded = screenText.contains("recorded", ignoreCase = true)
            val hasTimeInSuccess = screenText.contains("Time In", ignoreCase = true) &&
                    (screenText.contains("success", ignoreCase = true) ||
                     screenText.contains("recorded", ignoreCase = true))
            val hasGenericSuccess = screenText.contains("Success", ignoreCase = true) ||
                    screenText.contains("Recorded", ignoreCase = true)

            if (hasRecorded || hasTimeInSuccess || hasGenericSuccess) {
                Log.i(TAG, "Time-In success detected at attempt $attempts")
                val okButton = service.findNodeByText("OK") ?: service.findNodeByText("Ok")
                if (okButton != null) {
                    service.performClick(okButton)
                    delay(500)
                }
                return true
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

        return false
    }

    // === Time-Out Prompt Scheduling (uses work_hours setting) ===

    fun scheduleTimeOutPromptsForManualTimeIn() {
        scope.launch {
            variableStore.setTimedInToday(true)
            variableStore.setArmed(true)
            variableStore.setGoingToWork(true)
            scheduleTimeOutPrompts()
            val workHours = variableStore.getVariable("work_duration_hours")?.toFloatOrNull() ?: 7f
            Log.i(TAG, "Scheduled time-out prompts for manual time-in (${workHours}h)")
            showStatusNotification(
                "Time-Out Scheduled",
                "Will prompt you at ${workHours}h mark. Leaving soon?"
            )
        }
    }

    private fun scheduleTimeOutPrompts() {
        timeOutJob?.cancel()
        timeOutJob = scope.launch {
            val workHours = variableStore.getVariable("work_duration_hours")?.toFloatOrNull()?.toLong() ?: 7L
            val workHoursMs = workHours * 60 * 60 * 1000

            delay(workHoursMs)
            Log.i(TAG, "${workHours}h elapsed, sending first time-out prompt")
            sendTimeOutPrompt(firstPrompt = true)

            val oneAndHalfHours = 1L * 60 * 60 * 1000 + 30 * 60 * 1000
            delay(oneAndHalfHours)

            val stillTimedIn = variableStore.isTimedInToday()
            if (stillTimedIn) {
                Log.i(TAG, "1.5h after ${workHours}h mark, sending second time-out prompt")
                sendTimeOutPrompt(firstPrompt = false)
            }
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

        val watchIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "TIME_OUT_RESPONSE"
            putExtra("watch_location", true)
        }
        val watchPending = PendingIntent.getBroadcast(
            context, 201, watchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val leaveIntent = Intent(context, com.automate.geofence.GeofenceBroadcastReceiver::class.java).apply {
            action = "TIME_OUT_RESPONSE"
            putExtra("watch_location", false)
        }
        val leavePending = PendingIntent.getBroadcast(
            context, 202, leaveIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (firstPrompt) "About to leave?" else "Time to check out!"
        val body = if (firstPrompt) "Work hours done. Leaving soon?" else "Still here? Ready to time-out?"

        val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_MORNING_PROMPT)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_mylocation, "Yes, watch me", watchPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "No, I'm leaving", leavePending)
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

            if (!launchBeehiveAndDetect(service)) {
                showStatusNotification("Time-Out Failed", "Could not open Beehive.")
                return@launch
            }

            if (isLoginScreen(service)) {
                Log.i(TAG, "Session expired, signing in for time-out...")
                if (!clickSignIn(service)) {
                    showStatusNotification("Time-Out Failed", "Could not sign in to Beehive.")
                    return@launch
                }
                waitForScreen(service, 25_000) { isDashboardVisible(service) }
            }

            var clicked = false
            for (attempt in 1..3) {
                val point = findAttendanceTapPoint(service, "OUT")
                val node = if (point == null) findAttendanceNode(service, "OUT") else null
                if (point != null) {
                    Log.i(TAG, "Tapping TIME OUT card at ${point.x},${point.y} (attempt $attempt)")
                    service.tapAtCoordinates(point.x, point.y)
                    clicked = true
                } else if (node != null) {
                    clicked = service.clickNodeRobustly(node)
                } else {
                    Log.w(TAG, "TIME OUT not found (attempt $attempt); screen=${service.getScreenTextFor(BEEHIVE_PACKAGE).take(200)}")
                }
                if (clicked) break
                delay(2000)
            }

            if (!clicked) {
                showStatusNotification("Time-Out Failed", "Could not find the TIME OUT button.")
                return@launch
            }

            delay(1000)

            if (handleTimeOutPopups(service)) {
                Log.i(TAG, "Time-out successful!")
                // Full teardown: the day is over, so the app goes completely idle rather
                // than sitting on a foreground service and GPS until the cutoff alarm.
                disarmForToday("time-out recorded")
                showStatusNotification("Time-Out Recorded", "Have a good evening! AutoMate is off for today.")
                actionExecutor.executeAction(Action(
                    type = ActionType.GLOBAL_ACTION,
                    globalActionType = "home"
                ))
            } else {
                Log.w(TAG, "Time-Out popup handling did not confirm success")
                showStatusNotification("Time-Out", "Please confirm your checkout in Beehive.")
            }
        }
    }

    // === Time-Out Popup Handler ===

    private suspend fun handleTimeOutPopups(service: AutoMateAccessibilityService): Boolean {
        var attempts = 0

        while (attempts < 30) {
            attempts++
            val screenText = service.getScreenTextFor(BEEHIVE_PACKAGE)

            // SUCCESS detection
            val hasRecorded = screenText.contains("recorded", ignoreCase = true)
            val hasTimeOutSuccess = screenText.contains("Time Out", ignoreCase = true) &&
                    (screenText.contains("success", ignoreCase = true) ||
                     screenText.contains("recorded", ignoreCase = true))
            val hasGenericSuccess = screenText.contains("Success", ignoreCase = true) ||
                    screenText.contains("Recorded", ignoreCase = true)

            if (hasRecorded || hasTimeOutSuccess || hasGenericSuccess) {
                Log.i(TAG, "Time-Out success detected at attempt $attempts")
                val okButton = service.findNodeByText("OK") ?: service.findNodeByText("Ok")
                if (okButton != null) {
                    service.performClick(okButton)
                    delay(500)
                }
                return true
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

        return false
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

    private fun showStatusNotification(title: String, text: String) {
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
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(notificationId++, notification)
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

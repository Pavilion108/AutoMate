package com.automate.geofence

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.automate.engine.TaskRunner
import com.automate.engine.VariableStore
import com.automate.engine.TriggerManager
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class GeofenceBroadcastReceiver : BroadcastReceiver() {

    @Inject lateinit var taskRunner: TaskRunner
    @Inject lateinit var variableStore: VariableStore
    @Inject lateinit var triggerManager: TriggerManager
    @Inject lateinit var beehiveMobileClient: com.automate.network.BeehiveMobileClient
    @Inject lateinit var metroTicketFlow: com.automate.profiles.metro.MetroTicketFlow
    @Inject lateinit var briefingSpeaker: com.automate.voice.BriefingSpeaker

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "Received broadcast: action=${intent.action}, extras=${intent.extras}")

        when (intent.action) {
            // Geofence transitions — Play Services sends with the PendingIntent's action
            "com.automate.GEOFENCE_TRANSITION",
            null -> {
                // Check if this is actually a geofence transition from Play Services
                val geofencingEvent = GeofencingEvent.fromIntent(intent)
                if (geofencingEvent != null) {
                    handleGeofenceTransition(context, geofencingEvent)
                }
            }

            // Morning prompt response
            "MORNING_RESPONSE" -> {
                val choiceStr = intent.getStringExtra("choice")
                val choice = when (choiceStr) {
                    "WFH" -> com.automate.engine.TaskRunner.MorningChoice.WFH
                    "HOME" -> com.automate.engine.TaskRunner.MorningChoice.HOME
                    "OFFICE" -> com.automate.engine.TaskRunner.MorningChoice.OFFICE
                    else -> {
                        if (intent.getBooleanExtra("going_to_work", false)) com.automate.engine.TaskRunner.MorningChoice.OFFICE
                        else com.automate.engine.TaskRunner.MorningChoice.HOME
                    }
                }
                Log.i(TAG, "Morning prompt response received: choice=$choice")
                taskRunner.handleMorningResponse(choice)
            }

            // WFH Time-Out trigger (from exact shift duration alarm)
            "WFH_TIMEOUT_TRIGGER" -> {
                Log.i(TAG, "WFH shift complete alarm fired, performing Time-Out")
                scope.launch { taskRunner.performWfhTimeOut() }
            }

            // Manual test: trigger WFH flow directly
            "TEST_WFH" -> {
                Log.i(TAG, "Test mode: triggering WFH flow")
                scope.launch { taskRunner.executeWorkFromHomeFlow() }
            }

            // Time-out response
            "TIME_OUT_RESPONSE" -> {
                val watchLocation = intent.getBooleanExtra("watch_location", false)
                taskRunner.handleTimeOutResponse(watchLocation)
            }

            // Metro prompt response
            "METRO_PROMPT_RESPONSE" -> {
                val needMetro = intent.getBooleanExtra("need_metro", false)
                val tripType = intent.getStringExtra("trip_type") ?: if (intent.getBooleanExtra("is_return", false)) "Return" else "Single"
                taskRunner.handleMetroPromptResponse(needMetro, tripType)
            }

            // Test: send metro prompt notification
            "TEST_METRO_PROMPT" -> {
                Log.i(TAG, "Test metro prompt requested")
                taskRunner.sendMetroPrompt()
            }

            // Time-out trigger (from alarm)
            "TIME_OUT_TRIGGER" -> {
                scope.launch { taskRunner.performTimeOut() }
            }

            // End-of-day cutoff (exact alarm): the day is over, stop everything.
            "EOD_CUTOFF" -> {
                Log.i(TAG, "End-of-day cutoff alarm fired")
                scope.launch { taskRunner.handleEndOfDayCutoff() }
            }

            // Diagnostic: speak a test sentence with the configured voice.
            "TEST_SPEAK" -> {
                val text = intent.getStringExtra("text")
                    ?: "AutoMate voice test. One, two, three. This is the male briefing voice."
                val rate = intent.getFloatExtra("rate", -1f)
                if (rate > 0f) {
                    briefingSpeaker.setSpeechRate(rate)
                }
                Log.i(TAG, "Test speak requested (rate=$rate)")
                taskRunner.speakTest(text)
            }

            // Diagnostic: play morning briefing announcement with real calendar regularization
            "TEST_MORNING_BRIEFING" -> {
                val rate = intent.getFloatExtra("rate", -1f)
                if (rate > 0f) {
                    briefingSpeaker.setSpeechRate(rate)
                }
                Log.i(TAG, "Test morning briefing requested (rate=$rate)")
                scope.launch { taskRunner.announceMorningPromptWithBriefing() }
            }

            // Checkout watch window: restart the foreground GPS service an hour
            // before the leave prompt instead of running it all day.
            "CHECKOUT_WATCH" -> {
                scope.launch { taskRunner.beginCheckoutWatch() }
            }

            // Leave prompt (from an exact alarm, so it survives the process being
            // stopped after a punch). Skipped when the user already checked out.
            "TIME_OUT_PROMPT" -> {
                val second = intent.getBooleanExtra("second", false)
                scope.launch {
                    if (!variableStore.isTimedInToday()) {
                        Log.i(TAG, "Leave prompt skipped (already timed out)")
                        return@launch
                    }
                    taskRunner.sendTimeOutPrompt(firstPrompt = !second)
                }
            }

            // Refresh location — force immediate GPS fix
            "com.automate.REFRESH_LOCATION" -> {
                scope.launch {
                    triggerManager.forceLocationUpdate()
                }
            }

            // Morning prompt alarm — send notification
            "MORNING_PROMPT" -> {
                Log.i(TAG, "Morning prompt alarm fired, sending notification")
                taskRunner.sendMorningPrompt()
            }

            // Manual test: open the proximity mini-map (Picture-in-Picture)
            "TEST_NEARBY_MAP" -> {
                Log.i(TAG, "Test: opening nearby mini-map")
                triggerManager.openNearbyMap()
            }

            // Manual test: close the proximity mini-map via the real internal path
            "TEST_CLOSE_NEARBY_MAP" -> {
                Log.i(TAG, "Test: closing nearby mini-map")
                triggerManager.closeNearbyMap()
            }

            // Tap-point calibration: user taps the real button on Beehive's dashboard
            // and the exact coordinates are stored for every future time-in/out tap.
            "CALIBRATE_TIME_IN" -> {
                Log.i(TAG, "Calibration: capturing TIME IN tap point")
                scope.launch { taskRunner.startTapCalibration("IN") }
            }

            "CALIBRATE_TIME_OUT" -> {
                Log.i(TAG, "Calibration: capturing TIME OUT tap point")
                scope.launch { taskRunner.startTapCalibration("OUT") }
            }

            "CANCEL_TAP_CAPTURE" -> {
                Log.i(TAG, "Calibration capture cancelled")
                com.automate.engine.AutoMateAccessibilityService.instance?.endTapCapture()
            }

            // Manual test: trigger time-in flow directly
            "TEST_TIME_IN" -> {
                Log.i(TAG, "Test mode: triggering time-in flow")
                scope.launch { taskRunner.startTimeInFlow() }
            }

            // Manual test: trigger time-out flow directly
            "TEST_TIME_OUT" -> {
                Log.i(TAG, "Test mode: triggering time-out flow")
                scope.launch { taskRunner.performTimeOut() }
            }

            // Manual test: send morning prompt
            "TEST_MORNING" -> {
                Log.i(TAG, "Test mode: sending morning prompt")
                taskRunner.sendMorningPrompt()
            }

            // Schedule time-out prompts for manual time-in (when user clocked in outside app)
            "SCHEDULE_TIMEOUT" -> {
                Log.i(TAG, "Scheduling time-out prompts for manual time-in")
                taskRunner.scheduleTimeOutPromptsForManualTimeIn()
            }

            // Manual test: send metro prompt
            "TEST_METRO_PROMPT" -> {
                Log.i(TAG, "Test mode: sending metro prompt")
                taskRunner.sendMetroPrompt()
            }

            // Manual test: start metro ticket booking flow directly
            "START_METRO_TICKET" -> {
                Log.i(TAG, "Test mode: starting metro ticket booking flow")
                taskRunner.startMetroTicketFlow()
            }

            // Manual test: show outward ticket on watch
            "SHOW_OUTWARD_TICKET" -> {
                Log.i(TAG, "Test mode: showing outward ticket on watch")
                metroTicketFlow.showOutwardTicketOnWatch()
            }

            // Manual test: show return ticket on watch
            "SHOW_RETURN_TICKET" -> {
                Log.i(TAG, "Test mode: showing return ticket on watch")
                metroTicketFlow.showReturnTicketOnWatch()
            }

            // Headless Beehive attendance tests
            "CHECK_BEEHIVE_STATUS" -> {
                Log.i(TAG, "Test: Checking Beehive live status")
                scope.launch {
                    val status = beehiveMobileClient.getAttendanceStatus()
                    if (status != null) {
                        Log.i(TAG, "Live Beehive status: inTime='${status.inTime}', outTime='${status.outTime}', isInTime=${status.isInTime}, isOutTime=${status.isOutTime}")
                        taskRunner.showStatusNotification(
                            "Beehive Live Status",
                            "In: ${status.inTime.ifEmpty { "None" }}, Out: ${status.outTime.ifEmpty { "None" }} (${status.inTimeStatus})"
                        )
                    } else {
                        Log.w(TAG, "Could not fetch Beehive live status")
                    }
                }
            }

            "HEADLESS_TIME_IN" -> {
                Log.i(TAG, "Test mode: triggering time-in flow (headless primary)")
                scope.launch { taskRunner.startTimeInFlow() }
            }

            "HEADLESS_TIME_OUT" -> {
                Log.i(TAG, "Test mode: triggering time-out flow (headless primary)")
                scope.launch { taskRunner.performTimeOut() }
            }

            // Manual test: send time-out prompt
            "TEST_TIMEOUT_PROMPT" -> {
                Log.i(TAG, "Test mode: sending time-out prompt")
                taskRunner.sendTimeOutPrompt()
            }

            // Generic set variable
            "SET_VARIABLE" -> {
                val name = intent.getStringExtra("variable_name") ?: return
                val value = intent.getStringExtra("variable_value") ?: return
                scope.launch {
                    variableStore.setVariable(name, value)
                    Log.i(TAG, "Variable set via broadcast: $name = $value")
                }
            }

            // Dry-run switch: while set, the time-in flow stops at the dashboard and
            // reports the button position instead of submitting attendance.
            "SET_DRY_RUN" -> {
                val on = intent.getBooleanExtra("on", false)
                TaskRunner.dryRun = on
                Log.i(TAG, "Dry run ${if (on) "ENABLED" else "disabled"}")
            }

            "DRY_RUN_TIME_IN" -> {
                Log.i(TAG, "Dry run time-in requested")
                scope.launch { taskRunner.startTimeInFlow() }
            }

            // "I already clocked in myself in Beehive" — record it so checkout prompts
            // still fire and future task durations are calculated from the real time.
            "MANUAL_TIME_IN" -> {
                Log.i(TAG, "Manual time-in: recording and scheduling checkout")
                taskRunner.scheduleTimeOutPromptsForManualTimeIn()
            }

            // Manual arm/disarm from the dashboard, or from a shortcut tile.
            "ARM_TODAY" -> {
                Log.i(TAG, "Manual arm for today")
                taskRunner.handleMorningResponse(true)
            }

            "DISARM_TODAY" -> {
                Log.i(TAG, "Manual disarm for today")
                taskRunner.handleMorningResponse(false)
            }

            // Quick test setup: set all variables for time-out testing
            "TEST_SETUP_TIMEOUT" -> {
                Log.i(TAG, "Test setup: configuring for time-out testing")
                scope.launch {
                    try {
                        variableStore.setArmed(true)
                        Log.i(TAG, "Set armed=true")
                        variableStore.setTimedInToday(true)
                        Log.i(TAG, "Set timed_in_today=true")
                        variableStore.setGoingToWork(true)
                        Log.i(TAG, "Set going_to_work=true")
                        variableStore.setExitWatch(true)
                        Log.i(TAG, "Set exit_watch=true")
                        variableStore.setVariable("time_in_lat", "19.126812", "STRING")
                        variableStore.setVariable("time_in_lng", "72.838510", "STRING")
                        Log.i(TAG, "Set time_in location")
                        variableStore.setWorkDurationHours(6f)
                        Log.i(TAG, "Set work_duration_hours=6")
                        triggerManager.enableGeofences()
                        Log.i(TAG, "Geofences enabled")
                        triggerManager.startLocationTracking()
                        Log.i(TAG, "Aggressive location tracking started (3s)")
                        Log.i(TAG, "Test setup complete")
                    } catch (e: Exception) {
                        Log.e(TAG, "Test setup failed", e)
                    }
                }
            }
        }
    }

    private fun handleGeofenceTransition(context: Context, event: GeofencingEvent) {
        if (event.hasError()) {
            Log.e(TAG, "Geofencing error: ${event.errorCode}")
            return
        }

        val transition = event.geofenceTransition
        val triggeringGeofences = event.triggeringGeofences ?: return

        scope.launch {
            when (transition) {
                Geofence.GEOFENCE_TRANSITION_ENTER -> {
                    val approachOnly = triggeringGeofences.all { it.requestId.startsWith("approach_") }
                    if (approachOnly) {
                        // 1 km approach ring crossed: start GPS so the live mini-map can
                        // open and the crossing is caught within seconds.
                        Log.i(TAG, "Approach ring (1 km) entered — waking GPS and pre-binding accessibility")
                        triggerManager.startLocationTracking()
                        triggerManager.forceLocationUpdate()
                        // Pre-flight the automation layer 1 km out: if the ROM quietly
                        // dropped the accessibility binding, re-bind it now instead of
                        // discovering it at the fence and delaying the punch.
                        com.automate.engine.AutoMateAccessibilityService.ensureBound(context)
                    } else {
                        Log.i(TAG, "Entered geofence area")
                        handleGeofenceEnter(triggeringGeofences)
                    }
                }

                Geofence.GEOFENCE_TRANSITION_EXIT -> {
                    Log.i(TAG, "Exited geofence area")
                    handleGeofenceExit(triggeringGeofences)
                }
            }
        }
    }

    private suspend fun handleGeofenceEnter(geofences: List<Geofence>) {
        val timedInToday = variableStore.isTimedInToday()
        if (timedInToday) {
            Log.i(TAG, "Arrival ignored (already timed in today)")
            return
        }

        val armed = variableStore.isArmed()
        if (armed) {
            Log.i(TAG, "Armed and entered the fence - starting time-in flow")
            triggerManager.closeNearbyMap()
            taskRunner.startTimeInFlow()
            return
        }

        // Not an armed day: the ENTER could still be a drive-by past the office, so
        // verify with a fresh fix before switching the day on. The user asked for
        // time-in to work by location even when the morning prompt was missed.
        when (triggerManager.isInsideAnyGeofence()) {
            true -> {
                Log.i(TAG, "Unarmed arrival verified inside the fence - auto-arming and starting time-in")
                triggerManager.closeNearbyMap()
                taskRunner.autoArmAndTimeIn()
            }
            null -> {
                // No trustworthy fix yet. Start GPS tracking so the back-to-back
                // dwell check (30s inside) can confirm the arrival instead.
                Log.i(TAG, "Unarmed arrival could not be verified yet - starting GPS confirmation")
                triggerManager.startLocationTracking()
            }
            else -> Log.i(TAG, "Unarmed arrival not verified (outside fence) - ignoring")
        }
    }

    private suspend fun handleGeofenceExit(geofences: List<Geofence>) {
        val exitWatch = variableStore.isExitWatch()
        val timedInToday = variableStore.isTimedInToday()

        if (exitWatch && timedInToday) {
            // A confirmed exit is not a time-out by itself: the user could be out
            // for lunch. Make sure GPS tracking is live and let the sustained
            // outside check (10 min) in TriggerManager decide.
            Log.i(TAG, "Exit watch active and user left the fence - starting exit verification")
            triggerManager.startLocationTracking()
            triggerManager.forceLocationUpdate()
        } else {
            Log.i(TAG, "Exit ignored (timedIn=$timedInToday exitWatch=$exitWatch)")
        }
    }

    companion object {
        private const val TAG = "GeofenceReceiver"
    }
}

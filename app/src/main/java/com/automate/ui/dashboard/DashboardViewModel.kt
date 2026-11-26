package com.automate.ui.dashboard

import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.automate.AutoMateApp
import com.automate.MainActivity
import com.automate.domain.model.GeofenceLocation
import com.automate.domain.model.Task
import com.automate.domain.repository.TaskRepository
import com.automate.engine.KeepAliveService
import com.automate.engine.TaskRunner
import com.automate.engine.VariableStore
import com.automate.engine.TriggerManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

data class TaskUiModel(
    val id: Long,
    val name: String,
    val isEnabled: Boolean,
    val triggerDescription: String,
    val actionSummary: String?,
    val lastRunDescription: String?
)

data class LocationUiModel(
    val id: Long,
    val name: String,
    val radiusMeters: Float,
    val isActive: Boolean
)

data class FillReview(
    val lines: List<String>,
    val detail: String,
    val dry: Boolean
)

data class DashboardUiState(
    val isGeofenceEnabled: Boolean = false,
    val isArmed: Boolean = false,
    val tasks: List<TaskUiModel> = emptyList(),
    val locations: List<LocationUiModel> = emptyList(),
    val fillReview: FillReview? = null,
    val isSubmitting: Boolean = false,
    /** Timesheet pipeline runs in dry mode (nothing written to the portal). */
    val isPipelineDry: Boolean = true,
    /** Overlay ("display pop-up windows") grant — needed for the live arrival map. */
    val canDrawOverlays: Boolean = false,
    val isClockedIn: Boolean = false,
    val isWorkFromHome: Boolean = false,
    val attendanceStatusText: String = "Not Clocked In",
    val pendingPrompt: String = "",
    val pendingPromptNotice: String = "",
    val timeoutTargetClock: String = "",
    val timeoutIsFirst: Boolean = true,
    val qrBitmap: android.graphics.Bitmap? = null
)

@HiltViewModel
class DashboardViewModel @Inject constructor(
    application: Application,
    private val repository: TaskRepository,
    private val taskRunner: TaskRunner,
    private val variableStore: VariableStore,
    private val triggerManager: TriggerManager,
    private val beehiveMobileClient: com.automate.network.BeehiveMobileClient,
    private val metroTicketFlow: com.automate.profiles.metro.MetroTicketFlow
) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "DashboardViewModel"
    }

    private val _uiState = MutableStateFlow(DashboardUiState())
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()

    // Debounce flags to prevent duplicate execution
    private var isTimeInRunning = false
    private var isTimeOutRunning = false
    private var isFillRunning = false

    init {
        loadData()
    }

    /** Reads the persisted pipeline mode (dry run by default). */
    private fun isPipelineDry(): Boolean {
        val prefs = getApplication<Application>().getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
        return (prefs.getString("pipeline_dry", "1") ?: "1") != "0"
    }

    /**
     * Switches the timesheet pipeline between dry run (nothing written to the portal)
     * and live (fills and saves the weeks as drafts, still no submit). The choice is
     * persisted in prefs and pushed into the variable store so both agree.
     */
    fun setPipelineDry(dry: Boolean) {
        val context = getApplication<Application>()
        context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("pipeline_dry", if (dry) "1" else "0")
            .apply()
        viewModelScope.launch {
            variableStore.setVariable("pipeline_dry", if (dry) "1" else "0", "STRING")
            _uiState.update { it.copy(isPipelineDry = dry) }
        }
    }

    /** Opens the live arrival mini-map (also used to verify it works). */
    fun openLiveMap() {
        triggerManager.openNearbyMap(manual = true)
    }

    /** Opens the "display pop-up windows" special access screen. */
    fun requestOverlayPermission() {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:${getApplication<Application>().packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            getApplication<Application>().startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not open the overlay permission screen", e)
        }
    }

    private fun loadData() {
        viewModelScope.launch {
            combine(
                repository.getAllTasks(),
                repository.getAllLocations(),
                variableStore.getAllVariables()
            ) { tasks, locations, variables ->
                val isTimedIn = variableStore.isTimedInToday()
                val isWfh = variableStore.isWorkFromHome()
                val epochMsStr = variables["time_in_epoch_ms"]
                val epochMs = epochMsStr?.toLongOrNull()
                val timeStr = epochMs?.let {
                    java.text.SimpleDateFormat("hh:mm a", java.util.Locale.US).format(java.util.Date(it))
                }
                val shiftMs = TaskRunner.getShiftDurationMs()
                val targetOutStr = epochMs?.let {
                    java.text.SimpleDateFormat("hh:mm a", java.util.Locale.US).format(java.util.Date(it + shiftMs))
                }
                val shiftLabel = TaskRunner.getShiftLabel()
                val isArmed = variables["armed"]?.toBoolean() ?: false
                val attendanceText = when {
                    isTimedIn && isWfh && timeStr != null && targetOutStr != null -> "WFH In: $timeStr • Out: $targetOutStr ($shiftLabel)"
                    isTimedIn && timeStr != null && targetOutStr != null -> "In: $timeStr • Out: $targetOutStr ($shiftLabel)"
                    isTimedIn && timeStr != null -> "Clocked In ($timeStr)"
                    isTimedIn -> "Clocked In"
                    isWfh -> "Work From Home"
                    isArmed -> "Armed for Check-In"
                    else -> "Not Clocked In"
                }

                val pendingPrompt = variables["pending_prompt"] ?: ""
                val pendingPromptNotice = variables["morning_prompt_notice"] ?: ""
                val timeoutTargetClock = variables["timeout_target_clock"] ?: ""
                val timeoutIsFirst = variables["timeout_is_first"]?.toBooleanStrictOrNull() ?: true
                val qrBitmap = when (pendingPrompt) {
                    "METRO_OUTWARD_ENTRY", "METRO_OUTWARD_EXIT" -> metroTicketFlow.getSavedTicketBitmap(isReturn = false)
                    "METRO_RETURN" -> metroTicketFlow.getSavedTicketBitmap(isReturn = true)
                    else -> null
                }

                DashboardUiState(
                    isGeofenceEnabled = locations.isNotEmpty(),
                    isArmed = isArmed,
                    isClockedIn = isTimedIn,
                    isWorkFromHome = isWfh,
                    attendanceStatusText = attendanceText,
                    pendingPrompt = pendingPrompt,
                    pendingPromptNotice = pendingPromptNotice,
                    timeoutTargetClock = timeoutTargetClock,
                    timeoutIsFirst = timeoutIsFirst,
                    qrBitmap = qrBitmap,
                    tasks = tasks.map { task ->
                        TaskUiModel(
                            id = task.id,
                            name = task.name,
                            isEnabled = task.isEnabled,
                            triggerDescription = getTriggerDescription(task),
                            actionSummary = getActionSummary(task),
                            lastRunDescription = task.lastRunAt?.let {
                                java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                                    .format(java.util.Date(it))
                            }
                        )
                    },
                    locations = locations.map { loc ->
                        LocationUiModel(
                            id = loc.id,
                            name = loc.name,
                            radiusMeters = loc.radiusMeters,
                            isActive = true
                        )
                    }
                )
            }.collect { state ->
                _uiState.update { current ->
                    current.copy(
                        isGeofenceEnabled = state.isGeofenceEnabled,
                        isArmed = state.isArmed,
                        isClockedIn = state.isClockedIn,
                        isWorkFromHome = state.isWorkFromHome,
                        attendanceStatusText = state.attendanceStatusText,
                        pendingPrompt = state.pendingPrompt,
                        pendingPromptNotice = state.pendingPromptNotice,
                        timeoutTargetClock = state.timeoutTargetClock,
                        timeoutIsFirst = state.timeoutIsFirst,
                        qrBitmap = state.qrBitmap,
                        tasks = state.tasks,
                        locations = state.locations,
                        isPipelineDry = isPipelineDry(),
                        canDrawOverlays = Settings.canDrawOverlays(getApplication())
                    )
                }
            }
        }

        // Background query to live Beehive server to sync exact punch times
        viewModelScope.launch {
            try {
                val live = beehiveMobileClient.getAttendanceStatus()
                if (live != null && !live.isError) {
                    val inTime = live.inTime.trim()
                    val outTime = live.outTime.trim()
                    if (outTime.isNotEmpty()) {
                        _uiState.update { it.copy(isClockedIn = false, attendanceStatusText = "Clocked Out ($outTime)") }
                    } else if (inTime.isNotEmpty()) {
                        variableStore.setTimedInToday(true)
                        val shiftMs = TaskRunner.getShiftDurationMs()
                        val shiftLabel = TaskRunner.getShiftLabel()
                        val parsedEpoch = try {
                            val parser = java.text.SimpleDateFormat("hh:mm a", java.util.Locale.US)
                            val todayCal = java.util.Calendar.getInstance()
                            val parsedDate = parser.parse(inTime)
                            if (parsedDate != null) {
                                val cal = java.util.Calendar.getInstance().apply { time = parsedDate }
                                todayCal.set(java.util.Calendar.HOUR_OF_DAY, cal.get(java.util.Calendar.HOUR_OF_DAY))
                                todayCal.set(java.util.Calendar.MINUTE, cal.get(java.util.Calendar.MINUTE))
                                todayCal.set(java.util.Calendar.SECOND, 0)
                                todayCal.timeInMillis
                            } else null
                        } catch (_: Exception) { null }

                        val targetOutStr = if (parsedEpoch != null) {
                            java.text.SimpleDateFormat("hh:mm a", java.util.Locale.US).format(java.util.Date(parsedEpoch + shiftMs))
                        } else null

                        val statusText = if (targetOutStr != null) {
                            "In: $inTime • Out: $targetOutStr ($shiftLabel)"
                        } else {
                            "Clocked In ($inTime)"
                        }
                        _uiState.update { it.copy(isClockedIn = true, attendanceStatusText = statusText) }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Live status query skipped: ${e.message}")
            }
        }
    }

    /**
     * Manual on/off switch for the day.
     *
     * The morning prompt is the normal way in, but it is an exact alarm the user can miss,
     * and "I am not going in" must always be reachable in one tap. This is the same
     * arm/disarm path the prompt uses.
     */
    fun setArmedForToday(going: Boolean) {
        viewModelScope.launch {
            if (going) {
                taskRunner.armForToday()
            } else {
                taskRunner.disarmForToday("manual toggle")
            }
        }
    }

    /**
     * User already clocked in inside Beehive by hand. Record the time and arm checkout
     * prompts so the day still ends cleanly and durations are calculated correctly.
     */
    fun recordManualTimeIn() {
        viewModelScope.launch {
            taskRunner.scheduleTimeOutPromptsForManualTimeIn()
        }
    }

    fun startWorkFromHome() {
        viewModelScope.launch {
            taskRunner.handleMorningResponse(com.automate.engine.TaskRunner.MorningChoice.WFH)
        }
    }

    fun respondTimeOut(yesLeaving: Boolean) {
        taskRunner.handleTimeOutResponse(yesLeaving)
    }

    fun respondMorning(choice: com.automate.engine.TaskRunner.MorningChoice) {
        taskRunner.handleMorningResponse(choice)
    }

    fun onMetroEntryScanned() {
        metroTicketFlow.onOutwardEntryScanned()
    }

    fun onMetroExitScanned() {
        metroTicketFlow.onOutwardExitScanned()
    }

    fun onMetroReturnScanned() {
        metroTicketFlow.onReturnScanned()
    }

    fun dismissMetroQr() {
        viewModelScope.launch {
            variableStore.setVariable("pending_prompt", "")
        }
    }

    private fun getTriggerDescription(task: Task): String {
        return when (task.trigger.type) {
            com.automate.domain.model.TriggerType.GEOFENCE_ENTER -> {
                "Triggers when you arrive at the office"
            }
            com.automate.domain.model.TriggerType.GEOFENCE_EXIT -> {
                "Triggers when you leave the office"
            }
            com.automate.domain.model.TriggerType.TIME_SCHEDULE -> {
                val hour = task.trigger.hour
                val min = task.trigger.minute
                val period = if (hour < 12) "AM" else "PM"
                val displayHour = when {
                    hour == 0 -> 12
                    hour > 12 -> hour - 12
                    else -> hour
                }
                "Daily at $displayHour:${String.format("%02d", min)} $period"
            }
            com.automate.domain.model.TriggerType.MANUAL -> "Manual"
            com.automate.domain.model.TriggerType.MORNING_PROMPT_RESPONSE -> "Morning prompt"
            com.automate.domain.model.TriggerType.WORK_HOURS_COMPLETE -> "After work hours"
            com.automate.domain.model.TriggerType.DISTANCE_FROM_LOCATION -> {
                "When you're near the office"
            }
            com.automate.domain.model.TriggerType.APP_LAUNCHED -> "When app opens"
        }
    }

    private fun getActionSummary(task: Task): String? {
        if (task.actions.isEmpty()) return null
        return when (task.trigger.type) {
            com.automate.domain.model.TriggerType.GEOFENCE_ENTER -> "Marks your attendance in Beehive HRMS"
            com.automate.domain.model.TriggerType.GEOFENCE_EXIT -> "Marks your time-out in Beehive HRMS"
            com.automate.domain.model.TriggerType.TIME_SCHEDULE -> "Asks if you're going to work today"
            else -> "Automates your workflow"
        }
    }


    fun toggleTask(taskId: Long) {
        viewModelScope.launch {
            val task = repository.getTaskById(taskId) ?: return@launch
            repository.updateTask(task.copy(isEnabled = !task.isEnabled))
        }
    }

    fun startTimeIn() {
        if (isTimeInRunning) {
            Log.w(TAG, "Time In already running, ignoring duplicate tap")
            return
        }
        isTimeInRunning = true
        viewModelScope.launch {
            taskRunner.startTimeInFlow()
            isTimeInRunning = false
        }
    }

    fun performTimeOut() {
        if (isTimeOutRunning) {
            Log.w(TAG, "Time Out already running, ignoring duplicate tap")
            return
        }
        isTimeOutRunning = true
        viewModelScope.launch {
            taskRunner.performTimeOut(force = true)
            isTimeOutRunning = false
        }
    }

    fun startMetroTicketBooking(tripType: String? = null) {
        taskRunner.startMetroTicketFlow(tripType)
    }

    /**
     * Phone-side trigger for the codespace timesheet pipeline: starts the codespace,
     * uploads the trace file and watches the fill. No accessibility service needed.
     */
    fun startFillTimesheet() {
        if (isFillRunning) {
            Log.w(TAG, "Fill already running, ignoring duplicate tap")
            return
        }
        isFillRunning = true
        viewModelScope.launch {
            try {
                val result = taskRunner.runCodespaceFill()
                if (result.ok && result.reportLines.isNotEmpty()) {
                    _uiState.update {
                        it.copy(fillReview = FillReview(result.reportLines, result.detail, result.dry))
                    }
                }
            } finally {
                isFillRunning = false
            }
        }
    }

    fun submitAllTimesheets() {
        if (_uiState.value.isSubmitting) return
        _uiState.update { it.copy(isSubmitting = true) }
        viewModelScope.launch {
            try {
                if (taskRunner.submitTimesheets()) {
                    _uiState.update { it.copy(fillReview = null) }
                }
            } finally {
                _uiState.update { it.copy(isSubmitting = false) }
            }
        }
    }

    fun dismissFillReview() {
        _uiState.update { it.copy(fillReview = null) }
    }
}

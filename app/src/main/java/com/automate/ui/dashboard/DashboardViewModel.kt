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
import com.automate.engine.AutoMateAccessibilityService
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
    val isAccessibilityEnabled: Boolean = false,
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
    val regularizationText: String = "Checking 7-day window…"
)

@HiltViewModel
class DashboardViewModel @Inject constructor(
    application: Application,
    private val repository: TaskRepository,
    private val taskRunner: TaskRunner,
    private val variableStore: VariableStore,
    private val triggerManager: TriggerManager,
    private val beehiveMobileClient: com.automate.network.BeehiveMobileClient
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
        checkAccessibilityService()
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
                val timeStr = epochMsStr?.toLongOrNull()?.let {
                    java.text.SimpleDateFormat("hh:mm a", java.util.Locale.getDefault()).format(java.util.Date(it))
                }
                val isArmed = variables["armed"]?.toBoolean() ?: false
                val attendanceText = when {
                    isTimedIn && isWfh && timeStr != null -> "WFH Active (In at $timeStr)"
                    isTimedIn && timeStr != null -> "Clocked In ($timeStr)"
                    isTimedIn -> "Clocked In"
                    isWfh -> "Work From Home"
                    isArmed -> "Armed for Check-In"
                    else -> "Not Clocked In"
                }

                DashboardUiState(
                    isAccessibilityEnabled = AutoMateAccessibilityService.isEnabled(getApplication()),
                    isGeofenceEnabled = locations.isNotEmpty(),
                    isArmed = isArmed,
                    isClockedIn = isTimedIn,
                    isWorkFromHome = isWfh,
                    attendanceStatusText = attendanceText,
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
                        isAccessibilityEnabled = state.isAccessibilityEnabled,
                        isGeofenceEnabled = state.isGeofenceEnabled,
                        isArmed = state.isArmed,
                        isClockedIn = state.isClockedIn,
                        attendanceStatusText = state.attendanceStatusText,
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
                        beehiveMobileClient.parseAttendanceClockToEpochMs(inTime)?.let { epoch ->
                            variableStore.setVariable("time_in_epoch_ms", epoch.toString(), "LONG")
                        }
                        _uiState.update { it.copy(isClockedIn = true, attendanceStatusText = "Clocked In ($inTime)") }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Live status query skipped: ${e.message}")
            }
        }

        viewModelScope.launch {
            try {
                val candidates = beehiveMobileClient.getRegularizationCandidates()
                val text = if (candidates.isEmpty()) {
                    "No regularizable days in the 7-day window"
                } else {
                    candidates.joinToString(", ") {
                        "${it.date} (${it.day}, ${it.status}, ${it.daysLeft}d left)"
                    }
                }
                _uiState.update { it.copy(regularizationText = text) }
            } catch (e: Exception) {
                Log.d(TAG, "Regularization query skipped: ${e.message}")
                _uiState.update { it.copy(regularizationText = "Unable to load 7-day window") }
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

    private fun checkAccessibilityService() {
        viewModelScope.launch {
            while (true) {
                val isEnabled = AutoMateAccessibilityService.isEnabled(getApplication())
                _uiState.update { it.copy(isAccessibilityEnabled = isEnabled) }
                kotlinx.coroutines.delay(1000)
            }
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
        // Quick accessibility check before starting
        if (!AutoMateAccessibilityService.isEnabled(getApplication())) {
            Log.w(TAG, "Accessibility not enabled, triggering rebind")
            KeepAliveService.checkAndRebind(getApplication())
            // Show notification
            val context: Context = getApplication()
            val intent = Intent(context, MainActivity::class.java)
            val pendingIntent = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_TASK_STATUS)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("Accessibility Service Not Enabled")
                .setContentText("Please enable AutoMate in Settings > Accessibility > AutoMate")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(9997, notification)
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
        // Quick accessibility check before starting
        if (!AutoMateAccessibilityService.isEnabled(getApplication())) {
            Log.w(TAG, "Accessibility not enabled, triggering rebind")
            KeepAliveService.checkAndRebind(getApplication())
            val context: Context = getApplication()
            val intent = Intent(context, MainActivity::class.java)
            val pendingIntent = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, AutoMateApp.CHANNEL_TASK_STATUS)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("Accessibility Service Not Enabled")
                .setContentText("Please enable AutoMate in Settings > Accessibility > AutoMate")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(9996, notification)
            return
        }
        isTimeOutRunning = true
        viewModelScope.launch {
            taskRunner.performTimeOut()
            isTimeOutRunning = false
        }
    }

    fun startMetroTicketBooking() {
        taskRunner.startMetroTicketFlow()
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

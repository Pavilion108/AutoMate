package com.automate.ui.settings

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.automate.AutoMateApp
import com.automate.engine.MorningPromptScheduler
import com.automate.engine.VariableStore
import com.automate.geofence.GeofenceBroadcastReceiver
import com.automate.network.BeehiveMobileClient
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Calendar
import javax.inject.Inject

data class SettingsUiState(
    val workHours: Float = 6f,
    val morningPromptEnabled: Boolean = true,
    val morningHour: Int = 7,
    val morningMinute: Int = 30,
    val geofenceRadius: Float = 200f,
    val exitWatchDistance: Float = 150f,
    val metroPromptDelayMinutes: Int = 60,
    val githubToken: String = "",
    val traceFilePath: String = "/sdcard/Download/trace.csv",
    val screenLockPin: String = "",
    val beehivePunchMode: String = "HEADLESS",
    val beehiveUser: String = "",
    val beehivePassword: String = ""
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val variableStore: VariableStore,
    private val beehiveMobileClient: BeehiveMobileClient
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        loadSettings()
    }

    private fun loadSettings() {
        viewModelScope.launch {
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            val workHours = safeGetFloat(prefs, "work_hours", 6f)
            val morningPrompt = prefs.getBoolean("morning_prompt_enabled", true)
            val morningHour = prefs.getInt("morning_hour", 7)
            val morningMinute = prefs.getInt("morning_minute", 30)
            val geofenceRadius = safeGetFloat(prefs, "geofence_radius", 200f)
            val exitWatchDistance = safeGetFloat(prefs, "exit_watch_distance", 150f)
            val metroPromptDelay = prefs.getInt("metro_prompt_delay_minutes", 60)
            val githubToken = prefs.getString("github_token", "") ?: ""
            val traceFilePath = prefs.getString("trace_file_path", "/sdcard/Download/trace.csv")
                ?: "/sdcard/Download/trace.csv"
            val screenLockPin = prefs.getString("screen_lock_pin", "") ?: ""
            val beehivePunchMode = prefs.getString("beehive_punch_mode", "HEADLESS") ?: "HEADLESS"
            val beehiveUser = prefs.getString("beehive_user", "") ?: ""
            val beehivePassword = prefs.getString("beehive_password", "") ?: ""

            _uiState.value = SettingsUiState(
                workHours = workHours,
                morningPromptEnabled = morningPrompt,
                morningHour = morningHour,
                morningMinute = morningMinute,
                geofenceRadius = geofenceRadius,
                exitWatchDistance = exitWatchDistance,
                metroPromptDelayMinutes = metroPromptDelay,
                githubToken = githubToken,
                traceFilePath = traceFilePath,
                screenLockPin = screenLockPin,
                beehivePunchMode = beehivePunchMode,
                beehiveUser = beehiveUser,
                beehivePassword = beehivePassword
            )

            // Sync work hours to VariableStore
            variableStore.setVariable("work_duration_hours", workHours.toString(), "STRING")
            // Sync the codespace pipeline settings (used by the Fill Timesheet action)
            variableStore.setVariable("github_token", githubToken.trim(), "STRING")
            variableStore.setVariable("trace_file_path", traceFilePath.trim(), "STRING")
            // Sync screen lock PIN
            variableStore.setScreenLockPin(screenLockPin)
            // Sync punch mode
            variableStore.setBeehivePunchMode(beehivePunchMode)
            // Sync Beehive login so the fill pipeline and headless punch use it
            variableStore.setBeehiveUser(beehiveUser)
            variableStore.setBeehivePassword(beehivePassword)

            if (morningPrompt) {
                MorningPromptScheduler.schedule(context, morningHour, morningMinute)
            }
        }
    }

    fun setWorkHours(hours: Float) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(workHours = hours)
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit().putFloat("work_hours", hours).apply()
            variableStore.setVariable("work_duration_hours", hours.toString(), "STRING")
        }
    }

    fun setMorningTime(hour: Int, minute: Int) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(morningHour = hour, morningMinute = minute)
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit()
                .putInt("morning_hour", hour)
                .putInt("morning_minute", minute)
                .apply()

            // Reschedule alarm with new time
            if (_uiState.value.morningPromptEnabled) {
                MorningPromptScheduler.cancel(context)
                MorningPromptScheduler.schedule(context, hour, minute)
            }
        }
    }

    fun setGeofenceRadius(radius: Float) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(geofenceRadius = radius)
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit().putFloat("geofence_radius", radius).apply()
            variableStore.setVariable("geofence_radius", radius.toInt().toString(), "INTEGER")

            // One radius for every saved location: rewrite the rows and re-register
            // the fences right away so all geofences reflect this Settings value.
            try {
                val entryPoint = EntryPointAccessors.fromApplication(
                    context, AutoMateApp.AutomationEntryPoint::class.java
                )
                entryPoint.triggerManager().applyRadiusToAllLocations(radius)
            } catch (e: Exception) {
                android.util.Log.w("SettingsViewModel", "Could not apply radius to all locations", e)
            }
        }
    }

    fun setExitWatchDistance(distance: Float) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(exitWatchDistance = distance)
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit().putFloat("exit_watch_distance", distance).apply()
            variableStore.setVariable("exit_watch_distance", distance.toInt().toString(), "STRING")
        }
    }

    fun setMetroPromptDelay(minutes: Int) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(metroPromptDelayMinutes = minutes)
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit().putInt("metro_prompt_delay_minutes", minutes).apply()
            variableStore.setVariable("metro_prompt_delay_minutes", minutes.toString(), "INTEGER")
        }
    }

    fun setGithubToken(token: String) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(githubToken = token)
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("github_token", token).apply()
            variableStore.setVariable("github_token", token.trim(), "STRING")
        }
    }

    fun setTraceFilePath(path: String) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(traceFilePath = path)
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("trace_file_path", path).apply()
            variableStore.setVariable("trace_file_path", path.trim(), "STRING")
        }
    }

    fun setScreenLockPin(pin: String) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(screenLockPin = pin)
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("screen_lock_pin", pin.trim()).apply()
            variableStore.setScreenLockPin(pin.trim())
        }
    }

    fun setBeehivePunchMode(mode: String) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(beehivePunchMode = mode)
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("beehive_punch_mode", mode.trim()).apply()
            variableStore.setBeehivePunchMode(mode.trim())
        }
    }

    fun setBeehiveCredentials(user: String, password: String) {
        viewModelScope.launch {
            val u = user.trim()
            _uiState.value = _uiState.value.copy(beehiveUser = u, beehivePassword = password)
            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit()
                .putString("beehive_user", u)
                .putString("beehive_password", password)
                .apply()
            variableStore.setBeehiveUser(u)
            variableStore.setBeehivePassword(password)
            // Resolve and cache the numeric user id used by the Mobile API.
            if (u.isNotBlank()) {
                val id = beehiveMobileClient.validateUserName(u)
                android.util.Log.i("SettingsViewModel", "Beehive '$u' -> userid=$id")
            }
        }
    }

    fun toggleMorningPrompt() {
        viewModelScope.launch {
            val newState = !_uiState.value.morningPromptEnabled
            _uiState.value = _uiState.value.copy(morningPromptEnabled = newState)

            val prefs = context.getSharedPreferences("automate_prefs", Context.MODE_PRIVATE)
            prefs.edit().putBoolean("morning_prompt_enabled", newState).apply()

            if (newState) {
                MorningPromptScheduler.schedule(context, _uiState.value.morningHour, _uiState.value.morningMinute)
            } else {
                MorningPromptScheduler.cancel(context)
            }
        }
    }

    private fun safeGetFloat(prefs: android.content.SharedPreferences, key: String, default: Float): Float {
        return try {
            prefs.getFloat(key, default)
        } catch (e: ClassCastException) {
            val intVal = prefs.getInt(key, default.toInt())
            prefs.edit().putFloat(key, intVal.toFloat()).apply()
            intVal.toFloat()
        }
    }
}

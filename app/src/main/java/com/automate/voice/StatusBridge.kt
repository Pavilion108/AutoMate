package com.automate.voice

import com.automate.engine.TaskRunner
import com.automate.engine.TriggerManager
import com.automate.engine.VariableStore
import com.automate.domain.repository.TaskRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tool logic for the voice agent. Kotlin side holds the AutoMate wiring;
 * AutoMateTools (Java) exposes @Tool-annotated wrappers because litertlm's
 * Kotlin metadata is newer than this project's compiler can parse.
 */
@Singleton
class StatusBridge @Inject constructor(
    private val taskRunner: TaskRunner,
    private val triggerManager: TriggerManager,
    private val variableStore: VariableStore,
    private val repository: TaskRepository
) {

    suspend fun getStatus(): Map<String, Any> {
        val loc = triggerManager.getLastKnownLocation()
        val locations = repository.getAllLocations().first()
        return mapOf(
            "armed_for_today" to variableStore.isArmed(),
            "timed_in_today" to variableStore.isTimedInToday(),
            "going_to_work" to variableStore.isGoingToWork(),
            "exit_watch" to variableStore.isExitWatch(),
            "last_location" to (loc?.let { "${it.first},${it.second}" } ?: "unknown"),
            "saved_geofences" to locations.joinToString("; ") { "${it.name} (${it.latitude},${it.longitude}, r${it.radiusMeters.toInt()}m)" }
        )
    }

    suspend fun armForToday(): Map<String, Any> {
        taskRunner.armForToday()
        return mapOf("ok" to true, "state" to "armed")
    }

    suspend fun disarmForToday(reason: String): Map<String, Any> {
        taskRunner.disarmForToday(reason)
        return mapOf("ok" to true, "state" to "disarmed")
    }

    suspend fun recordManualTimeIn(): Map<String, Any> {
        taskRunner.scheduleTimeOutPromptsForManualTimeIn()
        return mapOf("ok" to true, "state" to "timed_in_manual")
    }

    suspend fun timeOut(): Map<String, Any> {
        taskRunner.performTimeOut()
        return mapOf("ok" to true, "state" to "timing_out")
    }

    suspend fun refreshLocation(): Map<String, Any> {
        triggerManager.forceLocationUpdate()
        val loc = triggerManager.getLastKnownLocation()
        return mapOf(
            "ok" to true,
            "location" to (loc?.let { "${it.first},${it.second}" } ?: "unknown")
        )
    }

    suspend fun addOfficeLocation(name: String, latitude: Double, longitude: Double, radiusMeters: Float): Map<String, Any> {
        triggerManager.addGeofence(name, latitude, longitude, radiusMeters)
        return mapOf("ok" to true, "name" to name)
    }
}

package com.automate.voice

import android.content.Context
import android.content.Intent
import android.location.Location
import com.automate.engine.TaskRunner
import com.automate.engine.TriggerManager
import com.automate.engine.VariableStore
import com.automate.domain.repository.TaskRepository
import dagger.hilt.android.qualifiers.ApplicationContext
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
    @ApplicationContext private val context: Context,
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

    suspend fun timeIn(): Map<String, Any> {
        taskRunner.startTimeInFlow()
        return mapOf("ok" to true, "state" to "timed_in")
    }

    suspend fun recordManualTimeIn(): Map<String, Any> {
        taskRunner.scheduleTimeOutPromptsForManualTimeIn()
        return mapOf("ok" to true, "state" to "timed_in_manual")
    }

    suspend fun workFromHome(): Map<String, Any> {
        taskRunner.handleMorningResponse(com.automate.engine.TaskRunner.MorningChoice.WFH)
        return mapOf("ok" to true, "state" to "work_from_home")
    }

    @JvmOverloads
    suspend fun timeOut(force: Boolean = true): Map<String, Any> {
        taskRunner.performTimeOut(force = force)
        return mapOf("ok" to true, "state" to "timing_out")
    }

    suspend fun fillTimesheet(): Map<String, Any> {
        val res = taskRunner.runCodespaceFill()
        return mapOf("ok" to res.ok, "detail" to res.detail)
    }

    @JvmOverloads
    fun startMetroTicketFlow(tripType: String? = null) {
        taskRunner.startMetroTicketFlow(tripType)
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

    suspend fun launchApp(packageName: String): Map<String, Any> {
        return try {
            val pm = context.packageManager
            val intent = pm.getLaunchIntentForPackage(packageName)
                ?: Intent(Intent.ACTION_VIEW).apply {
                    setPackage(packageName)
                }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            mapOf("ok" to true, "packageName" to packageName)
        } catch (e: Exception) {
            mapOf("ok" to false, "error" to (e.message ?: "unknown"))
        }
    }

    suspend fun isInsideGeofence(name: String): Map<String, Any> {
        val loc = triggerManager.getLastKnownLocation()
            ?: triggerManager.getLastKnownLocation().takeIf { false }
        // try to get fresh
        val loc2 = loc ?: run {
            triggerManager.forceLocationUpdate()
            triggerManager.getLastKnownLocation()
        }
        val locations = repository.getAllLocations().first()
        val target = locations.find { it.name.equals(name, ignoreCase = true) }
        if (loc2 == null) return mapOf("ok" to false, "error" to "no_location")
        if (target == null) return mapOf("ok" to false, "error" to "not_found")
        val currentLoc = Location("current").apply {
            latitude = loc2.first
            longitude = loc2.second
        }
        val targetLoc = Location("target").apply {
            latitude = target.latitude
            longitude = target.longitude
        }
        val distance = currentLoc.distanceTo(targetLoc)
        val inside = distance <= target.radiusMeters
        return mapOf(
            "ok" to true,
            "inside" to inside,
            "distanceMeters" to distance,
            "name" to target.name
        )
    }
}

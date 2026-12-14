package com.automate.engine

import android.util.Log
import com.automate.data.db.dao.VariableDao
import com.automate.data.db.entity.VariableEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VariableStore @Inject constructor(
    private val variableDao: VariableDao
) {
    fun getAllVariables(): Flow<Map<String, String>> {
        return variableDao.getAllVariables().map { entities ->
            entities.associate { it.name to it.value }
        }
    }

    suspend fun getVariable(name: String): String? {
        return variableDao.getVariableValue(name)
    }

    suspend fun setVariable(name: String, value: String, type: String = "BOOLEAN") {
        variableDao.setVariable(VariableEntity(name, value, type))
        Log.d(TAG, "Variable set: $name = $value")
    }

    suspend fun getBooleanVariable(name: String): Boolean {
        return getVariable(name)?.toBooleanStrictOrNull() ?: false
    }

    suspend fun setBooleanVariable(name: String, value: Boolean) {
        setVariable(name, value.toString(), "BOOLEAN")
    }

    suspend fun getStringVariable(name: String): String {
        return getVariable(name) ?: ""
    }

    suspend fun setTimeVariable(name: String, hours: Int, minutes: Int) {
        setVariable(name, String.format("%02d:%02d", hours, minutes), "TIME")
    }

    suspend fun getTimeVariable(name: String): Pair<Int, Int>? {
        val value = getVariable(name) ?: return null
        val parts = value.split(":")
        if (parts.size == 2) {
            return Pair(parts[0].toIntOrNull() ?: 0, parts[1].toIntOrNull() ?: 0)
        }
        return null
    }

    suspend fun clearAll() {
        variableDao.clearAll()
    }

    // Predefined variables for the attendance system
    suspend fun isArmed(): Boolean = flagValidToday("armed", "armed_date")
    suspend fun setArmed(value: Boolean) {
        setBooleanVariable("armed", value)
        setVariable("armed_date", todayStamp(), "STRING")
    }

    suspend fun isTimedInToday(): Boolean = flagValidToday("timed_in_today", "timed_in_date")
    suspend fun setTimedInToday(value: Boolean) {
        setBooleanVariable("timed_in_today", value)
        setVariable("timed_in_date", todayStamp(), "STRING")
    }

    /**
     * A day-scoped flag. The old plain boolean survived a failed time-out, so the app
     * believed the user was still clocked in on the NEXT day: the arrival check was
     * skipped (no time-in trigger) and the proximity mini-map never opened. Every
     * day-scoped flag now carries the day it was set on and is cleared when that day
     * is over.
     */
    private suspend fun flagValidToday(flagName: String, dateName: String): Boolean {
        if (!getBooleanVariable(flagName)) return false
        val today = todayStamp()
        val stamp = getVariable(dateName)
        if (stamp.isNullOrBlank() || stamp != today) {
            Log.i(TAG, "Stale '$flagName' from $stamp cleared (today=$today)")
            setBooleanVariable(flagName, false)
            setVariable(dateName, today, "STRING")
            return false
        }
        return true
    }

    private fun todayStamp(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())

    suspend fun isExitWatch(): Boolean = flagValidToday("exit_watch", "exit_watch_date")
    suspend fun setExitWatch(value: Boolean) {
        setBooleanVariable("exit_watch", value)
        setVariable("exit_watch_date", todayStamp(), "STRING")
    }

    suspend fun isGoingToWork(): Boolean = flagValidToday("going_to_work", "going_to_work_date")
    suspend fun setGoingToWork(value: Boolean) {
        setBooleanVariable("going_to_work", value)
        setVariable("going_to_work_date", todayStamp(), "STRING")
    }

    suspend fun isWorkFromHome(): Boolean = flagValidToday("work_from_home", "wfh_date")
    suspend fun setWorkFromHome(value: Boolean) {
        setBooleanVariable("work_from_home", value)
        setVariable("wfh_date", todayStamp(), "STRING")
    }

    suspend fun getWfhTargetTimeOutMs(): Long {
        return getVariable("wfh_target_timeout_ms")?.toLongOrNull() ?: 0L
    }
    suspend fun setWfhTargetTimeOutMs(timeMs: Long) {
        setVariable("wfh_target_timeout_ms", timeMs.toString(), "LONG")
    }

    suspend fun getWorkDurationHours(): Float {
        return getVariable("work_duration_hours")?.toFloatOrNull() ?: 6f
    }

    suspend fun setWorkDurationHours(hours: Float) {
        setVariable("work_duration_hours", hours.toString(), "INTEGER")
    }

    suspend fun getTimeInLocation(): Pair<Double, Double>? {
        val lat = getVariable("time_in_lat")?.toDoubleOrNull()
        val lng = getVariable("time_in_lng")?.toDoubleOrNull()
        if (lat != null && lng != null) return Pair(lat, lng)
        return null
    }

    suspend fun setTimeInLocation(lat: Double, lng: Double) {
        setVariable("time_in_lat", lat.toString(), "STRING")
        setVariable("time_in_lng", lng.toString(), "STRING")
    }

    // === Regularization: per-date punch location + applied guard ===

    suspend fun setPunchLocation(dateKey: String, name: String) {
        if (dateKey.isBlank()) return
        setVariable("punch_loc_name_$dateKey", name.trim(), "STRING")
    }

    suspend fun getPunchLocationName(dateKey: String): String? {
        if (dateKey.isBlank()) return null
        return getStringVariable("punch_loc_name_$dateKey").ifBlank { null }
    }

    suspend fun setPendingTimeInLocationName(name: String) {
        setVariable("pending_time_in_location_name", name.trim(), "STRING")
    }

    suspend fun consumePendingTimeInLocationName(): String? {
        val name = getStringVariable("pending_time_in_location_name")
        if (name.isNotBlank()) setVariable("pending_time_in_location_name", "", "STRING")
        return name.ifBlank { null }
    }

    suspend fun markRegularizationApplied(dateKey: String, applicationId: Int) {
        if (dateKey.isBlank()) return
        setVariable("reg_applied_$dateKey", applicationId.toString(), "STRING")
    }

    suspend fun getRegularizationApplied(dateKey: String): Int? {
        if (dateKey.isBlank()) return null
        return getStringVariable("reg_applied_$dateKey").toIntOrNull()
    }

    // Predefined variables for metro ticket booking
    suspend fun getMetroBotNumber(): String = getStringVariable("metro_bot_number").ifEmpty { com.automate.profiles.metro.MetroTicketProfile.DEFAULT_BOT_NUMBER }
    suspend fun setMetroBotNumber(number: String) = setVariable("metro_bot_number", number, "STRING")

    suspend fun getMetroSourceStation(): String = getStringVariable("metro_source_station").ifEmpty { com.automate.profiles.metro.MetroTicketProfile.DEFAULT_SOURCE }
    suspend fun setMetroSourceStation(station: String) = setVariable("metro_source_station", station, "STRING")

    suspend fun getMetroDestStation(): String = getStringVariable("metro_dest_station").ifEmpty { com.automate.profiles.metro.MetroTicketProfile.DEFAULT_DESTINATION }
    suspend fun setMetroDestStation(station: String) = setVariable("metro_dest_station", station, "STRING")

    suspend fun getMetroTripType(): String = getStringVariable("metro_trip_type").ifEmpty { com.automate.profiles.metro.MetroTicketProfile.DEFAULT_TRIP_TYPE }
    suspend fun setMetroTripType(type: String) = setVariable("metro_trip_type", type, "STRING")

    suspend fun isMetroBookingActive(): Boolean = getBooleanVariable("metro_booking_active")
    suspend fun setMetroBookingActive(active: Boolean) = setBooleanVariable("metro_booking_active", active)

    suspend fun isOutwardTicketReady(): Boolean = flagValidToday("metro_outward_ticket_ready", "metro_ticket_date")
    suspend fun setOutwardTicketReady(ready: Boolean) {
        setVariable("metro_ticket_date", todayStamp(), "STRING")
        setBooleanVariable("metro_outward_ticket_ready", ready)
    }

    suspend fun isReturnTicketReady(): Boolean = flagValidToday("metro_return_ticket_ready", "metro_ticket_date")
    suspend fun setReturnTicketReady(ready: Boolean) {
        setVariable("metro_ticket_date", todayStamp(), "STRING")
        setBooleanVariable("metro_return_ticket_ready", ready)
    }

    // Predefined variables for screen unlock
    suspend fun getScreenLockPin(): String = getStringVariable("screen_lock_pin")
    suspend fun setScreenLockPin(pin: String) = setVariable("screen_lock_pin", pin.trim(), "STRING")

    // Predefined variables for Beehive Punch Mode
    suspend fun getBeehivePunchMode(): String = getStringVariable("beehive_punch_mode").ifEmpty { "HEADLESS" }
    suspend fun setBeehivePunchMode(mode: String) = setVariable("beehive_punch_mode", mode.trim(), "STRING")

    // Beehive portal login. Per-device so a shared APK works for any employee.
    suspend fun getBeehiveUser(): String = getStringVariable("beehive_user")
    suspend fun setBeehiveUser(user: String) = setVariable("beehive_user", user.trim(), "STRING")
    suspend fun getBeehivePassword(): String = getStringVariable("beehive_password")
    suspend fun setBeehivePassword(password: String) = setVariable("beehive_password", password, "STRING")

    companion object {
        private const val TAG = "VariableStore"
    }
}

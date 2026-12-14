package com.automate.engine

import android.util.Log
import com.automate.data.db.dao.GeofenceLocationDao
import com.automate.network.BeehiveMobileClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Builds and submits Beehive attendance regularization applications.
 *
 * It never submits on its own: [buildCandidates] is read-only (calendar, attendance
 * and the preview endpoint), and [apply] is only reachable after the user taps Apply
 * on the review screen.
 */
@Singleton
class RegularizationManager @Inject constructor(
    private val client: BeehiveMobileClient,
    private val variableStore: VariableStore,
    private val geofenceLocationDao: GeofenceLocationDao
) {
    companion object {
        private const val TAG = "RegularizationManager"
        private val DD_MM_YYYY: DateTimeFormatter =
            DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.US)
    }

    data class Candidate(
        val date: String,
        val dateKey: String,
        val day: String,
        val currentStatus: String,
        val currentInTime: String,
        val currentOutTime: String,
        val proposedInTime: String,
        val proposedOutTime: String,
        val proposedOutDate: String,
        val locationName: String,
        val dailyAttendanceId: Int,
        val previewStatus: String,
        val previewHours: String,
        val noTimeIn: Boolean
    )

    data class ApplyResult(
        val success: Boolean,
        val message: String,
        val applicationId: Int
    )

    suspend fun buildCandidates(): List<Candidate> = withContext(Dispatchers.IO) {
        val items = try {
            client.getCalendarRegularization()
        } catch (e: Exception) {
            Log.w(TAG, "Calendar regularization query failed: ${e.message}")
            emptyList()
        }
        if (items.isEmpty()) return@withContext emptyList()

        val result = mutableListOf<Candidate>()
        for (item in items) {
            val dateKey = toKey(item.date) ?: continue
            if (variableStore.getRegularizationApplied(dateKey) != null) continue

            val attendance = try {
                client.getAttendance(item.date)
            } catch (e: Exception) {
                Log.w(TAG, "GetAttendance failed for ${item.date}: ${e.message}")
                null
            } ?: continue

            if (attendance.isError || attendance.dailyAttendanceId <= 0) {
                Log.w(TAG, "Skipping ${item.date}: ${attendance.errorMsg.ifBlank { "no daily attendance id" }}")
                continue
            }
            val effectiveStatus = attendance.fullDayStatus.ifBlank { item.status }
            if (!RegularizationCalc.isRegularizableTitle(effectiveStatus)) {
                Log.i(TAG, "Skipping ${item.date}: status '$effectiveStatus' is not regularizable")
                continue
            }

            val isSaturday = RegularizationCalc.isSaturday(item.date)
            var extra = 0
            var times = RegularizationCalc.computeTimes(
                item.date, attendance.inTime, isSaturday, attendance.shiftInTime, extra
            )
            var preview = preview(item.date, times, attendance.dailyAttendanceId)
            while (preview != null && !preview.isError && extra < 20 &&
                !preview.finalDayStatus.equals("Present", ignoreCase = true)
            ) {
                extra++
                times = RegularizationCalc.computeTimes(
                    item.date, attendance.inTime, isSaturday, attendance.shiftInTime, extra
                )
                preview = preview(item.date, times, attendance.dailyAttendanceId)
            }

            val locationName = variableStore.getPunchLocationName(dateKey)
                ?: defaultLocationName()

            result.add(
                Candidate(
                    date = item.date,
                    dateKey = dateKey,
                    day = item.day,
                    currentStatus = effectiveStatus,
                    currentInTime = attendance.inTime,
                    currentOutTime = attendance.outTime,
                    proposedInTime = times.inTime,
                    proposedOutTime = times.outTime,
                    proposedOutDate = times.outDate,
                    locationName = locationName,
                    dailyAttendanceId = attendance.dailyAttendanceId,
                    previewStatus = preview?.finalDayStatus?.ifBlank { "Unknown" } ?: "Unknown",
                    previewHours = preview?.totalWorkingHours.orEmpty(),
                    noTimeIn = attendance.inTime.isBlank()
                )
            )
        }
        result.sortedByDescending { it.dateKey }
    }

    suspend fun apply(candidate: Candidate, locationName: String, userRemark: String): ApplyResult = withContext(Dispatchers.IO) {
        val reason = RegularizationCalc.composeRemark(userRemark, locationName)
        val result = client.saveAttendanceApplication(
            date = candidate.date,
            inTime = candidate.proposedInTime,
            outDate = candidate.proposedOutDate,
            outTime = candidate.proposedOutTime,
            dailyAttendanceId = candidate.dailyAttendanceId,
            reason = reason
        )
        if (!result.isError) {
            variableStore.markRegularizationApplied(candidate.dateKey, result.applicationId)
            ApplyResult(
                success = true,
                message = if (result.applicationId > 0) {
                    "Submitted (application ${result.applicationId})"
                } else {
                    "Submitted"
                },
                applicationId = result.applicationId
            )
        } else {
            ApplyResult(
                success = false,
                message = result.errorMsg.ifBlank { "Beehive rejected the application" },
                applicationId = 0
            )
        }
    }

    private suspend fun preview(
        date: String,
        times: RegularizationCalc.ProposedTimes,
        dailyAttendanceId: Int
    ): BeehiveMobileClient.FinalDayPreview? = try {
        client.getFinalDayStatus(
            date = date,
            inTime = times.inTime,
            outDate = times.outDate,
            outTime = times.outTime,
            dailyAttendanceId = dailyAttendanceId,
            reason = "preview"
        )
    } catch (e: Exception) {
        Log.w(TAG, "Final-day preview failed for $date: ${e.message}")
        null
    }

    private suspend fun defaultLocationName(): String {
        val fences = try {
            geofenceLocationDao.getAllLocations().first()
        } catch (e: Exception) {
            emptyList()
        }
        if (fences.isEmpty()) return "Office"
        val punch = variableStore.getTimeInLocation() ?: return fences[0].name
        return fences.minByOrNull { fence ->
            val out = FloatArray(1)
            android.location.Location.distanceBetween(
                punch.first, punch.second, fence.latitude, fence.longitude, out
            )
            out[0]
        }?.name ?: "Office"
    }

    private fun toKey(date: String): String? = try {
        LocalDate.parse(date, DD_MM_YYYY).toString()
    } catch (e: Exception) {
        null
    }
}

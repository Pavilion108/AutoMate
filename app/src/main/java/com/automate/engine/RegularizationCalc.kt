package com.automate.engine

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pure time/remark rules for Beehive attendance regularization.
 *
 * Beehive grants "Present" only when the recorded span reaches the full-day
 * threshold: 8h30m on a weekday and 7h on Saturday. The official mobile client
 * keeps the real Time In and lets the user extend the Time Out, so the same rule
 * is encoded here.
 */
object RegularizationCalc {

    const val MAX_REASON_LENGTH = 200
    const val WEEKDAY_FULL_DAY_MINUTES = 8 * 60 + 30
    const val SATURDAY_FULL_DAY_MINUTES = 7 * 60

    private const val DEFAULT_IN_TIME = "10:30 AM"
    private val DD_MM_YYYY: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.US)

    data class ProposedTimes(
        val inTime: String,
        val outTime: String,
        val outDate: String,
        val crossesMidnight: Boolean
    )

    fun requiredMinutes(isSaturday: Boolean): Int =
        if (isSaturday) SATURDAY_FULL_DAY_MINUTES else WEEKDAY_FULL_DAY_MINUTES

    /**
     * Only Absent and Half Day Present / Half Day Absent days are regularizable.
     * Leave, Half Day Leave, weekly off and holidays are explicit and must never be
     * converted into attendance.
     */
    fun isRegularizableTitle(title: String): Boolean {
        val t = title.trim().lowercase(Locale.US)
        if (t.isEmpty()) return false
        if (t.contains("leave")) return false
        if (t.contains("holiday")) return false
        if (t.contains("weekly") || t.contains("week off") || t == "wo" || t == "off") return false
        return t.contains("absent") ||
            t.contains("half day present") ||
            t.contains("half day absent")
    }

    /** Accepts "10:30 AM", "10:30AM" and 24-hour "17:30". */
    fun parseTimeToMinutes(raw: String): Int? {
        val compact = raw.trim().uppercase(Locale.US).replace(" ", "")
        if (compact.isEmpty()) return null

        val isAm: Boolean?
        val core: String
        when {
            compact.endsWith("AM") -> { isAm = true; core = compact.dropLast(2) }
            compact.endsWith("PM") -> { isAm = false; core = compact.dropLast(2) }
            else -> { isAm = null; core = compact }
        }

        val parts = core.split(":")
        if (parts.size != 2) return null
        var hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (minute !in 0..59) return null

        if (isAm == null) {
            if (hour !in 0..23) return null
            return hour * 60 + minute
        }

        if (hour !in 1..12) return null
        if (isAm) {
            if (hour == 12) hour = 0
        } else {
            if (hour != 12) hour += 12
        }
        return hour * 60 + minute
    }

    fun formatTime(minutesOfDay: Int): String {
        val normalized = ((minutesOfDay % 1440) + 1440) % 1440
        val hour24 = normalized / 60
        val minute = normalized % 60
        val suffix = if (hour24 < 12) "AM" else "PM"
        var hour12 = hour24 % 12
        if (hour12 == 0) hour12 = 12
        return String.format(Locale.US, "%02d:%02d %s", hour12, minute, suffix)
    }

    fun isSaturday(date: String): Boolean =
        LocalDate.parse(date, DD_MM_YYYY).dayOfWeek == DayOfWeek.SATURDAY

    fun nextDate(date: String): String =
        LocalDate.parse(date, DD_MM_YYYY).plusDays(1).format(DD_MM_YYYY)

    /**
     * Keeps the real Time In (and therefore its location) and extends the Time Out
     * until the full-day threshold is met. [extraMinutes] is a safety bump used when
     * the live preview still reports a non-Present status.
     */
    fun computeTimes(
        date: String,
        inTime: String,
        isSaturday: Boolean,
        fallbackInTime: String = DEFAULT_IN_TIME,
        extraMinutes: Int = 0
    ): ProposedTimes {
        val inMinutes = parseTimeToMinutes(inTime)
            ?: parseTimeToMinutes(fallbackInTime)
            ?: parseTimeToMinutes(DEFAULT_IN_TIME)!!
        val outTotal = inMinutes + requiredMinutes(isSaturday) + extraMinutes.coerceAtLeast(0)
        val crosses = outTotal >= 1440
        return ProposedTimes(
            inTime = formatTime(inMinutes),
            outTime = formatTime(outTotal),
            outDate = if (crosses) nextDate(date) else date,
            crossesMidnight = crosses
        )
    }

    /** `<user remark> - <location name>`, capped at Beehive's 200-character limit. */
    fun composeRemark(
        userRemark: String,
        locationName: String,
        maxLength: Int = MAX_REASON_LENGTH
    ): String {
        val remark = userRemark.trim()
        val location = locationName.trim()
        if (location.isEmpty()) return remark.take(maxLength)
        if (remark.isEmpty()) return location.take(maxLength)

        val suffix = " - $location"
        if (suffix.length >= maxLength) return suffix.take(maxLength).trim()
        val room = maxLength - suffix.length
        val head = if (remark.length > room) remark.take(room).trimEnd() else remark
        return (head + suffix).trim()
    }
}

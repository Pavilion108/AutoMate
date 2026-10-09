package com.automate.engine

import java.util.Calendar

/**
 * Human-like reasoning about *when* the automation may act.
 *
 * The office has two sensible windows: people arrive in the morning and they leave
 * in the daytime/evening. A geofence crossing (on foot, by car or on a bike) is only
 * the "when did it happen"; this decides the "whether". It is what stops the app from
 * clocking in at 2am, punching itself out during a midnight drive, or treating a
 * Sunday visit as a workday.
 */
object ScheduleReasoning {

    /** Earliest sensible clock-in: 05:00 */
    const val ARRIVE_WINDOW_START_HOUR = 5

    /** Latest sensible clock-in: 13:29 (half-past lunch, you are in or you are not) */
    const val ARRIVE_WINDOW_END_MINUTE = 13 * 60 + 29

    /** Earliest sensible clock-out: 11:30 */
    const val LEAVE_WINDOW_START_MINUTE = 11 * 60 + 30

    fun calendarNow(): Calendar = Calendar.getInstance()

    /** Working days are Monday to Saturday; Sunday is a rest day. */
    fun isWorkday(cal: Calendar = calendarNow()): Boolean =
        cal.get(Calendar.DAY_OF_WEEK) != Calendar.SUNDAY

    private fun minuteOfDay(cal: Calendar): Int =
        cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

    fun inArrivalWindow(cal: Calendar = calendarNow()): Boolean {
        val m = minuteOfDay(cal)
        return m >= ARRIVE_WINDOW_START_HOUR * 60 && m <= ARRIVE_WINDOW_END_MINUTE
    }

    fun inLeaveWindow(cal: Calendar = calendarNow()): Boolean =
        minuteOfDay(cal) >= LEAVE_WINDOW_START_MINUTE

    /**
     * Should the phone clock in right now?
     *
     * Arming (the morning prompt or the dashboard toggle) is an explicit override:
     * if the user said "going in", clock in whenever they actually arrive. Otherwise
     * the decision is inferred from a workday + arrival time + actually being inside
     * the office fence — the same reasoning a human applies walking through the gate.
     */
    fun shouldAutoClockIn(
        armed: Boolean,
        timedInToday: Boolean,
        cal: Calendar = calendarNow()
    ): Boolean {
        if (timedInToday) return false
        if (armed) return true
        return isWorkday(cal) && inArrivalWindow(cal)
    }

    /**
     * Should the phone clock out right now when leaving the fence?
     *
     * Explicit signals (an armed day, or the user opting into location-watching at the
     * timeout prompt) bypass the calendar. Otherwise clock-out is only inferred once
     * it is reasonably late in a workday, so a 2am ride home does not punch us out.
     */
    fun shouldAutoClockOut(
        armed: Boolean,
        timedInToday: Boolean,
        exitWatch: Boolean,
        cal: Calendar = calendarNow()
    ): Boolean {
        if (!timedInToday) return false
        if (armed || exitWatch) return true
        return isWorkday(cal) && inLeaveWindow(cal)
    }
}
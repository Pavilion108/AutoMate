package com.automate.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegularizationCalcTest {

    @Test
    fun weekdayThresholdIsEightHoursThirty() {
        assertEquals(510, RegularizationCalc.requiredMinutes(isSaturday = false))
        val times = RegularizationCalc.computeTimes("01/12/2026", "09:00 AM", isSaturday = false)
        assertEquals("09:00 AM", times.inTime)
        assertEquals("05:30 PM", times.outTime)
        assertEquals("01/12/2026", times.outDate)
        assertFalse(times.crossesMidnight)
    }

    @Test
    fun saturdayThresholdIsSevenHours() {
        assertEquals(420, RegularizationCalc.requiredMinutes(isSaturday = true))
        val times = RegularizationCalc.computeTimes("05/12/2026", "09:20 AM", isSaturday = true)
        assertEquals("04:20 PM", times.outTime)
        assertEquals("05/12/2026", times.outDate)
        assertFalse(times.crossesMidnight)
    }

    @Test
    fun lateTimeInCrossesMidnightAndMovesOutDate() {
        val times = RegularizationCalc.computeTimes("19/11/2026", "03:48 PM", isSaturday = false)
        assertEquals("12:18 AM", times.outTime)
        assertEquals("20/11/2026", times.outDate)
        assertTrue(times.crossesMidnight)
    }

    @Test
    fun emptyTimeInUsesShiftFallback() {
        val times = RegularizationCalc.computeTimes(
            "19/11/2026", "", isSaturday = false, fallbackInTime = "10:30 AM"
        )
        assertEquals("10:30 AM", times.inTime)
        assertEquals("07:00 PM", times.outTime)
    }

    @Test
    fun extraMinutesBumpMovesTheOutTime() {
        val times = RegularizationCalc.computeTimes(
            "01/12/2026", "09:00 AM", isSaturday = false, extraMinutes = 1
        )
        assertEquals("05:31 PM", times.outTime)
    }

    @Test
    fun onlyAbsentAndHalfDaysAreRegularizable() {
        assertTrue(RegularizationCalc.isRegularizableTitle("Absent"))
        assertTrue(RegularizationCalc.isRegularizableTitle("Half Day Present"))
        assertTrue(RegularizationCalc.isRegularizableTitle("Half Day Absent"))
        assertFalse(RegularizationCalc.isRegularizableTitle("Half Day Leave"))
        assertFalse(RegularizationCalc.isRegularizableTitle("Leave"))
        assertFalse(RegularizationCalc.isRegularizableTitle("Weekly Off"))
        assertFalse(RegularizationCalc.isRegularizableTitle("Holiday"))
        assertFalse(RegularizationCalc.isRegularizableTitle("Present"))
        assertFalse(RegularizationCalc.isRegularizableTitle(""))
    }

    @Test
    fun remarkAppendsLocationName() {
        assertEquals(
            "Slept late - Aurion Pro",
            RegularizationCalc.composeRemark("Slept late", "Aurion Pro")
        )
    }

    @Test
    fun remarkIsBoundedToTwoHundredCharacters() {
        val out = RegularizationCalc.composeRemark("x".repeat(500), "Aurion Pro")
        assertEquals(200, out.length)
        assertTrue(out.endsWith(" - Aurion Pro"))
    }

    @Test
    fun timeParsingAcceptsBothDialects() {
        assertEquals(630, RegularizationCalc.parseTimeToMinutes("10:30 AM"))
        assertEquals(630, RegularizationCalc.parseTimeToMinutes("10:30AM"))
        assertEquals(1050, RegularizationCalc.parseTimeToMinutes("05:30 PM"))
        assertEquals(1050, RegularizationCalc.parseTimeToMinutes("17:30"))
        assertEquals(null, RegularizationCalc.parseTimeToMinutes(""))
    }

    @Test
    fun nextDateHandlesYearRollover() {
        assertEquals("01/01/2027", RegularizationCalc.nextDate("31/12/2026"))
    }
}

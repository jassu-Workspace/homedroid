package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import dev.homedroid.QuotaCore.Mode
import dev.homedroid.QuotaCore.Rules
import dev.homedroid.QuotaCore.Window

class QuotaCoreTest {
    private val on = Rules(enabled = true, capPercent = 35)

    private fun input(
        battery: Int = 80, charging: Boolean = false, temp: Double? = 35.0, thermal: Int = 0,
        day: Int = 2, minute: Int = 12 * 60, share: Double? = null,
    ) = QuotaCore.Input(battery, charging, temp, thermal, day, minute, share)

    private fun step(rules: Rules, input: QuotaCore.Input, prev: QuotaCore.State = QuotaCore.INITIAL) = QuotaCore.step(rules, input, prev)

    @Test fun disabledRulesAlwaysRun() {
        val s = step(Rules(enabled = false, onlyCharging = true), input(battery = 1, thermal = 5, temp = 90.0))
        assertTrue(s.mode is Mode.Run)
    }

    // --- schedule ---

    @Test fun emptyWindowsMeansAlways() {
        assertFalse(step(on, input(day = 6, minute = 0)).mode is Mode.Pause)
    }

    @Test fun outsideWindowPauses() {
        val r = on.copy(windows = listOf(Window(setOf(0, 1, 2, 3, 4), 9 * 60, 17 * 60)))
        assertTrue(step(r, input(day = 2, minute = 12 * 60)).mode !is Mode.Pause)
        assertTrue(step(r, input(day = 2, minute = 8 * 60)).mode is Mode.Pause)
        assertTrue(step(r, input(day = 2, minute = 17 * 60)).mode is Mode.Pause)
        assertTrue(step(r, input(day = 5, minute = 12 * 60)).mode is Mode.Pause)
    }

    @Test fun windowCrossingMidnightCoversBothSides() {
        val r = on.copy(windows = listOf(Window((0..6).toSet(), 22 * 60, 6 * 60)))
        assertTrue(step(r, input(minute = 23 * 60 + 30)).mode !is Mode.Pause)
        assertTrue(step(r, input(minute = 5 * 60 + 59)).mode !is Mode.Pause)
        assertTrue(step(r, input(minute = 6 * 60)).mode is Mode.Pause)
        assertTrue(step(r, input(minute = 12 * 60)).mode is Mode.Pause)
    }

    @Test fun earlyMorningHalfBelongsToThePreviousDay() {
        val friday = on.copy(windows = listOf(Window(setOf(4), 22 * 60, 6 * 60)))
        assertTrue("Saturday 01:40 is Friday's window", step(friday, input(day = 5, minute = 100)).mode !is Mode.Pause)
        assertTrue("Friday 01:40 is Thursday's window", step(friday, input(day = 4, minute = 100)).mode is Mode.Pause)
        val sunday = on.copy(windows = listOf(Window(setOf(6), 22 * 60, 6 * 60)))
        assertTrue("Monday 01:40 follows Sunday", step(sunday, input(day = 0, minute = 100)).mode !is Mode.Pause)
    }

    @Test fun windowEndingAtMidnightIncludesTheLastMinute() {
        val r = on.copy(windows = listOf(Window((0..6).toSet(), 18 * 60, 24 * 60)))
        assertTrue(step(r, input(minute = 1439)).mode !is Mode.Pause)
        assertTrue(step(r, input(minute = 0)).mode is Mode.Pause)
    }

    // --- battery, charger, heat ---

    @Test fun pausesBelowMinBatteryAndResumesFiveAbove() {
        val r = on.copy(minBattery = 20)
        val paused = step(r, input(battery = 19))
        assertTrue(paused.mode is Mode.Pause)
        assertTrue("still 22 %: not yet", step(r, input(battery = 24), paused).mode is Mode.Pause)
        assertTrue("25 %: resume", step(r, input(battery = 25), paused).mode !is Mode.Pause)
    }

    @Test fun lowBatteryWhileChargingStillRuns() {
        assertTrue(step(on, input(battery = 3, charging = true)).mode !is Mode.Pause)
    }

    @Test fun pausesWhenOnlyChargingAndUnplugged() {
        val r = on.copy(onlyCharging = true)
        assertTrue(step(r, input(charging = false)).mode is Mode.Pause)
        assertTrue(step(r, input(charging = true)).mode !is Mode.Pause)
    }

    @Test fun pausesAtSevereThermalStatus() {
        assertTrue(step(on, input(thermal = QuotaCore.THERMAL_SEVERE)).mode is Mode.Pause)
        assertTrue(step(on, input(thermal = QuotaCore.THERMAL_SEVERE - 1)).mode !is Mode.Pause)
    }

    @Test fun pausesAtMaxTempAndResumesThreeBelow() {
        val r = on.copy(maxTempC = 45)
        val hot = step(r, input(temp = 45.0))
        assertTrue(hot.mode is Mode.Pause)
        assertTrue("43 °C: not yet", step(r, input(temp = 43.0), hot).mode is Mode.Pause)
        assertTrue("42 °C: resume", step(r, input(temp = 42.0), hot).mode !is Mode.Pause)
    }

    @Test fun readingsAroundAThresholdDoNotFlap() {
        val r = on.copy(maxTempC = 45)
        var s = QuotaCore.INITIAL
        var changes = 0
        for (t in listOf(44.9, 45.0, 44.0, 45.0, 43.5, 44.5, 43.0, 44.0, 43.9, 44.2)) {
            val next = step(r, input(temp = t), s)
            if ((next.mode is Mode.Pause) != (s.mode is Mode.Pause)) changes++
            s = next
        }
        assertEquals(1, changes)
    }

    @Test fun anOldPauseForAnotherReasonDoesNotHoldBackTheTempRule() {
        val r = on.copy(maxTempC = 45, windows = listOf(Window((0..6).toSet(), 9 * 60, 17 * 60)))
        val closed = step(r, input(minute = 3 * 60, temp = 44.0))
        assertTrue(closed.mode is Mode.Pause)
        assertTrue("window open, 44 °C is below the limit", step(r, input(minute = 10 * 60, temp = 44.0), closed).mode !is Mode.Pause)
    }

    @Test fun unknownBatteryAndTemperatureAreIgnored() {
        val r = on.copy(minBattery = 50, maxTempC = 40)
        assertTrue(step(r, input(battery = -1, temp = null)).mode !is Mode.Pause)
    }

    // --- cap ---

    @Test fun capOf100IsRun() {
        assertTrue(step(on.copy(capPercent = 100), input(share = 99.0)).mode is Mode.Run)
    }

    @Test fun niceLevelScalesWithTheCap() {
        fun level(cap: Int) = (step(on.copy(capPercent = cap), input()).mode as Mode.Nice).level
        assertEquals(19, level(30))
        assertEquals(19, level(40))
        assertEquals(10, level(70))
        assertEquals(1, level(99))
    }

    @Test fun unknownShareStaysNice() {
        var s = QuotaCore.INITIAL
        repeat(10) { s = step(on, input(share = null), s) }
        assertTrue(s.mode is Mode.Nice)
    }

    @Test fun escalatesToDutyAfterThreeTicksOverTheCap() {
        var s = QuotaCore.INITIAL
        s = step(on, input(share = 70.0), s); assertTrue(s.mode is Mode.Nice)
        s = step(on, input(share = 70.0), s); assertTrue(s.mode is Mode.Nice)
        s = step(on, input(share = 70.0), s)
        val duty = s.mode as Mode.Duty
        assertEquals(100, duty.runMs)
        assertEquals(QuotaCore.PERIOD_MS, duty.runMs + duty.stopMs)
    }

    @Test fun aSingleSpikeDoesNotEscalate() {
        var s = QuotaCore.INITIAL
        s = step(on, input(share = 90.0), s)
        s = step(on, input(share = 35.0), s)
        s = step(on, input(share = 90.0), s)
        s = step(on, input(share = 90.0), s)
        assertTrue(s.mode is Mode.Nice)
    }

    @Test fun dutyAdjustsFromItsCurrentRunTime() {
        val on35 = on
        val prev = QuotaCore.State(Mode.Duty(100, 100), over = 0, under = 0)
        assertEquals("on target: unchanged", 100, (step(on35, input(share = 35.0), prev).mode as Mode.Duty).runMs)
        assertEquals("too high: shorter", 70, (step(on35, input(share = 50.0), prev).mode as Mode.Duty).runMs)
    }

    @Test fun dutyRunTimeStaysInItsBounds() {
        val prev = QuotaCore.State(Mode.Duty(100, 100), 0, 0)
        val low = step(on, input(share = 5000.0), prev).mode as Mode.Duty
        assertEquals(20, low.runMs)
        val high = step(on, input(share = 5.0), prev).mode as Mode.Duty
        assertEquals(QuotaCore.PERIOD_MS, high.runMs)
        assertEquals(0, high.stopMs)
    }

    @Test fun returnsToNiceAfterSixTicksWellUnderTheCap() {
        var s = QuotaCore.State(Mode.Duty(100, 100), 0, 0)
        repeat(5) { s = step(on, input(share = 20.0), s); assertTrue(s.mode is Mode.Duty) }
        s = step(on, input(share = 20.0), s)
        assertTrue(s.mode is Mode.Nice)
    }

    // --- rules JSON ---

    private fun parse(vararg pairs: Pair<String, Any>) = QuotaCore.parseRules(JSONObject(mapOf(*pairs)))

    @Test fun emptyJsonGivesTheDefaults() {
        assertEquals(Rules.DEFAULT, QuotaCore.parseRules(JSONObject()).getOrThrow())
        assertFalse(Rules.DEFAULT.enabled)
        assertEquals(35, Rules.DEFAULT.capPercent)
        assertEquals(20, Rules.DEFAULT.minBattery)
        assertEquals(45, Rules.DEFAULT.maxTempC)
    }

    @Test fun rejectsBadNumbersAndTypes() {
        for (bad in listOf<Any>(0, 9, 101, "abc", "35", 35.5, true)) {
            val e = parse("capPercent" to bad).exceptionOrNull()
            assertNotNull("capPercent $bad", e)
            assertTrue(e!!.message, e.message!!.contains("capPercent"))
        }
        assertNotNull(parse("minBattery" to 101).exceptionOrNull())
        assertNotNull(parse("minBattery" to -1).exceptionOrNull())
        assertNotNull(parse("maxTempC" to 39).exceptionOrNull())
        assertNotNull(parse("maxTempC" to 61).exceptionOrNull())
        assertNotNull(parse("enabled" to "yes").exceptionOrNull())
        assertNotNull(parse("onlyCharging" to 1).exceptionOrNull())
    }

    @Test fun rejectsBadWindows() {
        fun window(days: List<Int>, start: String, end: String) =
            parse("windows" to listOf(mapOf("days" to days, "start" to start, "end" to end))).exceptionOrNull()
        assertNull(window(listOf(0, 6), "09:00", "17:00"))
        assertNull("crosses midnight", window(listOf(0), "22:00", "06:00"))
        assertNull("until midnight", window(listOf(0), "18:00", "24:00"))
        assertNotNull("empty", window(listOf(0), "09:00", "09:00"))
        assertNotNull("no days", window(emptyList(), "09:00", "17:00"))
        assertNotNull("day 7", window(listOf(7), "09:00", "17:00"))
        assertNotNull("day -1", window(listOf(-1), "09:00", "17:00"))
        assertNotNull("25:00", window(listOf(0), "09:00", "25:00"))
        assertNotNull("minutes", window(listOf(0), "09:60", "17:00"))
        assertNotNull("format", window(listOf(0), "9am", "17:00"))
        assertNotNull("24:00 as a start", window(listOf(0), "24:00", "06:00"))
    }

    @Test fun rulesRoundTripThroughJson() {
        val rules = Rules(true, 40, 25, true, 50, listOf(Window(setOf(0, 2, 4), 22 * 60, 6 * 60), Window(setOf(5), 0, 24 * 60)))
        assertEquals(rules, QuotaCore.parseRules(rules.toJson()).getOrThrow())
    }

    @Test fun calendarDaysMapToMondayZero() {
        assertEquals(0, QuotaCore.dayIndex(java.util.Calendar.MONDAY))
        assertEquals(5, QuotaCore.dayIndex(java.util.Calendar.SATURDAY))
        assertEquals(6, QuotaCore.dayIndex(java.util.Calendar.SUNDAY))
    }

    // --- measuring ---

    @Test fun shareIsAPercentOfAllCores() {
        // One of four cores busy for a whole second: 100 ticks of 100 per second.
        assertEquals(25.0, QuotaCore.sharePercent(0, 100, 1000, 100, 4), 0.001)
        assertEquals(100.0, QuotaCore.sharePercent(0, 400, 1000, 100, 4), 0.001)
    }

    @Test fun shareHandlesCountersGoingBackwardsAndZeroTime() {
        assertEquals(0.0, QuotaCore.sharePercent(500, 100, 1000, 100, 4), 0.0)
        assertEquals(0.0, QuotaCore.sharePercent(0, 100, 0, 100, 4), 0.0)
        assertEquals(0.0, QuotaCore.sharePercent(0, 100, 1000, 100, 0), 0.0)
    }
}

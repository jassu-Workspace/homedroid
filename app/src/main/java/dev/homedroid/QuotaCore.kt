package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject

/**
 * What the CPU quota does, as pure functions so [QuotaCoreTest] covers the odd cases: whether the phone
 * may work now (schedule, battery, charger, heat), how hard to hold its daemons back to meet the cap,
 * and how rules and CPU readings are parsed. [QuotaGovernor] feeds it readings and applies the answer.
 */
object QuotaCore {
    /** Android's PowerManager.THERMAL_STATUS_SEVERE. */
    const val THERMAL_SEVERE = 3

    /** One duty-cycle period: a daemon runs [Mode.Duty.runMs] of it and is stopped for the rest. */
    const val PERIOD_MS = 200

    private const val OVER_TICKS = 3
    private const val UNDER_TICKS = 6
    private const val OVER_MARGIN = 5
    private const val UNDER_MARGIN = 10
    private const val MIN_RUN_MS = 20
    private const val BATTERY_RESUME_GAP = 5
    private const val TEMP_RESUME_GAP = 3

    /** Days are Monday 0 to Sunday 6; minutes 0..1440. [startMin] > [endMin] crosses midnight into the next day. */
    data class Window(val days: Set<Int>, val startMin: Int, val endMin: Int)

    data class Rules(
        val enabled: Boolean = false,
        val capPercent: Int = 35,
        val minBattery: Int = 20,
        val onlyCharging: Boolean = false,
        val maxTempC: Int = 45,
        val windows: List<Window> = emptyList(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("enabled", enabled).put("capPercent", capPercent).put("minBattery", minBattery)
            .put("onlyCharging", onlyCharging).put("maxTempC", maxTempC)
            .put("windows", JSONArray().also { arr ->
                for (w in windows) arr.put(JSONObject().put("days", JSONArray(w.days.sorted())).put("start", clock(w.startMin)).put("end", clock(w.endMin)))
            })

        companion object { val DEFAULT = Rules() }
    }

    /** [battery] is -1 when unknown; [tempC] and [sharePercent] are null when unknown. */
    class Input(
        val battery: Int,
        val charging: Boolean,
        val tempC: Double?,
        val thermalStatus: Int,
        /** Monday 0 to Sunday 6. */
        val dayOfWeek: Int,
        val minuteOfDay: Int,
        /** Share of all CPU cores the managed daemons used since the last reading, in percent. */
        val sharePercent: Double?,
    )

    sealed class Mode {
        abstract val reason: String
        class Run(override val reason: String = "") : Mode()
        class Nice(val level: Int, override val reason: String = "") : Mode()
        class Duty(val runMs: Int, val stopMs: Int, override val reason: String = "") : Mode()
        /** [gate] names the rule that paused it, so only that rule's resume margin applies. */
        class Pause(val gate: String, override val reason: String = "") : Mode()
    }

    class State(val mode: Mode, val over: Int, val under: Int)

    val INITIAL = State(Mode.Run(), 0, 0)

    fun step(rules: Rules, input: Input, prev: State): State {
        if (!rules.enabled) return State(Mode.Run("Quota is off"), 0, 0)
        val before = (prev.mode as? Mode.Pause)?.gate
        fun pause(gate: String, why: String) = State(Mode.Pause(gate, why), 0, 0)

        if (!inWindow(rules.windows, input.dayOfWeek, input.minuteOfDay)) return pause("schedule", "Outside the schedule")
        if (rules.onlyCharging && !input.charging) return pause("charging", "Waiting for the charger")
        if (input.battery in 0..100 && !input.charging) {
            val limit = rules.minBattery + if (before == "battery") BATTERY_RESUME_GAP else 0
            if (input.battery < limit) return pause("battery", "Battery ${input.battery}%")
        }
        if (input.thermalStatus >= THERMAL_SEVERE) return pause("thermal", "The phone reports it is too hot")
        input.tempC?.let { t ->
            val limit = rules.maxTempC - if (before == "temp") TEMP_RESUME_GAP else 0
            if (before == "temp" && t > limit || before != "temp" && t >= limit) return pause("temp", "Temperature ${t.toInt()} °C")
        }

        if (rules.capPercent >= 100) return State(Mode.Run("No cap"), 0, 0)
        val cap = rules.capPercent
        val share = input.sharePercent
        val over = if (share != null && share > cap + OVER_MARGIN) prev.over + 1 else if (share != null) 0 else prev.over
        val under = if (share != null && share < cap - UNDER_MARGIN) prev.under + 1 else if (share != null) 0 else prev.under
        val duty = prev.mode as? Mode.Duty

        if (duty != null) {
            if (under >= UNDER_TICKS) return State(Mode.Nice(niceLevel(cap), "Back under the cap"), 0, 0)
            // The share was measured while throttled, so scale the run time it had, not start again.
            val run = if (share != null && share > 0) duty.runMs * cap / share else duty.runMs.toDouble()
            return State(dutyOf(run / PERIOD_MS, "Holding the cap by pausing"), over, under)
        }
        if (over >= OVER_TICKS && share != null) {
            return State(dutyOf(cap / share, "Holding the cap by pausing"), over, 0)
        }
        return State(Mode.Nice(niceLevel(cap), "Lower priority"), over, under)
    }

    /** Nice 19 at a cap of 40 or less, down to 1 at 99. */
    private fun niceLevel(cap: Int): Int = Math.round(19.0 * (100 - cap) / 60).toInt().coerceIn(1, 19)

    private fun dutyOf(fraction: Double, why: String): Mode.Duty {
        val run = Math.round(PERIOD_MS * fraction.coerceIn(0.0, 1.0)).toInt().coerceIn(MIN_RUN_MS, PERIOD_MS)
        return Mode.Duty(run, PERIOD_MS - run, why)
    }

    private fun inWindow(windows: List<Window>, day: Int, minute: Int): Boolean {
        if (windows.isEmpty()) return true
        val yesterday = (day + 6) % 7
        return windows.any { w ->
            if (w.startMin < w.endMin) day in w.days && minute >= w.startMin && minute < w.endMin
            else (day in w.days && minute >= w.startMin) || (yesterday in w.days && minute < w.endMin)
        }
    }

    // --- rules as JSON ---------------------------------------------------------------------

    fun parseRules(json: JSONObject): Result<Rules> = runCatching {
        val d = Rules.DEFAULT
        fun bool(key: String, default: Boolean): Boolean {
            val v = json.opt(key) ?: return default
            return v as? Boolean ?: throw IllegalArgumentException("$key must be true or false")
        }
        fun int(key: String, default: Int, range: IntRange): Int {
            val v = json.opt(key) ?: return default
            val n = v as? Int ?: throw IllegalArgumentException("$key must be a whole number from ${range.first} to ${range.last}")
            if (n !in range) throw IllegalArgumentException("$key must be a whole number from ${range.first} to ${range.last}")
            return n
        }
        val windows = json.opt("windows")?.let { arr ->
            val a = arr as? JSONArray ?: throw IllegalArgumentException("windows must be a list")
            (0 until a.length()).map { parseWindow(a.opt(it)) }
        } ?: emptyList()
        Rules(
            enabled = bool("enabled", d.enabled),
            capPercent = int("capPercent", d.capPercent, 10..100),
            minBattery = int("minBattery", d.minBattery, 0..100),
            onlyCharging = bool("onlyCharging", d.onlyCharging),
            maxTempC = int("maxTempC", d.maxTempC, 40..60),
            windows = windows,
        )
    }

    private fun parseWindow(o: Any?): Window {
        val w = o as? JSONObject ?: throw IllegalArgumentException("each window must be an object")
        val days = w.optJSONArray("days") ?: throw IllegalArgumentException("a window needs days")
        val set = (0 until days.length()).map { days.opt(it) as? Int ?: throw IllegalArgumentException("window days must be 0 (Monday) to 6 (Sunday)") }.toSet()
        if (set.isEmpty() || set.any { it !in 0..6 }) throw IllegalArgumentException("window days must be 0 (Monday) to 6 (Sunday)")
        val start = minutes(w.opt("start"), allow24 = false)
        val end = minutes(w.opt("end"), allow24 = true)
        if (start == end) throw IllegalArgumentException("a window must start and end at different times")
        return Window(set, start, end)
    }

    private val CLOCK = Regex("""(\d{1,2}):(\d{2})""")

    private fun minutes(v: Any?, allow24: Boolean): Int {
        val m = (v as? String)?.let(CLOCK::matchEntire) ?: throw IllegalArgumentException("window times look like 09:30")
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        val total = h * 60 + min
        val max = if (allow24) 24 * 60 else 24 * 60 - 1
        if (min > 59 || total > max) throw IllegalArgumentException("window times look like 09:30" + if (allow24) " (24:00 ends at midnight)" else "")
        return total
    }

    private fun clock(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)

    /** Monday 0 to Sunday 6, from java.util.Calendar's Sunday 1 to Saturday 7. */
    fun dayIndex(calendarDayOfWeek: Int): Int = (calendarDayOfWeek + 5) % 7

    // --- measuring ------------------------------------------------------------------------

    /** CPU used between two readings of a group's tick count, as a percent of all [cores]. */
    fun sharePercent(prevTicks: Long, nowTicks: Long, dtMs: Long, clockTicks: Long, cores: Int): Double {
        if (dtMs <= 0 || clockTicks <= 0 || cores <= 0) return 0.0
        return (nowTicks - prevTicks).coerceAtLeast(0) * 1000.0 / clockTicks / dtMs / cores * 100
    }
}

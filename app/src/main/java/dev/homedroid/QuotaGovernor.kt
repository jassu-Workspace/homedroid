package dev.homedroid

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Every few seconds: reads how much CPU the daemons used and how the phone is doing, asks [QuotaCore]
 * what to do, and tells the [Supervisor]. Keeps the last hour of readings for the dashboard and for measuring
 * how close the phone stays to its cap.
 */
class QuotaGovernor(context: Context, private val cfg: Config) {
    private val ctx = context.applicationContext
    private val clockTicks = Os.sysconf(OsConstants._SC_CLK_TCK).takeIf { it > 0 } ?: 100L
    private val cores = Runtime.getRuntime().availableProcessors()

    @Volatile private var rules = cfg.quotaRules
    @Volatile private var state = QuotaCore.INITIAL
    @Volatile private var share: Double? = null
    private var task: ScheduledFuture<*>? = null
    private var watched: Supervisor? = null
    private var lastTicks = 0L
    private var lastAt = 0L
    private val samples = ArrayDeque<Triple<Long, Double?, String>>()

    /** What a supervisor that starts now should begin with. */
    fun mode(): QuotaCore.Mode = state.mode

    fun rules(): QuotaCore.Rules = rules

    /** Saves [r]; it takes effect on the next reading. */
    fun setRules(r: QuotaCore.Rules) {
        cfg.quotaRules = r
        rules = r
    }

    fun start(scheduler: ScheduledExecutorService) {
        // A failed reading must not cancel the schedule.
        task = scheduler.scheduleWithFixedDelay({ runCatching(::tick) }, TICK_S, TICK_S, TimeUnit.SECONDS)
    }

    /** Stops governing and lets every daemon run normally again. */
    fun stop() {
        task?.cancel(false)
        ServerService.supervisor?.setMode(QuotaCore.Mode.Run())
    }

    private fun tick() {
        val sv = ServerService.supervisor ?: return
        val now = SystemClock.elapsedRealtime()
        val ticks = sv.totalTicks()
        // A new supervisor starts its counters again, so the first reading after one has no share.
        share = if (watched === sv && lastAt > 0) QuotaCore.sharePercent(lastTicks, ticks, now - lastAt, clockTicks, cores) else null
        watched = sv
        lastTicks = ticks
        lastAt = now

        val device = Device(ctx)
        val cal = Calendar.getInstance()
        val input = QuotaCore.Input(
            battery = device.batteryPercent,
            charging = device.charging,
            // 0.0 is what a missing reading looks like (see Device).
            tempC = device.batteryTempC.toDouble().takeIf { it != 0.0 },
            thermalStatus = ctx.getSystemService(PowerManager::class.java).currentThermalStatus,
            dayOfWeek = QuotaCore.dayIndex(cal.get(Calendar.DAY_OF_WEEK)),
            minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE),
            sharePercent = share,
        )
        state = QuotaCore.step(rules, input, state)
        // Every tick, so new threads and restarted daemons are caught too.
        sv.setMode(state.mode)
        synchronized(samples) {
            if (samples.size == SAMPLES) samples.removeFirst()
            samples.addLast(Triple(System.currentTimeMillis(), share, name(state.mode)))
        }
    }

    private fun name(m: QuotaCore.Mode) = when (m) {
        is QuotaCore.Mode.Run -> "run"
        is QuotaCore.Mode.Nice -> "nice"
        is QuotaCore.Mode.Duty -> "duty"
        is QuotaCore.Mode.Pause -> "pause"
    }

    /** For GET /api/quota: the mode now, the rules, and the last hour of readings. */
    fun snapshot(): JSONObject {
        val m = state.mode
        val mode = JSONObject().put("name", name(m)).put("reason", m.reason)
        when (m) {
            is QuotaCore.Mode.Nice -> mode.put("level", m.level)
            is QuotaCore.Mode.Duty -> mode.put("runMs", m.runMs).put("stopMs", m.stopMs)
            is QuotaCore.Mode.Pause -> mode.put("gate", m.gate)
            is QuotaCore.Mode.Run -> {}
        }
        val list = JSONArray()
        synchronized(samples) {
            for ((t, s, n) in samples) list.put(JSONObject().put("t", t).put("share", s ?: JSONObject.NULL).put("mode", n))
        }
        return JSONObject().put("mode", mode).put("sharePercent", share ?: JSONObject.NULL)
            .put("rules", rules.toJson()).put("samples", list)
    }

    companion object {
        private const val TICK_S = 5L

        /** One hour of readings. */
        private const val SAMPLES = 720
    }
}

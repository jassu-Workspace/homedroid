package dev.homedroid

import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.SIGCONT
import android.system.OsConstants.SIGSTOP
import java.io.File

/**
 * Holds a daemon's process group back so the phone stays under its CPU cap, without root: a lower
 * priority for every thread (nice), or a stop/continue duty cycle. [QuotaCore] decides how much; this only applies it.
 */
object Throttle {
    /** How far a daemon may be held back. [NONE] is never touched; [NICE] gets a lower priority but is never stopped by the duty cycle. */
    enum class Class { NONE, NICE, DUTY }

    /** Process ids in process group [group], read from /proc (the app can only see its own children). */
    fun pidsIn(group: Int): List<Int> {
        if (group <= 0) return emptyList()
        return File("/proc").list().orEmpty().mapNotNull { it.toIntOrNull() }.filter { Setsid.statOf(it)?.pgrp == group }
    }

    /** CPU ticks (user + system) of everything in [group] now. Processes that already exited are not counted. */
    fun ticksIn(group: Int): Long = pidsIn(group).sumOf { Setsid.statOf(it)?.ticks ?: 0L }

    /** Sets nice [level] (0 = normal, 19 = lowest priority) on every thread of every process in [group]; false if any refused. */
    fun setNice(group: Int, level: Int): Boolean {
        var ok = true
        for (pid in pidsIn(group)) {
            for (tid in File("/proc/$pid/task").list().orEmpty().mapNotNull { it.toIntOrNull() }) {
                try {
                    Process.setThreadPriority(tid, level)
                } catch (_: SecurityException) {
                    ok = false
                } catch (_: IllegalArgumentException) {
                    // The thread ended between listing and setting.
                }
            }
        }
        return ok
    }

    fun stop(group: Int) = signal(group, SIGSTOP)

    fun resume(group: Int) = signal(group, SIGCONT)

    private fun signal(group: Int, sig: Int) {
        if (group <= 0) return
        try { Os.kill(-group, sig) } catch (_: ErrnoException) {}
    }

    /** Stops [group] for stopMs, runs it for runMs, again and again, until [end]. The run and stop times can change while it runs. */
    class DutyCycle(private val group: Int, @Volatile var runMs: Int, @Volatile var stopMs: Int) {
        private val thread = Thread(::loop, "duty-$group").apply { isDaemon = true }

        fun start() = thread.start()

        /** Ends the cycle and leaves the group running. */
        fun end() {
            thread.interrupt()
            thread.join(500)
            resume(group)
        }

        private fun loop() {
            try {
                while (true) {
                    if (stopMs > 0) { stop(group); Thread.sleep(stopMs.toLong()) }
                    resume(group)
                    Thread.sleep(runMs.coerceAtLeast(1).toLong())
                }
            } catch (_: InterruptedException) {
            }
        }
    }
}

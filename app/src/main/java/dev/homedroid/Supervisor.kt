package dev.homedroid

import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.SIGKILL
import android.system.OsConstants.SIGTERM
import java.io.File
import java.io.FileWriter

/**
 * Runs each [Spec] on its own thread and restarts it with exponential backoff when it exits.
 *
 * Every daemon starts in its own session (setsid), and stops are sent to that whole process
 * group. Signalling only the direct child isn't enough: proot ignores SIGTERM, and killing it
 * orphans the program it was tracing.
 */
class Supervisor(private val paths: Paths, specs: List<Spec>) {
    enum class State { STARTING, RUNNING, BACKOFF, STOPPED }

    val daemons = specs.map { Daemon(it) }

    fun start() = daemons.forEach { it.start() }

    /** Holds every daemon back as [mode] says (see [QuotaGovernor]); also remembered for daemons that start later. */
    fun setMode(mode: QuotaCore.Mode) = daemons.forEach { it.apply(mode) }

    /** CPU ticks used by every daemon's process group now. */
    fun totalTicks(): Long = daemons.sumOf { it.ticks() }

    /** Sends SIGTERM to everything, then SIGKILLs whatever is still alive after a grace period. */
    fun stop() {
        daemons.forEach { it.signalStop() }
        daemons.forEach { it.awaitStop(GRACE_MS) }
    }

    inner class Daemon(val spec: Spec) {
        @Volatile var state = State.STARTING; private set
        @Volatile var restarts = 0; private set
        val log = LogRing(200)

        @Volatile private var process: Process? = null
        @Volatile private var pgid = 0
        @Volatile private var stopping = false
        @Volatile private var restartRequested = false
        @Volatile private var mode: QuotaCore.Mode = QuotaCore.Mode.Run()
        @Volatile private var duty: Throttle.DutyCycle? = null
        /** Whether a mode other than Run was ever applied; until then Run changes nothing, so a phone without a quota is left alone. */
        private var touched = false
        private var priorityWarned = false
        private var thread: Thread? = null

        /** Remembers [m] and applies it to the running process group, if any. A restarted daemon starts in the latest mode. */
        @Synchronized fun apply(m: QuotaCore.Mode) {
            mode = m
            val g = pgid.takeIf { it > 0 } ?: return
            // A daemon on its way out must not be stopped again after release() resumed it.
            if (stopping || spec.throttle == Throttle.Class.NONE) return
            if (m is QuotaCore.Mode.Run && !touched) return
            touched = m !is QuotaCore.Mode.Run
            when (m) {
                is QuotaCore.Mode.Run -> { endDuty(); Throttle.resume(g); setNice(g, 0) }
                is QuotaCore.Mode.Nice -> { endDuty(); Throttle.resume(g); setNice(g, m.level) }
                is QuotaCore.Mode.Pause -> { endDuty(); Throttle.stop(g) }
                is QuotaCore.Mode.Duty -> {
                    setNice(g, 19)
                    if (spec.throttle != Throttle.Class.DUTY) { endDuty(); Throttle.resume(g) }
                    else duty?.also { it.runMs = m.runMs; it.stopMs = m.stopMs }
                        ?: Throttle.DutyCycle(g, m.runMs, m.stopMs).also { duty = it; it.start() }
                }
            }
        }

        fun ticks(): Long = pgid.takeIf { it > 0 }?.let(Throttle::ticksIn) ?: 0L

        private fun setNice(group: Int, level: Int) {
            if (!Throttle.setNice(group, level) && !priorityWarned) {
                priorityWarned = true
                log.add("! Android refused to change this daemon's priority; the CPU cap may not hold")
            }
        }

        private fun endDuty() { duty?.end(); duty = null }

        /** A stopped group queues SIGTERM until it continues, so every stop and restart resumes it first. */
        @Synchronized private fun release() { endDuty(); pgid.takeIf { it > 0 }?.let(Throttle::resume) }

        fun start() {
            thread = Thread(::loop, "sv-${spec.name}").apply { isDaemon = true; start() }
        }

        fun signalStop() {
            stopping = true
            release()
            if (!killGroup(SIGTERM)) process?.destroy()
            thread?.interrupt()
        }

        /** Stops the daemon's processes; the loop starts it again straight away. */
        fun restart() {
            restartRequested = true
            log.add("! restart requested")
            release()
            if (!killGroup(SIGTERM)) process?.destroy()
        }

        fun awaitStop(ms: Long) {
            thread?.join(ms)
            killGroup(SIGKILL)
            process?.takeIf { it.isAlive }?.destroyForcibly()
        }

        /** Signals the daemon's process group; false if there's no group to signal. */
        private fun killGroup(signal: Int): Boolean {
            val id = pgid.takeIf { it > 0 } ?: return false
            return try {
                Os.kill(-id, signal)
                true
            } catch (_: ErrnoException) {
                false
            }
        }

        private fun loop() {
            var backoff = MIN_BACKOFF_MS
            while (!stopping) {
                val t0 = SystemClock.elapsedRealtime()
                val rc = try {
                    runOnce()
                } catch (e: Exception) {
                    log.add("! ${e.message}")
                    -1
                }
                if (stopping) break
                if (restartRequested) {
                    restartRequested = false
                    backoff = MIN_BACKOFF_MS
                    continue
                }
                if (SystemClock.elapsedRealtime() - t0 > STABLE_MS) backoff = MIN_BACKOFF_MS
                restarts++
                state = State.BACKOFF
                log.add("! exited with $rc, restarting in ${backoff / 1000}s")
                try {
                    Thread.sleep(backoff)
                } catch (_: InterruptedException) {
                    break
                }
                backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
            state = State.STOPPED
        }

        private fun runOnce(): Int {
            val pb = ProcessBuilder(Setsid.prefix + spec.command).directory(spec.workdir ?: paths.home).redirectErrorStream(true)
            pb.environment().putAll(paths.env())
            pb.environment().putAll(spec.env)
            val p = pb.start()
            process = p
            // setsid either execs in place or (Android 11/12 toybox) forks; see Setsid.
            pgid = Setsid.groupOf(pidOf(p))
            if (stopping) signalStop()
            apply(mode)
            state = State.RUNNING
            p.outputStream.close()

            val file = File(paths.logs, "${spec.name}.log")
            var out = FileWriter(file, true)
            var written = file.length()
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    log.add(line)
                    if (written > MAX_LOG_BYTES) {
                        out.close()
                        file.renameTo(File(file.path + ".1"))
                        out = FileWriter(file)
                        written = 0
                    }
                    out.write(line)
                    out.write("\n")
                    out.flush()
                    written += line.length + 1
                }
            } finally {
                out.close()
            }
            val rc = p.waitFor()
            // Don't leave anything the daemon spawned running into the next attempt.
            release()
            killGroup(SIGKILL)
            pgid = 0
            return rc
        }
    }

    companion object {
        // Android has no Process.pid(); its Process.toString() is "Process[pid=123, ...]".
        private val PID = Regex("""pid=(\d+)""")

        private fun pidOf(p: Process) = PID.find(p.toString())?.groupValues?.get(1)?.toInt() ?: 0

        private const val MIN_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 60_000L
        private const val STABLE_MS = 60_000L
        private const val GRACE_MS = 3_000L
        private const val MAX_LOG_BYTES = 512 * 1024L
    }
}

/** Fixed-size in-memory tail of a daemon's output, for the UI. */
class LogRing(private val capacity: Int) {
    private val lines = ArrayDeque<String>(capacity)

    @Synchronized
    fun add(line: String) {
        if (lines.size == capacity) lines.removeFirst()
        lines.addLast(line)
    }

    @Synchronized
    fun tail(n: Int): List<String> = lines.takeLast(n)
}

# Device Quota Engine Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Give each Homedroid device a user-set CPU cap, schedule, and battery/thermal rules, enforced on the daemons it supervises, with a local API and dashboard card.

**Architecture:** A pure `QuotaCore` decides a mode (run, nice, duty-cycle, pause) from rules and readings. `QuotaGovernor` samples the phone every 5 s and tells `Supervisor` daemons to apply the mode through `Throttle` (nice by process group; SIGSTOP/SIGCONT duty cycle). `/api/quota` reads and writes the rules.

**Tech Stack:** Kotlin on the Android SDK only (no new libraries), JUnit 4.13.2, Node built-ins for dashboard tests.

**Spec:** `docs/superpowers/specs/2026-12-04-fleet-quota-design.md` (Phases 0, 3, 5). Next plan: `2026-12-04-fleet-control-plane.md`.

## Global Constraints
- Android app uses only the Android SDK and Kotlin stdlib; tests use only `junit:4.13.2` and `org.json`; Node tests use only Node built-ins.
- Pure logic goes in `*Core.kt` with zero Android imports, with JVM tests in `app/src/test/java/dev/homedroid/*CoreTest.kt`.
- `GET /api/modules` and `GET /api/overview` never do network I/O or run `proot`.
- Zero telemetry by default: nothing in this plan contacts an external service.
- Every new `/api/*` endpoint needs mock support in `tests/dashboard-mock/`, a test in `tests/dashboard-mock.test.cjs`, and a `node:vm` test in `tests/dashboard-redesign.test.cjs`. Preserve every `// ---- ...` marker in `dashboard.html`.
- New Android visible strings go in `values/strings.xml` and `values-pt-rBR/strings.xml` together. The web dashboard has no catalogue today (`docs/i18n.md`); web copy follows the existing literal-English pattern. This plan adds no Android screens.
- Defaults must not change behaviour for existing users: quota is **off** until enabled. Enabled defaults: cap 35, minBattery 20, onlyCharging false, maxTempC 45, no windows (always on).
- Report test scope honestly: JVM/Node tests do not prove Android runtime behaviour (priority, signals, Doze). No device is connected now, so device tasks are marked **[needs device]**.

## Review Focus
1. A SIGSTOPped group must be resumed before SIGTERM/shutdown, or graceful stop hangs until SIGKILL. (Task 4)
2. A window that crosses midnight (22:00–06:00), and a window ending at 24:00. (Task 3)
3. Unknown readings: battery `-1`, temperature `null`. Unknown must not pause the phone forever or crash. (Task 3)
4. Invalid input (`capPercent` 0, 101, `"abc"`, bad window) returns 400 and keeps the saved rules. (Task 6)
5. Flapping at a threshold, and a daemon that restarts while the mode is PAUSE/DUTY must start in the current mode. (Tasks 3, 4)

---

### Task 1: Baseline on the host
**Files:** Create `docs/superpowers/notes/phase0-baseline.md`
**Interfaces:** Produces: a recorded baseline of passing tests (later tasks compare against it).
- [ ] **Step 1:** `bash tools/setup-dev.sh` (downloads JDK and Android SDK; needs network access to Google/Gradle hosts; if the proxy blocks it, record the blocked host and stop).
- [ ] **Step 2:** `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin` — expect BUILD SUCCESSFUL.
- [ ] **Step 3:** `node --test tests/*.test.cjs` — expect `pass 164`, `fail 0`.
- [ ] **Step 4:** Write both outputs (counts, date, git SHA) to the note. Commit `docs: record phase 0 host baseline`.

### Task 2: Priority probe **[needs device]**
**Files:** Create `app/src/androidTest/java/dev/homedroid/PriorityProbeTest.kt`
**Interfaces:** Produces: a written answer to "can the app set nice on its child processes and SIGSTOP/SIGCONT their group?" in `docs/superpowers/notes/phase0-priority.md`. Tasks 4–5 depend on the answer.
- [ ] **Step 1:** Test `childProcessCanBeNiced`: start `/system/bin/sh -c "while :; do :; done"` via `ProcessBuilder`, take its pid (see `Supervisor.pidOf` regex), call `android.os.Process.setThreadPriority(pid, 19)`, assert no exception and `/proc/<pid>/stat` field 19 (nice) equals `19`.
- [ ] **Step 2:** Test `groupCanBeStoppedAndResumed`: start with `Setsid.prefix`, `Os.kill(-pgid, SIGSTOP)`, assert `/proc/<pid>/stat` state is `T`, then `SIGCONT`, assert state is not `T`.
- [ ] **Step 3:** Run `./gradlew connectedDebugAndroidTest` on a device. Record pass/fail, device model, Android version. If nice fails, Task 4 uses a `nice -n` command prefix at (re)start instead of live priority changes; note that in the file.
- [ ] **Step 4:** Commit `test: probe child priority and group stop`.

### Task 3: `QuotaCore`
**Files:** Create `app/src/main/java/dev/homedroid/QuotaCore.kt`; Test `app/src/test/java/dev/homedroid/QuotaCoreTest.kt`
**Interfaces:** Produces (all in `object QuotaCore`, zero Android imports):
- `data class Window(val days: Set<Int>, val startMin: Int, val endMin: Int)` — days ISO Monday=0..Sunday=6; minutes 0..1440.
- `data class Rules(val enabled: Boolean, val capPercent: Int, val minBattery: Int, val onlyCharging: Boolean, val maxTempC: Int, val windows: List<Window>)`; `Rules.DEFAULT` (enabled=false, others as in Global Constraints).
- `data class Input(val battery: Int, val charging: Boolean, val tempC: Double?, val thermalStatus: Int, val dayOfWeek: Int, val minuteOfDay: Int, val sharePercent: Double?)` — battery `-1` means unknown; `thermalStatus` is Android's `PowerManager` int (SEVERE = 3).
- `sealed class Mode`: `Run`, `Nice(level: Int)` (1..19), `Duty(runMs: Int, stopMs: Int)` (period 200 ms), `Pause`; each has `reason: String`.
- `data class State(val mode: Mode, val over: Int, val under: Int)`; `val INITIAL`.
- `fun step(rules: Rules, input: Input, prev: State): State`
- `fun parseRules(json: JSONObject): Result<Rules>` (strict validation, message names the bad field); `fun Rules.toJson(): JSONObject`.
- `fun parseStat(line: String): Pair<Int, Long>?` → (pgrp, utime+stime ticks) from a `/proc/<pid>/stat` line.
- `fun sharePercent(prevTicks: Long, nowTicks: Long, dtMs: Long, clockTicks: Long, cores: Int): Double`
- [ ] **Step 1: Write failing tests** (`QuotaCoreTest`), asserting:
  - `disabledRulesAlwaysRun`; `outsideWindowPauses`; `windowCrossingMidnightCoversBothSides` (22:00–06:00: 23:30 in, 05:59 in, 06:00 out, 12:00 out); `windowEndingAt1440IncludesLastMinute`; `emptyWindowsMeansAlways`.
  - `pausesBelowMinBatteryResumesAtMinPlus5`; `pausesWhenOnlyChargingAndUnplugged`; `pausesAtThermalSevereOrMaxTemp`, resumes at `maxTempC - 3` (no flapping: 10 alternating readings around the threshold change mode at most once).
  - `unknownBatteryAndTempAreIgnored` (battery -1, tempC null → not Pause); `unknownShareStaysNice`.
  - `capBelow100StartsNiceLevel19ForCap40OrLess` and level scales linearly to 1 at cap 99; `cap100IsRun`.
  - `escalatesToDutyAfter3OverCapTicks` (share > cap+5): `runMs/200 == cap/share` clamped 0.1..1, `runMs+stopMs == 200`; `returnsToNiceAfter6TicksUnderCapMinus10`.
  - `parseRules` rejects cap 0/101/"abc", minBattery 101, maxTempC 39/61, window with `start == end`, day 7, minutes outside 0..1440 (`start > end` is valid and means the window crosses midnight), bad `HH:MM`; accepts the defaults; round-trips through `toJson`.
  - `parseStatHandlesCommWithSpacesAndParens` (`1234 (my (odd) name) S 1 777 ...` → pgrp 777); returns null on a truncated line.
  - `sharePercent`: 1 core fully busy on 4 cores → 25.0; `nowTicks < prevTicks` → 0.0.
- [ ] **Step 2:** `./gradlew testDebugUnitTest --tests dev.homedroid.QuotaCoreTest` — expect compile FAIL.
- [ ] **Step 3:** Implement. `step` order: disabled → Run; schedule → Pause; battery/charging/thermal/temp gates (with hysteresis from `prev.mode is Pause`) → Pause; cap ≥ 100 → Run; else Nice, escalate/de-escalate via `over`/`under` counters.
- [ ] **Step 4:** Run the same command — expect PASS. Run `./gradlew testDebugUnitTest` — expect no regressions.
- [ ] **Step 5:** Commit `feat: quota decision core with tests`.

### Task 4: `Throttle` and `Supervisor` integration
**Files:** Create `app/src/main/java/dev/homedroid/Throttle.kt`; Modify `Supervisor.kt` (`Daemon`, `signalStop`, `runOnce`), `Services.kt` (`Spec`). No JVM test file: the decision logic is tested in `QuotaCore`; signals and priority need a device (step 5).
**Interfaces:** Consumes: `QuotaCore.Mode`. Produces:
- `enum class Throttle.Class { NONE, NICE, DUTY }`; `Spec` gains `val throttle: Throttle.Class = NICE`. Set `NONE` for `sshd`, `caddy`, `cloudflared`, `tailscaled` in `Services.enabled` so the control and serving path is never frozen **[call]**.
- `Supervisor.Daemon.apply(mode: QuotaCore.Mode)` and `val groupIds: List<Int>` (pids in this daemon's process group, from `/proc/*/stat` using `QuotaCore.parseStat`).
- `Supervisor.setMode(mode)` applies to every daemon by its `throttle` class.
- [ ] **Step 1:** Implement `Throttle.applyNice(pids, level)` (`Process.setThreadPriority` over each pid's `/proc/<pid>/task/*` tids; level 0 restores) and a per-daemon duty thread (`Os.kill(-pgid, SIGSTOP)`, sleep `stopMs`, `SIGCONT`, sleep `runMs`). Follow the Task 2 note if nice must be a start-time prefix instead.
- [ ] **Step 2:** In `Daemon`, remember the last mode. `runOnce` re-applies it right after `pgid` is set, so a restarted daemon starts in the current mode. `Pause` = SIGSTOP the group until the mode changes.
- [ ] **Step 3:** `signalStop` and `restart` send `SIGCONT` to the group **before** SIGTERM; `awaitStop` unchanged. Add a code comment: a stopped process queues SIGTERM until continued.
- [ ] **Step 4:** `./gradlew testDebugUnitTest compileDebugKotlin` — expect BUILD SUCCESSFUL.
- [ ] **Step 5:** **[needs device]** Start the server, set mode Pause by a debug call, confirm `/proc/<pid>/stat` state `T`, then stop the server and confirm the daemon exits within 3 s. Record in `phase0-priority.md`.
- [ ] **Step 6:** Commit `feat: apply quota modes to supervised daemons`.

### Task 5: `QuotaGovernor` and config
**Files:** Create `app/src/main/java/dev/homedroid/QuotaGovernor.kt`; Modify `Config.kt`, `ServerService.kt` (`onCreate`, `onDestroy`)
**Interfaces:** Consumes: `QuotaCore.step`, `Supervisor.setMode`, `Device`, `Config`. Produces:
- `Config.quotaRules: QuotaCore.Rules` (stored as JSON string pref `"quota"`; invalid stored JSON → `Rules.DEFAULT`).
- `class QuotaGovernor(ctx: Context, cfg: Config)`: `fun start(scheduler: ScheduledExecutorService)`, `fun stop()`, `fun rules(): Rules`, `fun setRules(r: Rules)` (persists, takes effect on next tick), `fun snapshot(): JSONObject` → `{"mode","reason","sharePercent","rules","samples":[{"t","share","mode"}]}` (ring of last 720 samples = 1 hour).
- [ ] **Step 1:** Tick every 5 s on the existing `scheduler`, wrapped in `runCatching` so one failure does not cancel the schedule (same pattern as `StatusWidget.refresh`). Share = ticks of all daemon group pids via `QuotaCore.sharePercent`.
- [ ] **Step 2:** When `ServerService.supervisor` is null, skip the tick. On `stop()`, call `Supervisor.setMode(Run)` so nothing stays frozen.
- [ ] **Step 3:** `./gradlew testDebugUnitTest compileDebugKotlin lintDebug` — expect BUILD SUCCESSFUL.
- [ ] **Step 4:** Commit `feat: quota governor`.

### Task 6: `/api/quota`
**Files:** Modify `Dashboard.kt` (`route`, new `quotaRoute`); Test `QuotaCoreTest` (validation already covered in Task 3)
**Interfaces:** Consumes: `QuotaGovernor`. Produces: `GET /api/quota` → `snapshot()`; `POST /api/quota` body = rules JSON → `200 {"ok":true}` or `400 {"error": "<field message>"}` with the saved rules unchanged. Requires the normal session (already enforced before `route`).
- [ ] **Step 1:** Add `seg.firstOrNull() == "quota" -> quotaRoute(r)` in `route`. `POST` uses `QuotaCore.parseRules`; on failure return `Response.error(400, message)`.
- [ ] **Step 2:** `./gradlew compileDebugKotlin` — expect BUILD SUCCESSFUL.
- [ ] **Step 3:** Commit `feat: quota API`.

### Task 7: Mock API, dashboard card, tests
**Files:** Modify `tests/dashboard-mock/server.cjs`, `tests/dashboard-mock/fixtures.cjs`, `tests/dashboard-mock.test.cjs`, `app/src/main/assets/dashboard.html`, `tests/dashboard-redesign.test.cjs`
**Interfaces:** Consumes: the `/api/quota` contract from Task 6.
- [ ] **Step 1 (failing tests):** In `dashboard-mock.test.cjs`: `quota GET returns mode, rules and samples`; `quota POST rejects capPercent 0, 101, "abc" with 400 and keeps the saved value`; `quota POST persists a valid change`; add `'quota'` to the route list on line 31.
- [ ] **Step 2:** Run `node --test tests/dashboard-mock.test.cjs` — expect FAIL.
- [ ] **Step 3:** Implement the mock route with the same validation messages as Task 3; a fixture with 12 samples.
- [ ] **Step 4:** Add a "CPU quota" card to the **Settings** section of `dashboard.html`: enable switch, cap slider 10–100, min battery, only-when-charging, max temperature, day/time windows, Save, live mode and share. Keep all `// ----` markers and the method boundaries sliced by existing tests.
- [ ] **Step 5:** In `dashboard-redesign.test.cjs` add `node:vm` tests: the card renders mode text for Run/Nice/Duty/Pause; Save posts the rules; a 400 shows the server message and keeps the form values.
- [ ] **Step 6:** `node --test tests/*.test.cjs` — expect `fail 0`.
- [ ] **Step 7:** Commit `feat: quota card and mock API`.

### Task 8: Docs and full verification
**Files:** Create `docs/guides/quota.md`; Modify `CHANGELOG.md`
- [ ] **Step 1:** Write the guide: what each rule does; that **nice yields to other work but does not cap an idle phone**, so the governor escalates to duty-cycle when measured share exceeds the cap; that Pause/Duty can add latency to hosted sites; that quota is off by default.
- [ ] **Step 2:** Add an "Unreleased" CHANGELOG entry.
- [ ] **Step 3:** Run `source tools/dev.sh && ./gradlew testDebugUnitTest compileDebugKotlin lintDebug` and `node --test tests/*.test.cjs`. Both must pass.
- [ ] **Step 4:** Commit `docs: quota guide and changelog`.
- [ ] **Step 5 [needs device]:** Run Tasks 2 and 4 step 5 on hardware and 1 hour of `GET /api/quota` samples at cap 35; save the samples file for the evaluation plan.

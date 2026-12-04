# Fleet Control Plane Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An opt-in Fleet module on each device and a free-tier cloud dashboard that shows 1 to N devices and sends them signed quota, restart and deploy commands; plus a simulator and evaluation tools for the paper.

**Architecture:** Each device polls `POST /api/v1/heartbeat` every 30 s (± jitter), signed with its `ClusterIdentity` key, and receives pending signed commands. The cloud stores the latest status per device (upsert) and hourly rollups. Commands are signed by the cloud and checked for age and replay on the device.

**Tech Stack:** Device: Kotlin, Android SDK only. Cloud: Next.js 16, React 19, TypeScript, Tailwind 4, Postgres, Vitest, deployed on Vercel. Simulator and eval tools: TypeScript and Python stdlib.

**Spec:** `docs/superpowers/specs/2026-12-04-fleet-quota-design.md` (Phases 4, 6). **Depends on:** `2026-12-04-device-quota-engine.md` (Tasks 3, 5, 6 done).

## Global Constraints
- Same Android rules as the quota plan (SDK only, pure `*Core.kt` + JVM tests, mock + `node:vm` tests for every new `/api/*`, no network I/O in `/api/modules` or `/api/overview`).
- Zero telemetry by default: Fleet is **off** until the owner enables it and enrolls with a one-time token. No hardware serials or account data in heartbeats; heartbeat fields are limited to `/api/status` fields (CPU, RAM, battery, temperature, charging, uptime, services up).
- Commands are limited to: `quota.set`, `service.restart`, `deploy.run`. Anything else is rejected.
- Free tier only. Free-tier limits are unverified; Task 1 verifies them before any other cloud work.
- Cloud code lives in `fleet/` with its own `package.json`; `node --test tests/*.test.cjs` at the repo root must stay unaffected.
- Any scale claim must be labelled simulated or real, as the spec requires.

## Review Focus
1. Replayed or stale command (same `id` twice, or older than 5 minutes) must not run twice. (Task 2)
2. A heartbeat signed by a revoked or unknown device key is rejected with 401 and stores nothing. (Task 4)
3. Cloud unreachable or slow: the device keeps hosting, backs off (30 s → 5 min), never blocks `/api/*` or the supervisor. (Task 3)
4. 1,000 devices polling on the same second boundary: jitter and server back-pressure keep the error rate at 0. (Task 6)
5. A command for a group the device is not in, or a command that targets a deploy id that does not exist, is ignored and reported, not run. (Tasks 2, 4)

---

### Task 1: Verify free-tier limits
**Files:** Create `docs/superpowers/notes/fleet-limits.md`
**Interfaces:** Produces: the chosen host and measured limits (function calls/month, DB size, connections, max duration). Later tasks use it.
- [ ] **Step 1:** Read Vercel and the chosen Postgres provider's current free-tier limits from their official pages. Record URL, date, numbers.
- [ ] **Step 2:** Compute: at 30 s polling, N devices make `N × 2880` calls/day. Write the largest N that fits. If it is below 100, record the fallback (longer interval, or Render web service) and update the spec's Scaling section.
- [ ] **Step 3:** Commit `docs: fleet free-tier limits`.

### Task 2: `FleetCore` (device, pure)
**Files:** Create `app/src/main/java/dev/homedroid/FleetCore.kt`; Test `app/src/test/java/dev/homedroid/FleetCoreTest.kt`
**Interfaces:** Produces (`object FleetCore`, zero Android imports):
- `fun canonicalHeartbeat(deviceId: String, timestampMs: Long, nonce: String, body: String): ByteArray` — the exact bytes both sides sign: `v1\n<deviceId>\n<timestampMs>\n<nonce>\n<sha256hex(body)>`.
- `fun sign(key: PrivateKey, bytes: ByteArray): String` (SHA256withECDSA, base64url) and `fun verify(pub: PublicKey, bytes: ByteArray, sig: String): Boolean`.
- `data class Command(val id: String, val kind: String, val args: JSONObject, val issuedMs: Long, val groups: Set<String>)`.
- `fun parseCommand(json: JSONObject, cloudKey: PublicKey, nowMs: Long, seen: Set<String>, myGroups: Set<String>): Result<Command>` — rejects: bad signature, `kind` not in the three allowed, `issuedMs` older than 5 min or more than 1 min in the future, `id` in `seen`, group mismatch.
- [ ] **Step 1: Write failing tests:** `canonicalHeartbeatIsStable` (fixed vector); `signVerifyRoundTrip`; `tamperedBodyFails`; `unknownKindRejected`; `staleCommandRejected`; `futureCommandRejected`; `replayedIdRejected`; `foreignGroupRejected`; `validCommandAccepted`.
- [ ] **Step 2:** `./gradlew testDebugUnitTest --tests dev.homedroid.FleetCoreTest` — expect FAIL.
- [ ] **Step 3:** Implement with `java.security` only.
- [ ] **Step 4:** Same command — expect PASS.
- [ ] **Step 5:** Commit `feat: fleet signing and command validation`.

### Task 3: `Fleet` client, config, `/api/fleet`
**Files:** Create `app/src/main/java/dev/homedroid/Fleet.kt`; Modify `Config.kt` (`fleetEnabled`, `fleetUrl`, `fleetDeviceId`, `fleetGroups`, `fleetCloudKey`; the enrollment token is a secret via `SecretStore`), `ServerService.kt`, `Dashboard.kt`; Tests: mock + dashboard tests as in the quota plan Task 7.
**Interfaces:** Consumes: `FleetCore`, `QuotaGovernor.setRules`, `ClusterIdentity`, `Deploys`/`ServerService.deploy`. Produces: `GET /api/fleet` → `{"enabled","url","deviceId","lastOk","lastError","groups"}`; `POST /api/fleet` `{enabled, url, enrollToken?, groups}`; `POST /api/fleet/enroll`.
- [ ] **Step 1:** `Fleet.start(scheduler)`: only when `fleetEnabled`. Each cycle: build heartbeat from the same fields as `/api/status`, sign, `POST` over HTTPS (`HttpURLConnection`, 10 s timeouts, https URLs only), apply returned commands through `FleetCore.parseCommand`, report results in the next heartbeat. Next delay = `interval ± 20% jitter`; on error back off 30 s → 5 min; reset on success; honour a `retryAfterSec` in the response.
- [ ] **Step 2:** `quota.set` → `QuotaCore.parseRules` then `QuotaGovernor.setRules`; `service.restart` → the existing restart path for a named service; `deploy.run` → only for an existing deployment id.
- [ ] **Step 3:** Mock + dashboard "Fleet" card (enable, URL, enroll, status, last error); tests: `fleet POST rejects http:// URLs with 400`; `enroll stores device id, never returns the token`; `GET fleet never contains the token or private key`.
- [ ] **Step 4:** `./gradlew testDebugUnitTest compileDebugKotlin lintDebug` and `node --test tests/*.test.cjs` — both pass.
- [ ] **Step 5:** Commit `feat: opt-in fleet client`.

### Task 4: Cloud API (`fleet/`)
**Files:** Create `fleet/package.json`, `fleet/src/lib/verify.ts`, `fleet/src/lib/db.ts`, `fleet/migrations/001_init.sql`, `fleet/src/app/api/v1/{enroll,heartbeat,commands}/route.ts`; Tests `fleet/test/*.test.ts`
**Interfaces:** Produces: `POST /api/v1/enroll {token, publicKey, name}` → `{deviceId, cloudKey}`; `POST /api/v1/heartbeat` (headers `X-Device`, `X-Ts`, `X-Nonce`, `X-Sig`) → `{commands: Command[], retryAfterSec?}`; `POST /api/v1/commands` (admin session) `{target: {device|group|all}, kind, args}`. Tables: `devices(id, name, public_key, groups text[], revoked_at)`, `latest(device_id pk, status jsonb, seen_at)`, `rollups(device_id, hour, avg_cpu, avg_temp, avg_battery, uptime_frac)`, `commands(id, target, signed jsonb, created_at)`, `results(command_id, device_id, ok, message)`.
- [ ] **Step 1: Write failing tests (Vitest):** `heartbeatWithBadSignatureIs401AndStoresNothing`; `revokedDeviceIs401`; `timestampOlderThan2MinIs401`; `nonceReuseIs401`; `heartbeatUpsertsLatestRow`; `commandForGroupReachesOnlyMembers`; `commandsEndpointRequiresAdminSession`; `serverAsksSlowdownOverLoadThreshold` (`retryAfterSec` set).
- [ ] **Step 2:** `cd fleet && npm test` — expect FAIL.
- [ ] **Step 3:** Implement. Signature check uses `node:crypto` against the byte layout in Task 2. Rollups updated by a scheduled function once per hour from `latest`, not per heartbeat.
- [ ] **Step 4:** `npm test` — expect PASS. Commit `feat: fleet cloud API`.

### Task 5: Cloud dashboard UI
**Files:** Create `fleet/src/app/page.tsx`, `fleet/src/app/devices/[id]/page.tsx`, `fleet/src/components/*`
**Interfaces:** Consumes: Task 4 API.
- [ ] **Step 1:** Device list (name, group, online if `seen_at` < 90 s, CPU, battery, temperature, mode), device page with 24 h rollup chart and a quota editor that issues `quota.set`, group and "all devices" actions, a revoke button.
- [ ] **Step 2:** Admin login with a single password from an environment variable, compared in constant time, with the same lockout idea as `AuthSecurity`.
- [ ] **Step 3:** `npm run build` — expect success; render tests for the list (empty, 1 device, 500 devices paginated at 50) pass.
- [ ] **Step 4:** Commit `feat: fleet dashboard`.

### Task 6: Fleet simulator
**Files:** Create `fleet/sim/simulate.ts`, `fleet/sim/README.md`
**Interfaces:** Produces: `npx tsx fleet/sim/simulate.ts --devices N --minutes M --url U` → CSV `t,devices,ok,errors,p50_ms,p95_ms,p99_ms,cmd_delay_ms`.
- [ ] **Step 1:** Each simulated device has its own key, enrolls once, then polls with jitter and applies the back-off rules from Task 3.
- [ ] **Step 2:** Test with a local server (`npm run dev`) at N = 10 and 100 for 2 minutes: errors 0.
- [ ] **Step 3:** Document that results are **simulated**; commit `feat: fleet simulator`.

### Task 7: Evaluation harness **[needs device for RQ1–RQ4]**
**Files:** Create `tools/eval/compliance.py`, `tools/eval/latency.py`, `tools/eval/energy.py`, `tools/eval/README.md` (Python stdlib only)
**Interfaces:** Consumes: `GET /api/quota` samples (quota plan), `tools/measure_battery`. Produces CSVs per RQ in `docs/eval/<date>/`.
- [ ] **Step 1:** `compliance.py` pulls `samples` hourly, computes mean and worst-case |share − cap| per mode (RQ1). `latency.py` requests a hosted URL every second, writes p50/p95 per mode and cap (RQ2). `energy.py` logs battery % and temperature each minute (RQ3). Uptime from the fleet `rollups` (RQ4).
- [ ] **Step 2:** Unit-test the computations with fixture CSVs (`python3 -m unittest`).
- [ ] **Step 3:** Run each mode (none, nice, duty) at 30% and 40% for 1 hour on a device. Record device model and Android version in each output.
- [ ] **Step 4:** Commit `feat: evaluation harness`.

### Task 8: Paper skeleton
**Files:** Create `paper/main.tex` (IEEEtran), `paper/refs.bib`
- [ ] **Step 1:** Sections: Introduction, Related Work (CROWDio, BOINC, Junkyard Computing, SoC Cluster and others — **verify each citation from the source before use**), Design, Implementation, Evaluation (RQ1–RQ5), Limits, Conclusion. Results stay as `TODO` markers until data exists.
- [ ] **Step 2:** `pdflatex` compiles (if installed). Commit `docs: paper skeleton`.

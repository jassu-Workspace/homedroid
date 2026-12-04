# Fleet quota and hosting: design

Status: draft for approval. Date: 2026-12-04. Owner: Jaswanth Dangeti.
Items marked **[call]** are the assistant's choices, not yet agreed. Everything else was said by the owner.

## Intent
Run the owner's own sites (portfolio, projects) and LLM gateways (software, not models) on spare Android
devices: 3 phones and 1 tablet. Manage them from one cloud dashboard. Give each device a resource cap and
rules. Write up the measured behaviour as a short research paper.

## Goals
1. Host the owner's sites and gateways on Homedroid with no downtime the owner notices.
2. A per-device cap (target 30-40% CPU), a schedule, and battery/thermal rules, enforced on unrooted Android.
3. One cloud dashboard (free tier) that shows every device and changes its quota.
4. Measured results on real devices over a long real deployment (30 days or more).
5. Optional: run an agent orchestrator (opencode / Gemini CLI) on a device, for testing only.

## Non-goals
- Running other people's code. No tenants, billing or metering (dropped: owner's goal is own hosting + paper).
- LLM inference as the main workload. The gateway forwards to cloud providers.
- Rooted-phone features, Play Store distribution, a claim of "20+ devices".

## Anti-goals (failure even if it "works")
- A device that overheats, swells, or is drained to zero.
- A cloud token that lets one breach control every phone.
- Breaking `AGENTS.md` rules (zero telemetry by default, non-blocking status endpoints, no third-party Android libraries).

## Constraints
- Android 10+, unrooted, `proot` Alpine, `Supervisor` runs daemons in their own process groups.
- Free-tier hosting only for the control plane.
- Every new endpoint needs mock-API and dashboard tests; every visible string needs EN and PT-BR.
- Opt-in only for any cloud link.

## Approaches considered
1. **Cap enforcement.** (a) Lower priority with nice. (b) Duty-cycle the process group with SIGSTOP/SIGCONT.
   (c) cgroups: needs root, rejected.
   **[call]** (a) for web services, (b) only for background daemons. (b) freezes requests and hurts latency.
2. **Cloud-to-device link.** (a) Cloud calls each phone through a tunnel with a full-control token.
   (b) Each phone polls the cloud over HTTPS and receives a short list of signed commands.
   **[call]** (b). Blast radius is limited to quota, restart and deploy.
3. **Control plane.** (a) Vercel + free Postgres. (b) Render web service (sleeps when idle on free tier; unchecked).
   **[call]** (a), matching the owner's Next.js stack. Phones poll every 30 s, so nothing must stay awake.

## Design
```
Device (Homedroid APK)                          Cloud (Vercel + Postgres)
 QuotaCore (pure) -> Supervisor applies          POST /api/heartbeat  <- device (signed, every 30 s)
 Fleet module (opt-in, off by default) -------->   returns pending signed commands
 /api/quota (local)                              Dashboard UI: devices, stats, quota editor
```
- `QuotaCore.kt`: pure function. Input: cap, battery %, charging, temperature, thermal status, time window,
  current mode. Output: RUN, NICE(level), PAUSE. No Android imports. JVM tests.
- `Supervisor` applies the mode to each daemon's process group. Which daemons get which mode is a setting.
- Device identity: reuse `ClusterIdentity` key to sign heartbeats. The cloud stores the public key.
- Commands: quota change, restart service, deploy. Nothing else. Each is signed by the cloud and rejected
  if stale or replayed.
- Heartbeat contents: the existing `/api/status` fields (CPU, RAM, battery, temperature, charging, uptime,
  services up). No hardware serials. **[call]**

## Phases
0. Ground truth: Gradle tests pass, idle baseline on each device, test `Os.setpriority` on proot children.
1. Host sites: portfolio + gateway via Caddy/deploys, Cloudflare Tunnel, custom domain, replicate on 2 devices.
2. Optional agent pilot in Alpine (check Google terms first).
3. Quota engine (`QuotaCore`, `Supervisor`, `/api/quota`, dashboard card, i18n, mocks, tests).
4. Fleet module + Vercel dashboard.
5. Scheduling and UX.
6. Evaluation and paper.

## Evaluation (paper)
Research questions:
- RQ1 Cap compliance: achieved CPU share vs the cap (mean and worst-case error).
- RQ2 Latency: p50/p95 of hosted requests under (none, nice, duty-cycle) at 30% and 40%.
- RQ3 Energy: battery drain and temperature per hour, per mode.
- RQ4 Availability: uptime over 30+ days under Doze, process killing and user interruption.
Limits stated in the paper: 4 devices, one owner, one network, hosting workloads only.
Positioning: a long real deployment with user-governed quotas, not a large-scale study.

## Risks
| Risk | Response |
|---|---|
| Android kills daemons | Measure in Phase 0/1; apply README battery and process-limit settings |
| Cannot set priority on proot children | Test early; fall back to duty-cycle |
| Overheating | Thermal threshold pauses work; run on charger with charge limit |
| Stolen cloud credentials | Narrow signed commands, per-device keys |
| CPU accounting of child processes may be incomplete (`Metrics` reads only visible processes) | Verify against `/proc` per process group in Phase 0 |
| Google account terms for the agent pilot | Read terms; prefer API keys |

## Left to the builder
File names beyond those above, the exact nice levels, heartbeat JSON schema, database schema, the dashboard's
visual design, and the test harness details.

## Open questions for the owner
- Which models and Android versions are the 3 phones and the tablet?
- Target paper venue (workshop, short paper, or arXiv first)?

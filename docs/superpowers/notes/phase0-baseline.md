# Phase 0 host baseline (2026-12-04, git 2af9d22)

- `node --test tests/*.test.cjs`: **164 pass, 0 fail**.
- `bash tools/setup-dev.sh`: **failed** in this sandbox. `curl` got HTTP 403 from the agent proxy for
  `api.adoptium.net`; `dl.google.com` (Android SDK) is also unreachable (no response through the proxy).
  `services.gradle.org`, `repo.maven.apache.org`, `repo1.maven.org` and `plugins.gradle.org` are reachable.
- Result: the full Android build (`./gradlew testDebugUnitTest compileDebugKotlin lintDebug`) **cannot run here**.
  System JDK is OpenJDK 21.0.13.1.
- Consequence for the quota plan: pure `*Core.kt` logic is tested with a scratch Kotlin/JUnit project that
  compiles the repo's files directly. Android-coupled code (`Supervisor`, `Throttle`, `QuotaGovernor`,
  `Dashboard`) is **not compiled or run** here and needs `tools/setup-dev.sh` on an unrestricted machine,
  or CI (`.github/workflows/build.yml`), before it is trusted.

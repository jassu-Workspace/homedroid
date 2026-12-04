# Phase 0 priority probe

Status: **written, not run** (no device connected; 2026-12-04).

`CameraHardwareTest.testQuotaPrimitives` (in `app/src/androidTest/java/dev/homedroid/CameraHardwareTest.kt`)
starts a busy loop through `Setsid.prefix`, then checks on the device that:
1. `android.os.Process.setThreadPriority(tid, 19)` on each thread of the daemon's group leaves `nice == 19`
   (`/proc/<pid>/stat`, field 19).
   Then `setThreadPriority(tid, 0)` gives `nice == 0` again (the quota must be able to undo itself).
2. `Os.kill(-group, SIGSTOP)` shows state `T`, and `SIGCONT` clears it.

Run on a device (debug build, USB debugging on):

```bash
./gradlew connectedDebugAndroidTest -PcameraTest=true
```

The output must end with `OK (1 camera hardware test)`. Record here: device model, Android version, pass/fail.
If check 1 fails, `Throttle` must apply nice as a `nice -n` command prefix at (re)start instead of live changes.

| Device | Android | Nice | Stop/Resume | Date |
|---|---|---|---|---|
| (none yet) | | | | |

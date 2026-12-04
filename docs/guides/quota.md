# CPU quota

Limits how much CPU the apps on one phone use, and pauses them when the phone should rest.
It is **off by default**. Turn it on in the dashboard under **Settings → CPU quota**.

## The rules

| Rule | What it does |
|---|---|
| CPU cap (10–100 %) | The share of all CPU cores the apps may use. 100 means no cap. |
| Pause below battery | Pauses apps under this battery level. Ignored while charging. Resumes 5 points higher. |
| Pause above temperature | Pauses apps above this battery temperature (40–60 °C). Resumes 3 °C lower. |
| Only while charging | Pauses apps while the phone is unplugged. |
| Schedule | One window per line, like `Mon-Fri 22:00-06:00` or `Sat,Sun 00:00-24:00`. Outside every window the phone pauses. Empty means all day. A window that ends before it starts runs past midnight into the next day. |

The phone also pauses its apps when Android reports a severe thermal state, whatever the rules say.

## How the cap is held

1. **Lower priority first.** Every thread of an app gets a lower priority (nice). This makes apps
   yield to other work, but it does **not** cap an idle phone: a niced app can still use every core.
2. **Brief pauses if it still goes over.** If the apps use more than the cap plus 5 points for three
   readings in a row (15 seconds), Homedroid stops and resumes them 5 times a second, with the
   running time adjusted until the use matches the cap. After six readings well under the cap
   (30 seconds), it goes back to a lower priority only.

Pausing can add up to about 200 ms of delay to what an app answers.

## What is never limited

SSH, the web server (Caddy), Cloudflare Tunnel and Tailscale are never slowed or paused, so you can
always reach the phone. Deployments get a lower priority but are not paused by the cap. A **pause**
(schedule, battery, temperature) stops every app and deployment until the phone may work again.

## Known limits

- Tested with unit tests on a computer only. Whether Android lets Homedroid change priority on
  your phone is checked by `CameraHardwareTest.testQuotaPrimitives` on a device
  (`docs/superpowers/notes/phase0-priority.md`). If Android refuses, the app's log says so and the cap may not hold.
- The reading ignores CPU used by programs that exited between two readings, so it can read low.
- The temperature is the battery's. Phones without a battery temperature reading skip that rule.
- A phone that is paused or killed by Android's battery settings is outside this feature's control.

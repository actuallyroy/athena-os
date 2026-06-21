# Self-Pause "Canary" Suite — spec

**Worker:** ECHO · **Date:** 2026-06-20 · **Origin:** MUSE ideas-round-1 #6 · **Scope:** §3.4 keep-resumed
**Companion to:** `docs/research/risk-lifecycle.md`, `docs/LAYER1_OS_PLAN.md`

---

## 0. Purpose & honest framing

The self-pause tail (apps that idle their render loop / drop audio when they lose
window-focus or top-resumed status) is the **one residual risk in `risk-lifecycle.md` that
cannot be settled on paper** — it is per-app, empirical, and behavioral. This suite turns the
scary 3–6 week Phase-2 fight into a **measured feedback loop**: a curated set of focus/audio-
sensitive apps + automated `dumpsys` and frame-timestamp assertions that auto-report *which*
apps freeze off-screen and *which callback* killed them.

**Critical scope caveat up front:** the stock emulator (`emulator-5556`, Android 15 / API 35,
single physical display id 0, `config_perDisplayFocusEnabled` not set) lets us measure
**baseline self-pause behavior and build the harness/assertions now**, but it **cannot prove
the fix** — the fix *is* the patched-AOSP keep-resumed behavior. So the suite has two clearly
separated tiers: **Tier A (observe now, stock)** and **Tier B (needs patched build)**. Don't
let a green Tier-A run read as "Risk #3 retired" — it only sizes the problem.

---

## 1. The canary app matrix

Three behavioral archetypes, each chosen to exercise a *different* self-pause trigger. Prefer
**non-DRM** content throughout so `FLAG_SECURE` black-frames (Risk #2) don't confound the signal.

| # | Archetype | Canary (stock-emulator option) | Self-pause trigger it probes | Frame signal |
|---|---|---|---|---|
| C1 | **Video player** | Local **non-DRM** MP4 in a tiny custom test player (or ExoPlayer demo); *not* YouTube (DRM + login) | `onStop`/`onPause` resource release; **audio-focus loss** | decoded-frame PTS advancing; on-screen seekbar/clock |
| C2 | **Game / render loop** | Open-source GL/Vulkan sample (e.g. a spinning-cube or a libGDX demo APK) | **`onWindowFocusChanged(false)`** → render loop idle (the single most dangerous callback per `risk-lifecycle.md` §3) | Choreographer vsync cadence; animated frame counter |
| C3 | **WebRTC / voice** | WebRTC loopback test app, or a `getUserMedia` page in Chrome/WebView | audio-focus + camera/mic pause on background; network keepalive | RTP/stat ticks; mic level meter in captured frames |

**Build a tiny instrumented "ground-truth" test app** (debuggable) that logs every lifecycle &
focus callback with timestamps — this is the cleanest signal and avoids guessing at closed-source
app internals. The three archetypes above can each be a thin wrapper around it.

---

## 2. What we observe — the assertion layer

Three independent evidence streams; an app is declared **FROZEN** if any of them stalls while the
activity is off-screen, **ALIVE** if all keep advancing.

### 2.1 Lifecycle / focus state — `dumpsys`
- `adb shell dumpsys activity activities` → parse the canary `ActivityRecord`: assert
  `state=RESUMED` (not `PAUSED`/`STOPPED`); track `visible=`, `idle=`.
- `adb shell dumpsys activity activities | grep mResumedActivity` per display.
- Lifecycle/focus callbacks from the ground-truth app via `adb logcat -s AthenaCanary:*` —
  records exact `onPause/onStop/onWindowFocusChanged/onTopResumedActivityChanged(false)` events
  and their wall-clock, so we attribute a freeze to a **specific callback**.

### 2.2 Audio — `dumpsys`
- `adb shell dumpsys audio` → audio-focus stack: assert canary still holds/has focus.
- `adb shell dumpsys media.audio_flinger` → active output tracks; a player going silent shows here.

### 2.3 Frame liveness — timestamps (the decisive signal)
- **Stock, on-screen baseline:** `adb shell dumpsys SurfaceFlinger --latency <LayerName>` gives
  per-frame present timestamps; assert the delta keeps advancing. `dumpsys gfxinfo <pkg> framestats`
  is the per-app fallback.
- **Off-screen / virtual-display target:** the canonical signal is **ImageReader frame PTS**
  (`LAYER1_OS_PLAN.md` §3.5) — but that requires the Phase-1 signed test app to own the virtual
  display. On stock without that app, use SurfaceFlinger layer latency for the secondary display +
  the ground-truth app's own Choreographer-tick log as a proxy.
- **Pass metric:** frame/PTS timestamps advance monotonically for **≥60 s** while off-screen
  (matches `risk-lifecycle.md` §4 success metric). A monotonic on-screen clock in captured frames
  is the clean human-readable proof.

### 2.4 Process state (secondary)
- `adb shell dumpsys activity oom <pkg>` / `cat /proc/<pid>/oom_score_adj` — confirm the process
  isn't being throttled/backgrounded by Doze/proc-state even when the activity claims RESUMED.

---

## 3. Tier A — what is observable on stock `emulator-5556` NOW

Confirmed environment: Android 15 (API 35), one display (id 0), `perDisplayFocus` not enabled,
YouTube/Chrome/WebView present. On stock we **cannot** create a trusted virtual display from an
unsigned app, but we have two usable "off-screen" approximations:

1. **Secondary simulated display** via `settings put global overlay_display_devices "1280x720/213"`
   (developer "simulate secondary displays") → launch a canary onto it with
   `am start --display <id> -n <pkg>/<activity>`, then **render the physical display elsewhere**
   (home button / launch another app on display 0) so the canary loses top-focus.
2. **Background/focus-loss baseline:** launch canary on display 0, then `input keyevent HOME` or
   start a second activity → observe `onPause`/`onStop`/focus-loss + frame stall.

**Tier A deliverables (buildable today):**
- The full harness: app installer, `am start --display`, the `dumpsys`/logcat/SurfaceFlinger
  pollers, the frame-timestamp parser, and the FROZEN/ALIVE verdict reporter (CSV + one-line summary).
- A **baseline report**: for each of C1/C2/C3, *does it freeze when off-screen/unfocused on stock,
  and which callback fired first?* This is the "size the problem" output MUSE asked for — it tells
  us how big the self-pause tail is **before** we pay for framework patches.
- Note: on stock, secondary-display activities will largely PAUSE/STOP by default (single-focus,
  no multi-resume) — that's the *expected* baseline, and seeing it confirms the harness detects
  freezes correctly (negative control).

**What Tier A canNOT show:** that the app *stays* alive off-screen. Stock has no keep-resumed,
no `OWN_FOCUS` per-display focus, no Athena display tag. A green "alive" result is not achievable
on stock and must not be claimed.

---

## 4. Tier B — what needs the patched AOSP build

Everything that proves the *fix* (the right column of `risk-lifecycle.md` §3):

- **Trusted virtual display** (`VIRTUAL_DISPLAY_FLAG_TRUSTED | OWN_FOCUS | OWN_CONTENT_ONLY`)
  created by the Phase-1 signed app → real off-screen target with **ImageReader frame capture**
  as the gold-standard frame signal.
- **Keep-resumed patches** (display tag → force `shouldBeVisible()` + `makeActiveIfNeeded()`=RESUMED,
  suppress pause/stop-on-focus-loss, independent display power) → the suite re-runs and the
  **success criterion flips to ALIVE**: activity RESUMED + PTS advancing ≥60 s with screen off.
- **`OWN_FOCUS` mitigation test (the key unknown):** re-run C2 (the focus-sensitive game) with and
  without per-display `OWN_FOCUS`; the suite reports whether `onWindowFocusChanged(true)` is
  delivered on the Athena display and whether that alone keeps the render loop alive. This is the
  single most important empirical result in the whole keep-resumed fight.
- **Audio-focus shim test:** verify C1/C3 keep audio when backgrounded; if not, validate the
  per-workspace audio-focus shim.
- **`shouldSleepActivities()`/keyguard cascade test:** physical screen off must not stop Athena-
  display canaries.

**The suite is written once, runs in both tiers** — same assertions, the verdict semantics invert
between baseline (expect FROZEN) and patched (expect ALIVE). Reuse is the point: the harness built
on stock today is exactly what validates the patch later.

---

## 5. Output format

Per run, emit a machine-readable verdict table so results auto-aggregate across builds:

```
canary, build, display, state(dumpsys), audio_focus, frames_advancing, first_pause_callback, verdict
C1-video, stock,    secondary, STOPPED,  lost, no,  onStop,                 FROZEN(baseline-expected)
C2-game,  stock,    secondary, PAUSED,   n/a,  no,  onWindowFocusChanged,   FROZEN(baseline-expected)
C2-game,  patched,  athena-vd, RESUMED,  n/a,  yes, none,                   ALIVE
...
```
Plus a one-line rollup: `N/M canaries ALIVE off-screen; tail = [list of still-freezing apps]`.

---

## 6. Recommendation / sequencing

1. **Now (Tier A):** build the harness + ground-truth app + assertions against `emulator-5556`;
   produce the baseline freeze report. Cost: ~M, no framework work. This is pure de-risking.
2. **Phase 1:** swap the off-screen target to a real trusted virtual display + ImageReader once the
   signed test app exists.
3. **Phase 2:** apply keep-resumed patches; re-run; the **`OWN_FOCUS`-keeps-C2-alive** result is the
   decision gate from `risk-lifecycle.md` §4 — if it passes, Risk #3 is retired; if a fat tail still
   freezes, scope parallelism to a vetted allow-list rather than "ANY app."

The harness pays for itself the moment it catches the first regression in a patched build.
</content>

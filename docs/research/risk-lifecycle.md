# RISK #3 — Keeping off-screen apps RESUMED and rendering

**Worker:** ECHO · **Date:** 2026-06-20 · **Scope:** §3.4 / Risk #3 of `LAYER1_OS_PLAN.md`
**Verdict:** **Tractable by patching the framework** (medium-to-hard). Not a deep blocker.
**Confidence:** High on the framework mechanics; Medium on per-app self-pause behavior (app-by-app empirical risk).

---

## 1. How Android gates lifecycle on visibility/focus (default behavior)

The lifecycle state of an activity is **derived state**, not something the app controls. The
WindowManager/ActivityTaskManager (WM/ATM) subsystem in `system_server` computes, for every
`ActivityRecord`, two things and then drives the client lifecycle to match:

1. **Visibility** — `ActivityRecord.shouldBeVisible()` → the activity is visible only if its
   task/stack is visible, nothing opaque fully occludes it, the display is ON, and the container
   chain (`Task` → `TaskDisplayArea` → `DisplayContent`) reports itself visible.
2. **Lifecycle state** — computed in `ActivityRecord.makeActiveIfNeeded()` /
   `setVisibility()` and applied through the **transaction-based lifecycle**
   (`ClientLifecycleManager` + `ActivityLifecycleItem`: `ResumeActivityItem`, `PauseActivityItem`,
   `StopActivityItem`). `RootWindowContainer.ensureActivitiesVisible()` is the central pass that
   walks all displays and reconciles every activity's desired vs. actual state.

Default consequences for an off-screen / non-focused app:

- **Non-focused display, multi-resume OFF:** Only the single globally-focused activity is RESUMED.
  Everything else (including the top activity of every other display) is driven to **PAUSED**.
  A truly invisible activity is driven further to **STOPPED** (`onStop`). The app keeps its
  process and memory but is told it is not visible.
- **What stops it from *rendering*:** Even if the process is alive, the **SurfaceFlinger
  surfaces** for a not-visible activity are hidden (`WindowState`/`SurfaceControl` visibility set
  false), and the activity stops receiving `Choreographer` vsync callbacks for its window. So the
  app's own render loop idles — there is nothing on a surface to composite. A `SurfaceView`/
  `TextureView`/`MediaCodec` pipeline whose output surface is hidden will typically stall or the
  app voluntarily stops feeding it on `onStop`.
- **Display OFF gate:** If the *physical* display is off, `DisplayContent` reports the whole
  display non-visible and nothing on it is resumed — this is a separate, additional gate beyond
  focus, and it's the one most likely to bite an off-screen-while-screen-locked scenario.

Net: by default, an activity on a non-focused/virtual display gets **PAUSED → STOPPED** and its
surfaces hidden. That is exactly the freeze §3.4 anticipates.

---

## 2. The existing multi-resume / per-display-focus machinery

Android already relaxed the "one resumed activity" rule — Athena should build on this, not invent it.

**a) `config_perDisplayFocusEnabled`** (`com.android.internal.R.bool.config_perDisplayFocusEnabled`)
- Read into `WindowManagerService.mPerDisplayFocusEnabled`.
- When `true`, each display maintains its **own focused window**, so input/IME and focus are
  tracked per-display rather than one global focus. This is the flag automotive/multi-display
  builds flip. (Source: AOSP *Multi-resume* / *Display support* docs.)

**b) Multi-resume / top-resumed activity (Android 10 / API 29+)**
- Multiple activities can be **RESUMED simultaneously** — one per visible display/area.
- A new distinguished state, **"top-resumed"**, marks the single activity that owns the
  top/primary focus. Apps observe it via `Activity.onTopResumedActivityChanged(boolean)`
  (the `@hide` plumbing is `TopResumedActivityChangeItem`). Non-top displays can still hold a
  RESUMED activity — they just aren't *top*-resumed.
- Per-display resumed selection lives in **`RootWindowContainer`** (e.g.
  `resumeFocusedTasksTopActivities()` iterates displays/root tasks and resumes each one's top
  activity) and in **`ActivityRecord.makeActiveIfNeeded()`**, which decides RESUMED vs PAUSED vs
  STARTED for each record.

**c) How visibility + resumed state are actually decided (call chain)**
- `RootWindowContainer.ensureActivitiesVisible()` → per `DisplayContent` →
  `TaskDisplayArea`/`Task.updateActivityVisibilities()` → `ActivityRecord.setVisibility()` /
  `shouldBeVisible()` set the **visible** bit and surface visibility.
- `RootWindowContainer.resumeFocusedTasksTopActivities()` → `Task.resumeTopActivityUncheckedLocked()`
  → `ActivityRecord.makeActiveIfNeeded()` set the **lifecycle** bit and enqueue the
  `Resume/Pause/Stop` transaction items via `ClientLifecycleManager`.
- `DisplayContent` carries display-level gates (display ON/OFF, `isSleeping`, keyguard).

So the three classes the plan names (`RootWindowContainer`, `DisplayContent`, `ActivityRecord`)
are exactly correct, with `Task`/`TaskDisplayArea` as the intermediate containers.

---

## 3. What an AOSP fork must change to force Athena-display activities visible + RESUMED

The goal: for any activity whose `DisplayContent` is an **Athena-tagged virtual display**, force
`shouldBeVisible()==true` and lifecycle `==RESUMED`, **decoupled from physical screen focus/power**,
while leaving all other displays vanilla.

### Concrete touch points

1. **Tag Athena displays.** Add a boolean (e.g. `mAthenaAlwaysResumed`) to `DisplayContent`,
   set when `DisplayManagerService`/`LogicalDisplay` creates a display with the Athena
   virtual-display flags (build on `VIRTUAL_DISPLAY_FLAG_TRUSTED` + `OWN_FOCUS` +
   `OWN_CONTENT_ONLY` from §3.2). Gate **every** patch below on this flag so vanilla displays are
   untouched (keeps merges surgical per §2).

2. **Force visibility** — `ActivityRecord.shouldBeVisible()` and the display-visibility check it
   depends on: if the activity's display is Athena-tagged, treat the display as visible even when
   the physical screen is off / not focused / keyguard up. Equivalent: make
   `DisplayContent.isVisibleRequested()` / sleep check return "awake & visible" for Athena displays.

3. **Force RESUMED** — `ActivityRecord.makeActiveIfNeeded()` and
   `RootWindowContainer.resumeFocusedTasksTopActivities()`: for Athena displays, always select and
   resume the task's top activity; never emit a `PauseActivityItem`/`StopActivityItem` for an
   Athena-display activity due to focus loss. Top-resumed must stay **single-instance** — Athena
   activities are RESUMED-but-not-top-resumed, so do **not** broadcast `onTopResumedActivityChanged(true)`
   to them; the physical display keeps top-resumed.

4. **Keep `config_perDisplayFocusEnabled = true`** (or per-display `OWN_FOCUS`) so input/IME route
   per-display (needed anyway for §3.6 injection) and the focus machinery doesn't try to steal the
   single global focus back onto the physical display.

5. **Keep surfaces composited & vsync flowing** — because we drive the VirtualDisplay's Surface
   from an `ImageReader` (§3.5), SurfaceFlinger must keep compositing that display. Verify
   `DisplayContent`/`WindowState` surface-visibility for Athena displays stays true even when the
   physical display sleeps; the display must be powered/`Display.STATE_ON` in its own right. This is
   the piece most likely to need an extra patch in the display-power policy
   (`DisplayPowerController`/`DisplayManagerService`) so an Athena display's power state is
   independent of the physical screen.

6. **ATMS orchestration** — `ActivityTaskManagerService` sleep/`mSleeping` and `keyguard`
   transitions: ensure global "device sleeping" doesn't cascade a stop to Athena displays
   (`shouldSleepActivities()` should return false for them).

### Likely failure modes (the empirical risk)

Even with the framework forced correct, **apps can self-pause**. The OS controls lifecycle *state*,
but apps decide what to *do* with it:

- **App releases resources in `onStop()`/`onPause()`** — stops `MediaPlayer`/`ExoPlayer`, cancels
  timers, tears down GL contexts. If we never send `onStop`, this is avoided. **But** some apps
  also gate on `onTopResumedActivityChanged(false)` or `onWindowFocusChanged(false)` — and those
  WILL fire, because Athena activities are intentionally *not* top-resumed/focused on the physical
  display. Apps that pause video/games on window-focus-loss (common in players and games for
  audio-focus reasons) will still stall.
- **Audio focus** — a backgrounded player that loses `AudioManager` focus may pause itself
  regardless of activity state. May need a per-workspace audio-focus shim.
- **`onWindowFocusChanged`** is the single most dangerous callback: it's how a huge fraction of
  apps decide "I'm not the active window, idle my render loop." If Athena displays use `OWN_FOCUS`,
  each display can hold its *own* focused window — so an Athena activity can be the focused window
  *on its own display* and receive `onWindowFocusChanged(true)`. **This is the key lever** to keep
  self-pausing apps alive, and it's why `OWN_FOCUS`/`config_perDisplayFocusEnabled` matter beyond input.
- **`FLAG_SECURE`** content → black frames (Risk #2, out of scope here but compounds the demo).
- **Doze/App Standby / background execution limits** can throttle a process the OS thinks is
  backgrounded even if an activity is RESUMED; verify the process oom-adj / proc-state stays
  foreground for workspace apps.

---

## 4. Feasibility verdict & minimal Phase 2 experiment

**Verdict: tractable by patching the framework — no deep architectural blocker.** The machinery to
have multiple displays each holding a RESUMED activity already exists and ships (multi-resume,
per-display focus). Athena's ask is the special case "this display is *always* awake/visible and its
top activity is *always* resumed, independent of the physical screen." That is additive, surgical,
and gated to tagged displays. The genuine residual risk is **not** the framework — it's **per-app
self-pause** on `onWindowFocusChanged`/`onTopResumedActivityChanged`/audio-focus. `OWN_FOCUS`
per-display focus is the strongest mitigation and likely makes the common case work; the long tail
will be app-by-app.

**Why not "deep blocker":** nothing requires kernel/HAL changes; SurfaceFlinger already composites
virtual displays for Cast/Cuttlefish; the lifecycle is computed centrally in a handful of Java
classes we already plan to patch.

### Minimal Phase 2 experiment (cheapest proof, ~days once Phase 1 exists)

1. **Baseline (no patch):** From the Phase-1 signed app, create one
   `VIRTUAL_DISPLAY_FLAG_TRUSTED | OWN_FOCUS | OWN_CONTENT_ONLY` virtual display backed by an
   `ImageReader`. Launch a **video player playing a non-DRM local clip** onto it. Pull the device
   into a state where the display is "off-screen" (don't mirror; turn the physical screen off).
   Capture ImageReader frames + `dumpsys activity activities` (look for the activity's state) +
   `dumpsys media.audio_flinger`. **Expect:** activity → PAUSED/STOPPED, frames freeze, audio stops.
   This confirms the problem and gives a measurable signal.

2. **Patched:** Apply the minimal slice of §3 — tag the display, force `shouldBeVisible()` and
   `makeActiveIfNeeded()`→RESUMED for that display, keep its power state ON, suppress
   pause/stop-on-focus-loss. Rerun. **Success metric:** `dumpsys` shows the activity **RESUMED**
   with screen off, and **ImageReader frame timestamps keep advancing** (decoded video frames keep
   arriving) for ≥60 s. A monotonically advancing on-screen clock/seekbar in the captured frames is
   the clean visual proof.

3. **Stress the failure mode:** Repeat with (a) a game and (b) a player known to pause on
   window-focus-loss. Log whether `onWindowFocusChanged`/`onTopResumedActivityChanged` fired (via
   `adb logcat` on a debuggable test app, or systrace). This quantifies how big the per-app tail is
   and validates whether `OWN_FOCUS` alone keeps them rendering — the single most important unknown
   to retire before promising parallelism.

**Decision gate:** if the patched video case keeps decoding off-screen *and* `OWN_FOCUS` keeps a
focus-sensitive app alive, Risk #3 is retired and Phase 3+ is justified. If many target apps still
self-pause despite per-display focus, scope parallelism to a vetted app allow-list rather than
"ANY app."

---

### Sources
- [Multi-resume — Android Open Source Project](https://source.android.com/docs/core/display/multi_display/multi-resume)
- [Display support — Android Open Source Project](https://source.android.com/docs/core/display/multi_display/displays)
- [RootWindowContainer.java (aosp-mirror/platform_frameworks_base)](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/services/core/java/com/android/server/wm/RootWindowContainer.java)
- [ActivityRecord.java (aosp-mirror/platform_frameworks_base)](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/services/core/java/com/android/server/wm/ActivityRecord.java)
- [DisplayContent.java (aosp-mirror/platform_frameworks_base)](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/services/core/java/com/android/server/wm/DisplayContent.java)
- [ActivityTaskManagerService.java (aosp-mirror/platform_frameworks_base)](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/services/core/java/com/android/server/wm/ActivityTaskManagerService.java)
- [Activity.onTopResumedActivityChanged — Android Developers](https://developer.android.com/reference/android/app/Activity#onTopResumedActivityChanged(boolean))
- [The activity lifecycle — Android Developers](https://developer.android.com/guide/components/activities/activity-lifecycle)

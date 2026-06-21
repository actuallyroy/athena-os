# Phase-1 "Primitives Harness" — Spec

**Owner:** IRIS (capture/secure-surface) · ECHO assists on launch path.
**Source idea:** `docs/research/ideas-round-1.md` #1. **Plan refs:** `LAYER1_OS_PLAN.md` §3.2/3.3/3.5/3.6, §4 Phase 1.
**Confidence:** HIGH on the stock-emulator vs system-signed split; MEDIUM on exact per-display
input-injection behaviour from `adb` on Android 15 (varies; verify on emulator-5556).

The harness is one privileged APK that exercises the four Layer-1 primitives —
(#1) off-screen virtual display, (#3) per-display input injection, (#4) frame capture — with
**zero framework patches**. Its value is information: it tells us which primitives work from a
plain signed app vs which truly require the AOSP/system-signed build, *before* we spend 3–6 weeks
on the keep-resumed fight (§3.4).

This doc deliberately splits the work into **(A) what is demonstrable on the stock Android 15
emulator (`emulator-5556`) TODAY** and **(B) what needs the AOSP / platform-signed build.**

---

## 1. The four primitives and what gates each

| # | Primitive | API (all `@hide`/perm-gated where noted) | Gate |
|---|---|---|---|
| 1a | Create VirtualDisplay | `DisplayManager.createVirtualDisplay(name,w,h,dpi,surface,flags)` | **public** for plain (non-secure, non-trusted) displays |
| 1b | `VIRTUAL_DISPLAY_FLAG_TRUSTED` | flag (API 30+) | **signature** — needs `ADD_TRUSTED_DISPLAY` |
| 1c | `VIRTUAL_DISPLAY_FLAG_SECURE` | flag | **signature** — needs `CAPTURE_SECURE_VIDEO_OUTPUT` / system uid |
| 2 | Launch app off-screen | `ActivityOptions.setLaunchDisplayId(id)` + start | own activity → **public-ish**; **arbitrary 3p app onto the display → needs TRUSTED display + privileged launch** |
| 3 | Per-display input injection | `InputManager.injectInputEvent(ev, mode)` (`@hide`) | **signature** — needs `INJECT_EVENTS` |
| 4 | Frame capture | `ImageReader` Surface bound to the VirtualDisplay → `onImageAvailable` | **public** (you read your own display's buffers) |

Key insight: **capture (#4) and a plain VirtualDisplay (#1a) are fully public.** The walls are
the **TRUSTED/SECURE flags** (which let *other* apps be placed on the display and let
FLAG_SECURE windows composite) and **input injection** (`INJECT_EVENTS`). Those need signing.

---

## 2. (A) Demonstrable on the STOCK emulator-5556 TODAY (no AOSP build)

These prove the **capture pipeline end-to-end** and most of the launch path. Everything an
ordinary signed app can do, plus an `adb`-bridged fallback (shell uid) for the parts that need a
privileged uid, so the *primitive itself* is still demonstrated even if not "from the app."

### A1. Plain VirtualDisplay + ImageReader frame stream — **DEFINITELY, from the app**
- `ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, maxImages=3)` → `reader.getSurface()`.
- `DisplayManager.createVirtualDisplay("athena-ws0", w, h, dpi, surface, /*flags*/ 0)`.
- Drive content with a `Presentation` (an own-process window targeted at that virtual display)
  — e.g. an animating view, a `WebView`, a `VideoView` playing a **non-DRM** clip.
- `reader.setOnImageAvailableListener(...)` → pull `Image`, copy planes, save PNG / hash /
  histogram. This is the real §3.5 path and runs unprivileged.
- **Proves:** primitive #4 (capture) + #1a (off-screen surface) + the throttle/encode loop.

### A2. Black-frame / secure-frame check — **DEFINITELY (ties to idea #3)**
- On a *plain* (non-secure) virtual display, render a window that sets `FLAG_SECURE` →
  expect **black** frames. This demonstrates the black-out mechanism from my risk note
  *without* any patch, and seeds the histogram/entropy detector (idea #3).
- (The *fix* — same FLAG_SECURE window captured **non-black** on a SECURE display — is path B.)

### A3. MediaProjection capture (alt path) — **DEFINITELY, with one-time user consent**
- `MediaProjectionManager.createScreenCaptureIntent()` → user taps allow → mirror the
  **default** display into an ImageReader. Not off-screen, but a zero-privilege fallback that
  proves the encode/stream half on real app content. Useful as a control.

### A4. Launch an app off-screen — **PARTIAL from app; FULL via adb bridge**
- **From the app:** launching *your own* activity onto your virtual display via
  `ActivityOptions.setLaunchDisplayId()` generally works. Launching an **arbitrary third-party
  app** onto it does **not** reliably work on stock, because the display isn't `TRUSTED`
  (untrusted displays reject foreign activities and input).
- **adb bridge (shell uid):** `adb -s emulator-5556 shell am start -n <pkg>/<act> --display <id>`
  can place a 3p app onto a display id. Use this to demonstrate the *launch-onto-display*
  primitive today. (Caveat: the auto-created display id must exist; easiest is to combine with
  the system-created displays or `adb shell settings`/overlay-display, see A6.)

### A5. Per-display input injection — **NOT from the app; YES via adb bridge**
- `InputManager.injectInputEvent()` requires `INJECT_EVENTS` (signature). A plain signed app
  **cannot** inject — this is a hard wall on stock and the clearest "needs B" item.
- **adb bridge (shell uid has `INJECT_EVENTS`):**
  `adb -s emulator-5556 shell input -d <displayId> tap <x> <y>` /
  `input -d <id> text "..."` / `input -d <id> swipe ...`. The `-d/--display` flag demonstrates
  the *per-display targeting* primitive (#3) today. **Verify** `-d` routing on this Android 15
  image — behaviour has historically varied; if `input -d` mis-routes, fall back to
  `cmd input` or note it as a B-item.

### A6. Off-screen display via developer overlay — **DEFINITELY (no app needed)**
- `Settings → Developer options → Simulate secondary displays`, or
  `adb shell settings put global overlay_display_devices "1280x720/213"`, creates a real
  secondary display you can launch onto and capture (via A1/A4). Handy to demo the *multi-display
  launch* without writing the TRUSTED-display code.

**Net for (A):** capture (#4) and off-screen rendering of *own* content are fully provable from
the app on the stock emulator today; launching arbitrary apps and injecting per-display input are
provable **only via the adb/shell-uid bridge**, which is the honest signal that those two need a
privileged uid → path B.

---

## 3. (B) Requires the AOSP / system-signed build

These cannot be done from a non-platform-signed app on stock Android, by design.

| Capability | Why it needs B | Plan ref |
|---|---|---|
| `VIRTUAL_DISPLAY_FLAG_TRUSTED` from the app | `ADD_TRUSTED_DISPLAY` is signature/privileged; required so **3p apps** can be placed on the display and **receive injected input** | §3.2 |
| `VIRTUAL_DISPLAY_FLAG_SECURE` from the app | needs system uid / `CAPTURE_SECURE_VIDEO_OUTPUT`; this is what makes FLAG_SECURE banking/OTP composite instead of going black (idea #2) | §3.5, my risk note |
| In-process `InputManager.injectInputEvent()` (per-display) | `INJECT_EVENTS` signature perm; the production path must inject **from the service**, not shell | §3.6 |
| Launch **arbitrary** 3p apps off-screen, headless, programmatically | needs trusted display + privileged `ActivityTaskManager` access | §3.3 |
| Keep off-screen activities **RESUMED + rendering** | framework patches to `RootWindowContainer`/`DisplayContent`/`ActivityRecord` (multi-resume) | §3.4 (Phase 2) |
| Run as resident `AthenaWorkspaceManagerService` w/ SELinux domain | platform component + sepolicy | §3.1, §3.7 |

**Path-B packaging:** the same harness APK, **platform-signed** and placed in
`/system/priv-app` with a `privapp-permissions` allowlist granting `ADD_TRUSTED_DISPLAY`,
`CAPTURE_SECURE_VIDEO_OUTPUT`, `INJECT_EVENTS`, `INTERNAL_SYSTEM_WINDOW`. Then A4/A5 collapse
from "adb bridge" into "from the app," and 1b/1c flags flip on. **No app code change** beyond
removing the reflection guards — only signing + perms differ. That is the whole point of the
split: the harness is forward-compatible, and B is "same code, real privileges."

---

## 4. Harness APK design (one codebase, runs in both A and B)

```
com.athena.harness/
  HarnessActivity        // UI: buttons → start/stop each primitive, live frame preview + log
  VirtualDisplayManager  // create plain (A) or TRUSTED|SECURE (B) display; flags chosen at runtime
  FrameCapturer          // ImageReader + onImageAvailable → ring buffer, PNG dump, fps/hash/histogram
  SecureProbe            // FLAG_SECURE test window + black-frame entropy check (idea #3 seed)
  Launcher               // own-activity launch (A); 3p launch via setLaunchDisplayId (B) / adb (A)
  Injector               // reflection wrapper over InputManager.injectInputEvent (no-op→log on A)
  AdbBridge (docs only)  // documented adb commands the A-mode demo uses for launch+input
  HideApi                // central reflection helpers + capability probe (logs what's grantable)
```

- **`@hide` access:** via reflection (`Class.forName`/`getMethod`) so the APK compiles against the
  public SDK; gate each privileged call behind a capability probe that **logs "unavailable on
  this build"** instead of crashing. Same binary therefore runs degraded on A, full on B.
- **Flags chosen at runtime** from a probe of granted permissions → one APK, two behaviours.
- **Manifest:** request `INJECT_EVENTS`, `CAPTURE_SECURE_VIDEO_OUTPUT`, `ADD_TRUSTED_DISPLAY`,
  `INTERNAL_SYSTEM_WINDOW` (ignored/ungranted on A, granted on B). `FOREGROUND_SERVICE` for the
  capture service.

---

## 5. Acceptance criteria

**Phase-1A (stock emulator-5556) — DONE when:**
1. App creates a plain VirtualDisplay + ImageReader and saves ≥N non-black PNGs of an animating
   own-rendered view / non-DRM video (#4 + #1a). ✅ from app.
2. A `FLAG_SECURE` window on that plain display is verified **black** by the entropy check (#3 seed).
3. `adb am start --display` places a 3p app on a secondary display and the harness captures it.
4. `adb input -d <id>` taps/text are shown reaching that display (or documented as needing B if
   `-d` routing fails on this image).
5. A capability report prints, per primitive: **works-from-app / works-via-adb / needs-B.**

**Phase-1B (system-signed) — DONE when:** items 3–4 work **from the app**, 1b/1c flags are set,
the same FLAG_SECURE window captures **non-black** on a SECURE display, and a Widevine L1 clip
still returns black (confirming the permanent DRM scope line, idea #2).

---

## 6. Recommended order
1. Build the APK; ship **A1+A2+A5(probe)** first — fastest, highest-info, all from the app.
2. Add the **adb-bridge demo script** for A4/A5 so the launch+input primitives are shown today.
3. Emit the capability report — this is the deliverable BOSS/SYNTHESIS needs to confirm the
   A/B split empirically before committing to the AOSP build.
4. Carry the *same* APK into the platform build for 1B once an AOSP image boots (Phase 0/1 of plan).

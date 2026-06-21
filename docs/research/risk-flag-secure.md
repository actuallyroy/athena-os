# RISK #2 — FLAG_SECURE / Virtual-Display Frame-Capture Limitation

**Worker 2 research note.** Assesses §3.5 / §5.2 of `LAYER1_OS_PLAN.md`.
**Confidence: HIGH** on mechanism and platform options; **MEDIUM** on the exact
per-app behavior of specific streaming/banking apps (varies by version + device).

---

## 1. Confirmed behavior — what a secure surface renders to a capture

When a window sets `WindowManager.LayoutParams.FLAG_SECURE` (or a buffer carries the
protected-usage bit, e.g. DRM/Widevine secure-decoder output), SurfaceFlinger tags the
corresponding **layer as secure** (`ISurfaceComposerClient::eSecure` / `layerSecure`).

Composition rule (the core of the risk):

- A **display** is either secure or not. **Physical built-in displays are always
  secure.** A `VirtualDisplay` is secure **only** if created with
  `VIRTUAL_DISPLAY_FLAG_SECURE`.
- During composition, **if a secure layer would be shown on a non-secure display,
  SurfaceFlinger replaces it with an opaque black region** (the layer is skipped /
  blacked out for that output). The result on the physical screen is unaffected because
  that display is secure.
- The same gate applies to **screenshot/readback** paths: `captureLayers` /
  `captureDisplay` set `isSecure` from a `captureSecureLayers` argument, and SurfaceFlinger
  runs `validateScreenshotPermissions` first. A normal capture **excludes secure layers**
  (renders black) unless the caller is privileged and explicitly requests secure capture.

So for Athena's `ImageReader`-backed VirtualDisplay (§3.5): any FLAG_SECURE window, or any
DRM/Widevine-protected video frame on the secure decode path, arrives as **black pixels**.
It is not "blocked"/exception — the surface composits, just blacked out. The app keeps
running; you simply get no usable image.

> Note the two distinct sources of "black": (a) **FLAG_SECURE app windows** (anti-screenshot
> chrome — banking, password managers), handled entirely in SurfaceFlinger as above; and
> (b) **hardware-protected DRM frames** (Widevine L1 secure video path), where decoded
> frames live in TEE/secure memory (`GRALLOC_USAGE_PROTECTED`) and never enter
> CPU-readable buffers at all. (a) is a framework policy we own; (b) is a hardware path we
> mostly do not.

---

## 2. `VIRTUAL_DISPLAY_FLAG_SECURE` — does it fix this, and can we legitimately use it?

`VIRTUAL_DISPLAY_FLAG_SECURE` marks the virtual display itself as secure, which makes
SurfaceFlinger **allow FLAG_SECURE layers onto it** instead of blacking them out.

Caveats:

- **Permission gated.** Creating a secure virtual display requires the signature/privileged
  permission **`ADD_TRUSTED_DISPLAY`** (historically `CAPTURE_SECURE_VIDEO_OUTPUT` /
  `CAPTURE_VIDEO_OUTPUT`). Athena's `WorkspaceManagerService` runs as **system uid and holds
  these** (plan §3.1), so we *can* set the flag. A normal third-party app cannot.
- **This solves (a), not (b).** Setting the secure flag lets ordinary FLAG_SECURE app
  windows (banking chrome, etc.) composite onto our virtual display and be captured — the
  policy gate is something we own and can pass. **But it does not defeat Widevine L1.**
  L1 keeps content keys, encrypted samples, and decoded frames inside the TEE and pushes
  them straight to the display controller over a secure path. Those frames never land in a
  buffer our `ImageReader` can read. A "secure" virtual display backed by a normal
  GPU/CPU-readable surface is **not** a TEE-protected sink, so the secure decoder will
  refuse the protected path: depending on app/CDM policy it falls back to **L3
  (software/SD)**, **errors out**, or **plays black**.
- **"Secure" for DRM = a hardware property, not a flag.** A display the secure video path
  trusts must terminate in protected hardware (HDCP / protected gralloc allocations / TEE
  composition). A software ImageReader can never qualify, so we cannot "legitimately"
  capture L1-protected pixels regardless of the flag. That is by design and is the whole
  point of L1.

**Bottom line for §2:** `VIRTUAL_DISPLAY_FLAG_SECURE` is the correct, legitimate fix for
FLAG_SECURE *app windows* (we hold the permission). It does **not** give us Widevine L1
video frames — nothing short of defeating DRM does, which is off the table.

---

## 3. Which MVP flows are affected

| MVP flow | Affected? | Detail |
|---|---|---|
| **Image viewing** (gallery, photos, image files) | **No** | Plain image surfaces are not secure. Captures fine. |
| **Web browser** (general browsing, rendering pages) | **Mostly no** | Normal page content captures fine. *Exceptions:* embedded **EME/DRM video** (Netflix/Prime/Disney+ web players) goes through the secure path → black; some sites set FLAG_SECURE on the WebView (rare). |
| **Video — non-DRM** (local files, YouTube standard, MP4/HLS clear) | **No** | Clear video decodes to normal buffers → captures fine. YouTube's *ordinary* (non-premium-protected) playback is generally clear and capturable. |
| **Video — DRM** (Netflix, Disney+, Prime, HBO; YouTube premium/rentals; protected HD) | **YES — black frames** | Widevine L1 secure path. Even with a secure virtual display we get black or forced L3 fallback. This is the use case the risk targets. |
| **Banking / payments** | **Partly** | Many banking apps and **all major wallets** set FLAG_SECURE on sensitive screens (login, OTP, card numbers, PIN entry, transaction confirmation). With a secure virtual display (we hold `ADD_TRUSTED_DISPLAY`) these **become capturable** — they are FLAG_SECURE windows, not DRM. So banking is recoverable; DRM video is not. |

**Which screens use FLAG_SECURE in practice:** login/auth, OTP/2FA, card/account number
reveal, PIN/password keypads, transaction-confirmation, and most password managers (entire
app). UPI/payment apps (e.g. Indian banking, Google Pay) commonly FLAG_SECURE the whole
flow. None of these are DRM — all are recoverable via a secure virtual display.

---

## 4. Platform-level workarounds available to an AOSP fork (we own the framework)

Ordered low → high risk/hackiness:

1. **Create Athena virtual displays with `VIRTUAL_DISPLAY_FLAG_SECURE`** (we hold
   `ADD_TRUSTED_DISPLAY`). **Risk: low. Clean, supported.** Fixes all FLAG_SECURE
   *app-window* cases (banking, anti-screenshot chrome). Does nothing for Widevine L1.
   **→ Do this; it is the right answer for everything except DRM video.**

2. **Patch SurfaceFlinger to ignore the secure-layer black-out for our displays**
   (force `layerSecure`/`isSecure` handling to composit secure layers). **Risk: low–med.**
   Functionally equivalent to #1 for FLAG_SECURE windows but more invasive; only worth it
   if we want capture without marking the display secure (e.g. to avoid side effects of the
   secure flag). Still does **not** reach TEE-protected DRM frames — those never reach SF in
   readable form.

3. **Defeat Widevine L1 (force L3, spoof a secure sink, patch the CDM/keymaster).**
   **Risk: very high — effectively off-limits.** This is DRM circumvention: legally fraught,
   breaks Play Integrity / provisioning (RISK #1), apps detect it and refuse, and it is a
   permanent cat-and-mouse. **Do not pursue for a product.**

4. **Force apps to L3 by not provisioning Widevine L1 / reporting a low security level.**
   **Risk: med–high (UX, not legal).** If the device only advertises L3, DRM apps fall back
   to SD software decode, whose frames *may* be CPU-readable depending on the app. But many
   apps **refuse to play at all without L1**, or cap to 480p, and this interacts badly with
   integrity attestation. Unreliable and degrades the very content we'd want to show.

---

## 5. Verdict & recommendation

**Verdict (HIGH confidence):**
- FLAG_SECURE black-out is **real and by design**, but for *app windows* it is a
  **framework policy we own** — `VIRTUAL_DISPLAY_FLAG_SECURE` + our `ADD_TRUSTED_DISPLAY`
  privilege makes banking and other anti-screenshot screens fully capturable. This is **not
  a blocker** for the banking/UI-automation use cases.
- **DRM video (Widevine L1) is a hard wall.** Decoded frames live in TEE/secure memory and
  never reach any surface our ImageReader can read. No legitimate platform workaround exists;
  the only "fixes" are DRM circumvention (legally/technically untenable) or forcing L3
  (unreliable, often refused, integrity-hostile). **Treat L1 DRM capture as out of scope —
  permanently.**

**Recommended MVP scoping for the video use case:**
1. **Scope the demoable "video" flow to non-DRM content**: local video files, clear
   HLS/MP4, and standard (non-protected) YouTube playback. These capture cleanly and prove
   the off-screen-rendering + frame-capture pipeline (Phase 1/2).
2. **Build all Athena virtual displays with `VIRTUAL_DISPLAY_FLAG_SECURE`** from day one so
   banking/payment and other FLAG_SECURE *app* screens are capturable — this is free given
   our system privileges and removes the banking concern entirely.
3. **Explicitly document Netflix/Disney+/Prime/HBO and other L1-DRM playback as
   unsupported for visual capture.** If an AI workflow must "use" such an app, design around
   *control without pixels* (accessibility tree / app intents) rather than frame capture, or
   accept black video regions. Do not promise screen-level automation over DRM video.
4. Add a runtime check: detect black/secure frames (sample center pixels, or read the
   layer's secure flag) so Layer 2 can **gracefully degrade** rather than feed black frames
   to the vision model.

Net: RISK #2 splits cleanly — **banking/FLAG_SECURE = solved by a flag we already own;
DRM video = unsolvable, scope it out.** The plan's existing guidance ("scope video around
non-DRM content first") is correct; this note confirms it and adds the secure-virtual-display
fix for the banking half.

---

### Sources
- [SurfaceFlinger | Android Open Source Project](https://source.android.com/docs/core/graphics/winscope/analyze/sf)
- [SurfaceFlinger and WindowManager | AOSP](https://source.android.com/docs/core/graphics/surfaceflinger-windowmanager)
- [Layers and displays | AOSP](https://source.android.com/docs/core/graphics/layers-displays)
- [SurfaceTexture (protected content / GRALLOC_USAGE_PROTECTED) | AOSP](https://source.android.com/docs/core/graphics/arch-st)
- [Research: Securing Android Applications from Screen Capture (FLAG_SECURE) — Nightwatch Cybersecurity](https://wwws.nightwatchcybersecurity.com/2016/04/13/research-securing-android-applications-from-screen-capture/)
- [Widevine Security Levels: L1, L2, L3 — Forasoft](https://www.forasoft.com/learn/video-streaming/articles-streaming/widevine-l1-l2-l3)
- [Google Widevine DRM — bunny.net Documentation](https://docs.bunny.net/stream/widevine-security-levels)
- [What is Widevine DRM — Android Authority](https://www.androidauthority.com/widevine-explained-821935/)

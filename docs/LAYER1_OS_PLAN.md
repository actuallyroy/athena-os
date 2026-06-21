# Project Athena — Layer 1: Modified Android OS

Engineering plan for the custom AOSP fork that provides **virtual displays, headless
execution, per-display input injection, frame capture, and security enforcement** —
the foundation the AI runtime (Layer 2) and workspaces (Layer 3) sit on.

> Status: planning. Nothing here can be built on the current Mac (macOS, 30 GB free).
> The platform build requires Linux. See §1.

---

## 0. The core technical bet

The PRD's hardest requirement — *"operate ANY Android app, unmodified, headlessly, in
parallel"* — reduces to **four** OS-level capabilities Android does not expose to apps:

1. Run an app on a display the user can't see (**off-screen / virtual display**).
2. Keep that app **RESUMED and rendering** even though it's not visible (Android
   normally pauses non-visible activities — this is the genuinely hard part).
3. **Inject input** events targeted at *that specific display* (not the focused one).
4. **Capture the frame stream** of that display continuously.

Android already has *primitives* for #1, #3, #4 (used internally for Cast, Cuttlefish,
auto multi-display, `adb`). They are `@hide`, gated by **signature permissions**, and
not wired together for our use case. **Our job is to compose and extend them inside a
new system service — not invent them from scratch.** That's why we fork AOSP instead of
building from the kernel: we inherit full app compatibility and modify ~0.1% of the tree.

---

## 1. Build environment (do this first)

The platform build does **not** run on macOS. Pick one:

| Option | Spec | Notes |
|---|---|---|
| **Cloud VM (recommended)** | GCP `n2-standard-32` (32 vCPU, 128 GB) or `c3-highmem`, **500 GB** SSD, Ubuntu 22.04 | ~$1–1.5/hr; stop when idle. Best price/iteration. |
| Dedicated workstation | 16+ cores, **64 GB+ RAM**, 500 GB+ NVMe, Ubuntu 22.04 | One-time cost, fastest incremental builds. |

Disk budget: ~250 GB source + ~150 GB out/ = **400 GB minimum**, 500 GB comfortable.

Setup:
```bash
# Ubuntu host packages
sudo apt update && sudo apt install -y git-core gnupg flex bison build-essential \
  zip curl zlib1g-dev libc6-dev-i386 libncurses5 lib32ncurses5-dev x11proto-core-dev \
  libx11-dev lib32z1-dev libgl1-mesa-dev libxml2-utils xsltproc unzip fontconfig

# repo tool
mkdir -p ~/bin && curl https://storage.googleapis.com/git-repo-downloads/repo > ~/bin/repo
chmod a+x ~/bin/repo && export PATH=~/bin:$PATH
```

### Sync AOSP
Target the **emulator (Cuttlefish or goldfish)** first — fastest dev loop, no hardware.
```bash
mkdir aosp && cd aosp
repo init -u https://android.googlesource.com/platform/manifest -b android-latest-release --depth=1
repo sync -c -j$(nproc)         # ~250 GB, 1–3 hrs depending on bandwidth
```

### First build = vanilla, to validate the toolchain (Phase 0)
```bash
source build/envsetup.sh
lunch sdk_phone64_x86_64-trunk_staging-userdebug   # emulator target
m -j$(nproc)                                        # 1st build: 1–4 hrs
emulator                                            # boots the image you just built
```
**Do not write a single line of Athena code until a vanilla self-built image boots in
the emulator.** That proves the whole toolchain end-to-end.

---

## 2. Forking strategy

- Fork the manifest, pin to a release tag (reproducible builds; `main` is a moving target).
- Keep Athena code in **new projects** + **surgical patches** to framework projects.
  Minimize edits to existing files — they cause painful merge conflicts on every
  Android upgrade.
- New repos to add via a local manifest:
  - `vendor/athena/` — workspace manager service, AIDL, sepolicy, product makefile.
- Patches (kept as topic branches / cherry-picks) to:
  - `frameworks/base` (the bulk — see §3).
  - `system/sepolicy` (SELinux for the new service + permissions).
- Track every cross-file edit; an Android version bump = re-applying these.

---

## 3. The Athena platform modifications

### 3.1 `AthenaWorkspaceManagerService` (the new system service)
A resident service in `system_server`, alongside `ActivityTaskManagerService`.

- File: `frameworks/base/services/core/java/com/android/server/athena/AthenaWorkspaceManagerService.java`
- Registered in `SystemServer.java` (`startOtherServices()`).
- Client-facing manager + AIDL:
  - `frameworks/base/core/java/android/app/athena/AthenaWorkspaceManager.java`
  - `.../IAthenaWorkspaceManager.aidl` — `createWorkspace()`, `launchApp(pkg)`,
    `injectTap/Text/Swipe(wsId, …)`, `getFrame(wsId)` / frame callback, `destroy(wsId)`.
- Runs with **system uid** → holds `INJECT_EVENTS`, `CAPTURE_VIDEO_OUTPUT`,
  `ADD_TRUSTED_DISPLAY` without prompting.

A **workspace** = `{ VirtualDisplay + backing Surface(ImageReader) + isolated Task stack + AI controller handle }`.

### 3.2 Virtual displays (#1)
- Build on `DisplayManagerService` / `LogicalDisplay`.
- Create via `DisplayManager.createVirtualDisplay(name, w, h, dpi, surface, flags)`.
- **Critical flags:**
  - `VIRTUAL_DISPLAY_FLAG_TRUSTED` (API 30+) — required so apps can be *placed* on it
    and *receive injected input*. Untrusted virtual displays reject both.
  - `VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY` — don't mirror the default display.
  - `VIRTUAL_DISPLAY_FLAG_PRESENTATION` / `OWN_FOCUS` as needed for per-display focus.
- Surface comes from an `ImageReader` so we get the frame stream for free (§3.5).

### 3.3 Headless launch (#1 cont.)
- Launch onto the workspace display:
  `ActivityOptions.makeBasic().setLaunchDisplayId(wsDisplayId)` →
  `am start --display <id>` equivalent, via `ActivityTaskManager`.
- Display must be **non-mirrored / private** so nothing reaches the physical screen.

### 3.4 Keep non-visible apps RESUMED + rendering (#2 — THE HARD PART)
Android pauses/stops activities that aren't visible; a hidden app would freeze.
Leverage existing multi-display machinery, then extend:
- **Multi-resume** already exists (Android 10+): multiple displays can each have a
  resumed top activity (`config_perDisplayFocusEnabled`, `RootWindowContainer`'s
  per-display top-resumed logic). Turn this on and make Athena displays count as
  "always has a resumed activity."
- Touch points:
  - `frameworks/base/services/core/java/com/android/server/wm/RootWindowContainer.java`
    — top-resumed-activity selection per display.
  - `.../wm/DisplayContent.java`, `.../wm/Task.java`, `.../wm/ActivityRecord.java`
    — visibility & lifecycle gating; force Athena-display activities to stay
    visible/resumed regardless of physical screen state.
  - `.../wm/ActivityTaskManagerService.java` — orchestration.
- Expect to fight the framework here. Budget the most time for this. Validate with a
  video app (must keep decoding while off-screen).

### 3.5 Frame capture (#4)
- `ImageReader` (`PixelFormat.RGBA_8888`) backing the VirtualDisplay Surface →
  `onImageAvailable` gives a frame buffer with no extra screencap call.
- Throttle to the AI loop's needs (e.g. 2–5 fps, or on-change) — don't stream 60 fps.
- Expose to Layer 2 as a frame callback / shared buffer over the Binder API.
- **Blocker:** `FLAG_SECURE` surfaces (DRM video, banking anti-screenshot) render
  **black** to virtual displays by design. See §5.

### 3.6 Per-display input injection (#3)
- `InputManagerService.injectInputEvent()` exists but injects to the *focused* display.
- Stamp `MotionEvent`/`KeyEvent` with the **target displayId** and inject from the
  system service (has `INJECT_EVENTS`).
- Touch points:
  - `frameworks/base/services/core/java/com/android/server/input/InputManagerService.java`
  - native: `frameworks/native/services/inputflinger/` if event routing needs per-display
    targeting beyond what the Java layer allows.
- Coordinates are in the workspace display's coordinate space (we own its w/h).

### 3.7 Security & permission model (PRD §Permission Model)
- New signature permissions: `athena.permission.MANAGE_WORKSPACES`,
  `athena.permission.INJECT_WORKSPACE_INPUT` — granted only to the AI runtime
  (signed with the platform key or an Athena key).
- Risk-level gating (Low/Medium/High/Critical) enforced **in the service**, not the
  client — High/Critical actions return a "needs approval" result the user must confirm.
- **SELinux**: new domain for the service + AI runtime in `system/sepolicy/private/`;
  label the Binder service; allow display/input/capture access. Builds will fail
  loudly until policy is correct — budget time for `audit2allow` cycles.

### 3.8 IPC to the AI runtime (Layer 2 boundary)
- Layer 2 (Planner/Vision/Execution) talks to the service via the AIDL Binder API.
- AI runtime ships as a **privileged system app** (`/system/priv-app`) signed to hold
  the Athena permissions. Frames out, actions in.

---

## 4. Roadmap (phased, each phase independently demoable)

| Phase | Deliverable | Validates | Rough effort |
|---|---|---|---|
| **0** | Vanilla self-built AOSP boots in emulator | Toolchain | days |
| **1** | Privileged *test app* creates 1 `VIRTUAL_DISPLAY_FLAG_TRUSTED` display, launches an app on it off-screen, captures frames via ImageReader, injects taps | Primitives #1,#3,#4 work *without* framework patches | 1–2 wks |
| **2** | Activities stay RESUMED/rendering while off-screen (§3.4 patches) | #2 — the hard part | 3–6 wks |
| **3** | `AthenaWorkspaceManagerService` + AIDL; one workspace driven over Binder | The real API surface | 2–4 wks |
| **4** | N parallel workspaces, each isolated | Layer 3 parallelism | 2–4 wks |
| **5** | Permission/risk model + SELinux + AI runtime as priv-app | Security | 2–3 wks |
| **6** | Port from emulator to a real device (Pixel + custom kernel if needed) | Production | weeks |

**Phase 1 is the cheapest, highest-information step** — it tells you whether the whole
approach is viable using only existing APIs from a signed app, before you touch the
framework. Do it immediately after Phase 0.

---

## 5. Risks that can kill the product (read before committing)

1. **Play Integrity / hardware attestation.** A custom, unlocked-bootloader OS fails
   Google's integrity checks. Banking, Uber, Netflix, many mainstream apps may **refuse
   to run or degrade**. This directly threatens "operate ANY app." Mitigations are all
   imperfect (keymaster spoofing is fragile and a cat-and-mouse game). **Validate early**
   which of your target apps actually run on a custom OS.
2. **`FLAG_SECURE` → black frames.** DRM video (the "video" use case) and anti-screenshot
   banking screens render black to virtual displays. No clean fix without deeper, riskier
   platform hacks. Scope the video use case around non-DRM content first.
3. **Lifecycle fight (§3.4).** Keeping many apps resumed off-screen contradicts how
   Android is designed; some apps self-pause on `onStop`/lost focus. Highest technical
   risk — prototype in Phase 2 before promising parallelism.
4. **Per-app brittleness.** Even with the OS done, vision-driven navigation breaks on app
   UI changes. (Layer 2 problem, but it gates the success metrics.)
5. **Maintenance tax.** Every Android version bump = re-apply framework patches + sepolicy.
   Keeping edits surgical (§2) is what makes this survivable.
6. **Performance.** N parallel rendering app stacks consume GPU/RAM fast. Cap concurrent
   workspaces; measure on target hardware.

---

## 6. Recommended immediate next steps

1. Provision a Linux cloud VM (§1) — I can write the exact `gcloud` / setup script.
2. `repo sync` + **Phase 0** vanilla build & boot.
3. **Phase 1** signed-test-app spike — proves the concept in ~1–2 weeks with zero
   framework edits. If Phase 1 + the Play-Integrity check (§5.1) pass, the project is
   viable and worth the Phase 2+ investment.

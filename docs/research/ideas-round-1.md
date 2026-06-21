# MUSE — Ideas Round 1 (Top 6, ranked)

Bias: de-risk the hardest Layer-1 unknowns and pull the MVP (image/video/browser flows)
forward. Each idea names: what · layer/component · why · effort (S/M/L) · crew member.

Context anchors: Phase 1 = signed-test-app spike (no framework patches); Phase 2 =
keep-resumed; SYNTHESIS verdict = CONDITIONAL GO scoped to a tiered app matrix on a
relocked Pixel. The fastest wins live in browser/non-DRM-image flows that need **none** of
the risky payment/DRM/lifecycle work.

---

## 1. Phase-1 "primitives harness" signed test app  ⭐ HIGHEST LEVERAGE
- **What:** One privileged APK that creates a `TRUSTED|SECURE` VirtualDisplay, launches an
  app off-screen, streams ImageReader frames, and injects taps/text — all via existing
  `@hide` APIs, **zero framework patches**.
- **Layer/component:** Layer 1, §3.2/3.3/3.5/3.6 (virtual display + capture + input).
- **Why:** This is the single cheapest, highest-information step in the whole plan (LAYER1
  §4 calls Phase 1 exactly this). It proves #1/#3/#4 work before we spend 3–6 weeks on the
  keep-resumed fight, and it becomes the permanent test rig every later idea plugs into.
- **Effort:** M
- **Crew:** IRIS (frame-capture/secure-surface owner; ECHO assists on launch path).

## 2. Build all Athena displays `VIRTUAL_DISPLAY_FLAG_SECURE` from day one
- **What:** Make secure-by-default the standard for every workspace display, plus a
  one-shot test proving a FLAG_SECURE banking/OTP screen captures (not black) while a
  Widevine L1 clip returns black.
- **Layer/component:** Layer 1, §3.5 frame capture / IRIS report.
- **Why:** IRIS already showed this buys back banking/OTP/password UI automation for free
  (we hold `ADD_TRUSTED_DISPLAY`). Locking it in day-one avoids a painful retrofit and
  immediately widens the Tier-2 app surface. Also nails down the permanent DRM scope line.
- **Effort:** S
- **Crew:** IRIS.

## 3. Black-frame / secure-frame runtime detector + graceful degrade signal
- **What:** A cheap per-frame heuristic (all-black / near-zero-entropy region) the service
  exposes to Layer 2 so the vision loop knows "this surface is uncapturable" instead of
  hallucinating on a black image.
- **Layer/component:** Layer 1↔2 boundary, §3.5; SYNTHESIS action item #4.
- **Why:** Without it, every DRM/RASP screen silently poisons the AI navigation loop and
  tanks the >90% completion metric. It's the safety rail that makes the tiered matrix
  actually usable, and it's a few hours of histogram math.
- **Effort:** S
- **Crew:** IRIS.

## 4. Integrity probe harness (userdebug-unlocked vs relocked-Pixel)
- **What:** Scripted Play Integrity API checker that records BASIC/DEVICE/STRONG bits across
  two images, plus a smoke matrix (Uber, food, UPI, 2–3 banks, Gmail, Chrome, Netflix:
  install/launch/login/core-task/render-or-black).
- **Layer/component:** Layer 1 ecosystem gate; ATLAS report; SYNTHESIS gate #1/#2.
- **Why:** This is the Go/No-Go that decides whether the addressable market is "Tier-1 only"
  or "Tier-1+2." Cheap (~1 day each once an image boots) and it's the data the PRD rewrite
  depends on. Doing it before Phase 2 stops us building lifecycle patches for apps that
  won't run anyway.
- **Effort:** S
- **Crew:** ATLAS.

## 5. Browser-first MVP track (non-DRM, no-attestation lane)
- **What:** Stand up the end-to-end loop — workspace → headless Chrome/WebView → frame →
  vision → input — using **web** versions of ride/food/flight flows, sidestepping
  Play Integrity and DRM entirely.
- **Layer/component:** Layers 1+2+3 thin slice; PRD MVP scope.
- **Why:** Browser flows need none of the three killer risks. It's the fastest path to a
  demoable "express intent → AI completes task" loop and de-risks the Layer-2 vision
  pipeline in parallel with the hard OS work, instead of after it.
- **Effort:** M
- **Crew:** ECHO (lifecycle/launch) + IRIS (capture); becomes the Layer-2 testbed.

## 6. Self-pause "canary" suite for the keep-resumed fight
- **What:** A curated set of focus/audio-sensitive apps (a video player, a game, a
  WebRTC/voice app) wired into the Phase-1 harness, with `dumpsys` + frame-timestamp
  assertions that auto-report which apps freeze off-screen.
- **Layer/component:** Layer 1, §3.4 keep-resumed / ECHO report.
- **Why:** SYNTHESIS flags the self-pause tail as the real residual risk — and it's
  *empirical*, not analyzable on paper. This suite turns the scariest 3–6 week phase into a
  measured feedback loop and sizes the problem before we commit framework patches.
- **Effort:** M
- **Crew:** ECHO.

---

### Ranking rationale
1–3 are immediate, low-effort, and compound (the harness + secure displays + black-frame
detector are one coherent capture stack). 4 is the market-defining data gate. 5 pulls a
demoable MVP forward with no risky dependencies. 6 instruments the hardest phase before we
pay for it. Net theme: **measure the unknowns with cheap harnesses before funding the
expensive framework work.**

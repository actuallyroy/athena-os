# Project Athena — Layer 1 De-Risking Synthesis (Go/No-Go)

Synthesized by BOSS from three parallel worker investigations (ATLAS, IRIS, ECHO),
each of which wrote a full report in this folder and reported its verdict back over
the aether channel.

**Date:** 2026-06-20

---

## Verdict: CONDITIONAL GO — but the PRD's "operate ANY app" goal must be dropped.

None of the three killer risks is a *deep architectural blocker*. Two are solved or
tractable with framework work we already own; one (Play Integrity) is an external,
unforgeable constraint that **caps the addressable app set** rather than blocking the
build. The project is viable **on Pixel hardware with a relocked custom-key OS**, scoped
to a **tiered app list** plus web fallbacks.

---

## The three risks, resolved

| Risk | Worker | Verdict | What it means for scope |
|---|---|---|---|
| **#1 Play Integrity / attestation** | ATLAS | **Hard external cap.** Unlocked/userdebug fails `DEVICE`/`STRONG` integrity (unforgeable at TEE). Relock-with-custom-keys on a **Pixel** (GrapheneOS model) buys back `DEVICE_INTEGRITY`, never `STRONG`. | **Drop "any app."** Tier-1 (browsers, Gmail, ride/food browsing) works now; Tier-2 (most banking, in-app pay) needs relocked Pixel; Tier-3 (UPI/GPay, RASP banking, STRONG-gated) likely never → web fallback or out of scope. |
| **#2 FLAG_SECURE / frame capture** | IRIS | **Half solved free, half permanent wall.** FLAG_SECURE *app windows* (banking/OTP/password screens) become capturable via `VIRTUAL_DISPLAY_FLAG_SECURE` — we hold `ADD_TRUSTED_DISPLAY`. Widevine **L1 DRM video** never reaches a readable buffer. | Build all Athena displays secure from day 1 → banking UI automation works. **Scope DRM video (Netflix/Disney+/Prime) out of visual capture permanently.** Non-DRM video is fine. |
| **#3 Keep-resumed off-screen** | ECHO | **Tractable, surgical.** Build on existing multi-resume + per-display focus; tag Athena displays, force visible+RESUMED, keep `OWN_FOCUS`. No kernel/HAL changes. | Real residual risk is **per-app self-pause** on `onWindowFocusChanged`/`onTopResumedActivityChanged`/audio-focus. `OWN_FOCUS` covers the common case; the tail is empirical. |

## The cross-cutting theme

All three independently converge on the **same conclusion**: *the OS engineering is
doable; the binding constraint is the third-party-app ecosystem's hostility to a
non-stock OS.* Payments/UPI is the single recurring wall (it shows up in ATLAS directly
and IRIS's L3 risk). **"Operate any app" must become "operate a maintained, tiered
compatibility matrix."**

## Hardware implication (important, new)

The PRD assumes an *unlocked* bootloader (§5.1). ATLAS shows that's the **worst case** for
integrity. The viable path is the **GrapheneOS model: a Pixel device re-locked with custom
AVB keys.** This single decision is the difference between "almost nothing payment-related
works" and "DEVICE_INTEGRITY passes and banking becomes negotiable." **Target Pixel
hardware and a relockable signed-OTA pipeline from the start.**

---

## Recommended Phase 1 / Phase 2 validation gates (cheap, high-information)

Before any large framework investment, run these — each is ~1 day to a few days once a
vanilla AOSP image boots (Phase 0, already proven possible; stock OS now runs on
`Athena_Dev` emulator):

1. **Integrity probe (ATLAS):** build two images of the same AOSP tag — userdebug/unlocked
   vs. (if a Pixel is on hand) user/relocked-custom-key. Run the Play Integrity API checker;
   record `BASIC`/`DEVICE`/`STRONG` bits on each.
2. **Real-app smoke matrix (ATLAS):** Uber, a food app, GPay/PhonePe (UPI), 2–3 banks,
   Gmail, Chrome, Netflix → record installs / launches / logs-in / completes-core-task /
   renders-or-black.
3. **Secure-display capture test (IRIS):** create a `VIRTUAL_DISPLAY_FLAG_SECURE` display,
   confirm a FLAG_SECURE banking screen captures (not black), and confirm a Widevine clip
   comes back black → validates the scope split.
4. **Keep-resumed experiment (ECHO):** baseline (unpatched) vs. minimal patch — launch a
   non-DRM video on an off-screen `OWN_FOCUS` virtual display, screen off; success =
   `dumpsys` shows RESUMED + ImageReader frame timestamps keep advancing ≥60 s. Then stress
   with a focus-sensitive app/game to size the self-pause tail.

**Decision gate:** if the relocked-Pixel image earns `DEVICE_INTEGRITY` and the Tier-1+Tier-2
app set works, AND the keep-resumed patch holds video off-screen → **full GO** for Phase 2+.
If even relocked can't clear payments → lock scope to **Tier-1 + web fallbacks** and revise
the PRD success metrics before investing further.

---

## Action items for the PRD

1. Replace "operate **ANY** Android application" with a **tiered, maintained compatibility
   matrix** (Tier 1/2/3 as above).
2. Add a **hardware requirement**: Pixel-class device, relocked bootloader with custom AVB
   keys; unlocked images are dev-only.
3. Mark **DRM (Widevine L1) video visual automation as out of scope**; handle such apps via
   control-without-pixels or web, or exclude.
4. Add a **black-frame / secure-frame runtime detector** so Layer 2 degrades gracefully.
5. Sequence: **Phase 0 (boot vanilla — emulator proven) → Phase 1 integrity+capture probes →
   Phase 2 keep-resumed patch** before committing to the full workspace-manager build.

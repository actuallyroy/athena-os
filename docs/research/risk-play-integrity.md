# RISK #1 — Play Integrity / Hardware Attestation on a Custom AOSP Build

**Worker 1 research note.** Assesses whether Athena's custom, unlocked-bootloader
AOSP fork can run the PRD's target apps, and what to do about it.

**Verdict (TL;DR):** "Operate **ANY** app" is **not** realistic on a self-built
userdebug image with an unlocked bootloader. A large, *known* subset will refuse to
run or degrade — concentrated in payments (UPI/GPay), banking, and some ride-hailing.
Most everyday apps (Gmail, browsers, Uber/Lyft in many cases, Netflix at SD) tolerate
failed integrity. Athena must **plan around a tiered app list**, and the single most
viable mitigation is a **re-locked bootloader with custom AVB keys on a Pixel** (the
GrapheneOS model), which buys back `MEETS_DEVICE_INTEGRITY` but never `STRONG`.
**Confidence: High** on the failure mechanism and category impact; **Medium** on
exact per-app behavior (it changes constantly and is app/region-specific).

---

## 1. What Play Integrity checks, and what fails

Play Integrity (the SafetyNet replacement, fully migrated and made *stricter by default*
as of May 2025 / Google I/O 2025) returns three nested `deviceIntegrity` verdicts:

| Verdict | Means | Our self-built unlocked image |
|---|---|---|
| `MEETS_BASIC_INTEGRITY` | A real Android device, app from a recognized source, basic checks pass. Software-signal based. | **May pass** sometimes; not guaranteed. Easiest to satisfy. |
| `MEETS_DEVICE_INTEGRITY` | A genuine Android-powered device, **Play Protect certified**, **verified boot in a good state** (locked bootloader / valid root of trust). | **FAILS** — unlocked bootloader = verified boot is RED/ORANGE, device not Play-certified. This is the verdict most apps gate on. |
| `MEETS_STRONG_INTEGRITY` | `DEVICE_INTEGRITY` **+ hardware-backed TEE attestation** (Titan M / KeyMint / StrongBox) signing a statement that the bootloader is locked, **+** security patches within ~1 year (Android 13+). | **NEVER passes.** The TEE will not sign a "locked bootloader" claim when the bootloader is unlocked. Cryptographically impossible to forge at that layer. |

**Why an unlocked-bootloader / userdebug build fails:**
- **Unlocked bootloader** → Android Verified Boot (AVB) device state is not `GREEN/LOCKED`;
  the hardware root-of-trust attestation reflects this and cannot be spoofed in the TEE.
- **Self-signed, non-Google build** → the device is not on Google's **Play Protect
  certified** allowlist (CTS profile / device registration). Even with a *locked*
  bootloader, an unregistered custom build is not certified.
- **`userdebug` build type** → `ro.build.type=userdebug`, `ro.debuggable=1`, `adb root`,
  test-keys. These are explicit software red flags; many apps refuse on `userdebug`/
  test-keys alone, independent of bootloader state.

**Implication for Athena's architecture:** Layer 2 ships as a privileged system app
signed with the platform key (PRD §3.8). That is fine for *our* permissions, but it does
**nothing** for third-party apps' integrity checks — those query Google's servers about
the *device*, not about us.

---

## 2. Which PRD target categories actually break

Behavior is a spectrum from "hard refuse" to "fully tolerant." Based on the large
GrapheneOS/custom-ROM body of evidence (a useful proxy — but note GrapheneOS does *better*
than us because it re-locks with custom keys; see §3):

| Category (PRD) | Typical behavior on custom/unlocked | Severity |
|---|---|---|
| **UPI / payments (GPay, PhonePe, Paytm)** | **Hard refuse.** NPCI/UPI rules + Google Pay enforce `DEVICE_INTEGRITY`; GPay payments commonly fail with integrity errors even on relocked custom ROMs. UPI registration (SMS/SIM-binding + integrity) frequently won't complete. | **Blocker** |
| **Banking apps** | **Mixed → many refuse.** A meaningful minority do aggressive `DEVICE_INTEGRITY`/root checks and refuse outright; some (esp. in India) also use RASP tooling. Many *do* work, especially if they only need basic integrity. Highly per-bank. | **High** |
| **Ride-hailing (Uber, Lyft, Ola)** | **Mostly tolerant.** Uber/Lyft generally run on custom ROMs without workarounds. Payment *inside* the app may degrade if it routes through a wallet that checks integrity. | **Low–Medium** |
| **Food delivery (DoorDash, Swiggy, Zomato)** | **Mostly tolerant** for browsing/ordering; risk concentrated at the in-app payment step. | **Low–Medium** |
| **Gmail / Google apps** | **Tolerant.** Run fine; Google sign-in works if Play Services present. May nag about uncertified device but functions. | **Low** |
| **Browsers (Chrome/others)** | **Fully tolerant.** No integrity gate. | **None** |
| **Streaming (Netflix, etc.)** | **Runs, degrades.** Installs/plays but **Widevine drops to L3 → SD only**; also intersects RISK #2 (`FLAG_SECURE` → black frames on virtual displays). | **Medium** |

**Pattern:** the gate is *payments and identity*, not the app category per se. Anything
that moves money or proves "who+what device" tends to enforce `DEVICE_INTEGRITY`.
Everything else mostly tolerates a failed verdict.

---

## 3. Mitigation options and how fragile each is

| Option | What it buys | Fragility / honest verdict |
|---|---|---|
| **A. `user` build instead of `userdebug`** | Removes the `ro.debuggable`/test-keys software red flags. **Necessary but not sufficient.** | **Low effort, must-do for any prod image.** Does NOT fix bootloader/attestation. We lose `adb root` and easy debugging — keep a separate userdebug image for dev. |
| **B. Sign with private release keys** | Real release-keys instead of AOSP test-keys. Required alongside (A). | **Must-do.** Still not Play-certified; still fails `DEVICE_INTEGRITY`. |
| **C. Re-lock bootloader with custom AVB keys (Pixel `avb_custom_key`)** — the **GrapheneOS model** | Verified boot returns to a LOCKED/good state with *our* root of trust. On Pixels this lets the device earn **`MEETS_DEVICE_INTEGRITY`** and hardware key attestation works. | **The single best real option.** GrapheneOS proves it works: it passes BASIC + DEVICE integrity (never STRONG). **But:** requires Pixel-class hardware that supports `fastboot flash avb_custom_key` + re-locking with custom keys (most non-Pixel devices can't), a rock-solid signed-OTA pipeline (see `avbroot`), and **Google still must treat the build as certified** for some apps. Loses the dev convenience of an unlocked device. This is the path if Athena wants serious app coverage. |
| **D. Google device registration / Play Protect certification** | Gets the device on Google's certified allowlist → unlocks full `DEVICE_INTEGRITY` for everyone. | **Effectively closed to us.** Certification (CDD/CTS + commercial agreement) is for OEMs shipping at scale, not a forked research OS. Don't plan on it. |
| **E. Keystore/Keymaster spoofing (TrickyStore + AOSP keybox, "Play Integrity Fix" modules)** | Feeds apps a leaked/valid keybox to fake attestation → can pass DEVICE and sometimes STRONG. | **Cat-and-mouse, do not build the product on it.** Google revokes leaked keyboxes; the public AOSP keybox only yields BASIC. Breaks on every Play Services update; ToS-violating; a maintenance sinkhole. Useful only as a *temporary test crutch*, never a shipped dependency. |
| **F. Web fallbacks** | Use the mobile web version where the native app refuses (banking web, some payments). | **Reliable where it exists**, and aligns with Athena being a browser-capable agent. Doesn't help apps with no usable web flow (most UPI). |

**Key nuance discovered:** A *re-locked custom-key build on a Pixel* (Option C) is
categorically different from an *unlocked* build. The PRD currently assumes "unlocked
bootloader" (§5.1) — that maximally fails integrity. Moving to the GrapheneOS-style
relocked model is the difference between "almost nothing payment-related works" and
"DEVICE_INTEGRITY passes and the long tail of banking/payment apps becomes negotiable."

---

## 4. Bottom line + Phase 1 validation test

**Is "operate ANY app" realistic?** **No.** Plan around a **tiered app list**:
- **Tier 1 — works now (even unlocked):** browsers, Gmail/Google apps, ride-hailing
  and food-delivery browsing, social/media, most utilities. Target these for the demo.
- **Tier 2 — works only with relock+custom-key (Option C) on Pixel, app-by-app:** many
  banking apps, in-app payment steps.
- **Tier 3 — likely never on a custom OS:** UPI payment apps (GPay/PhonePe UPI),
  hardest banking apps with RASP, STRONG-integrity-gated and DRM-HD content. Use web
  fallbacks or declare out of scope.

Athena should **explicitly drop "ANY app"** from the success criteria and replace it with
a measured, maintained compatibility matrix — exactly as GrapheneOS does.

### Recommended Phase 1 validation test (cheap, high-information)
Run this **before** any framework work, on the signed test app from the plan's Phase 1:

1. **Build two images** of the *same* AOSP tag: one `userdebug` (unlocked) and, if a
   Pixel is available, one `user` re-locked with custom AVB keys (Option C). This isolates
   how much relocking buys.
2. **Integrity probe:** integrate the **Play Integrity API** (or the community
   "Play Integrity API Checker" app) and record the exact verdict bits
   (`BASIC` / `DEVICE` / `STRONG`, plus `appRecognitionVerdict` and
   `accountDetails`) on each image. This is the ground-truth signal.
3. **Real-app smoke matrix:** install the PRD's named targets — Uber, a food-delivery
   app, GPay/PhonePe (UPI), 2–3 representative banks, Gmail, Chrome, Netflix — and record
   for each: *installs?* / *launches?* / *logs in?* / *completes a payment or core task?* /
   *renders on a virtual display or black (ties to RISK #2)?*
4. **Decision gate:** if the relocked-Pixel image earns `MEETS_DEVICE_INTEGRITY` and
   ≥ the Tier-1+Tier-2 set works, the project is viable on Pixel hardware. If even relocked
   can't clear payments/banking, lock the scope to Tier-1 + web fallbacks and tell the PRD
   so before investing in Phase 2+.

**This test is ~1 day of work** once Phase 0 boots, and it is the gate referenced in the
plan's §6.3 ("If Phase 1 + the Play-Integrity check pass, the project is viable").

---

## Sources
- [Integrity verdicts | Android Developers](https://developer.android.com/google/play/integrity/verdicts)
- [Google Play's hardware attestation change — Android Authority](https://www.androidauthority.com/google-play-integrity-hardware-attestation-3561592/)
- [Play Integrity could lock out banking apps — Beebom](https://beebom.com/google-play-integrity-lock-out-banking-apps-android/)
- [Play Integrity API — Wikipedia](https://en.wikipedia.org/wiki/Play_Integrity_API)
- [GrapheneOS Attestation compatibility guide](https://grapheneos.org/articles/attestation-compatibility-guide)
- [GrapheneOS forum — Play Integrity MEETS_DEVICE_INTEGRITY](https://discuss.grapheneos.org/d/18118-play-integrity-meets-device-integrity)
- [PrivSec — Banking app compatibility with GrapheneOS](https://privsec.dev/posts/android/banking-applications-compatibility-with-grapheneos/)
- [PrivSec-dev/banking-apps-compat-report (GitHub)](https://github.com/PrivSec-dev/banking-apps-compat-report)
- [Device state | Android Open Source Project (AVB / locked-unlocked)](https://source.android.com/docs/security/features/verifiedboot/device-state)
- [avbroot — re-sign OTAs with custom AVB keys (GitHub)](https://github.com/chenxiaolong/avbroot)

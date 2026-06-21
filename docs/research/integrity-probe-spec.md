# Integrity Probe Harness — Spec

**Worker ATLAS.** Implements MUSE idea #4 (`ideas-round-1.md`). The Go/No-Go data gate
(SYNTHESIS gates #1/#2): does the addressable market collapse to **Tier-1 only**, or does a
relocked Pixel buy back **Tier-1+2**? Two instruments:

- **A. Integrity probe** — records the three Play Integrity device verdict bits
  (`BASIC` / `DEVICE` / `STRONG`) plus `appRecognitionVerdict` / `accountDetails`, on each
  image under test.
- **B. Real-app smoke matrix** — install / launch / login / core-task / render-or-black for
  the PRD's named targets.

> **Run-now reality check:** the live target `emulator-5556` is a **stock Google-APIs
> emulator** — it ships the *Google APIs* (Maps, account stubs) but **NOT full Play
> Services / Play Store (GMS)**. The Play Integrity API requires GMS and a Play-recognized
> app, so on `-5556` the device verdicts will come back **empty/UNEVALUATED or error**, not
> a real `MEETS_*`. That makes `-5556` useful for **harness plumbing + matrix dry-runs**,
> not for ground-truth verdicts. See §4 for exactly what is and isn't runnable today.

---

## A. Integrity probe

### A.1 What we capture
Play Integrity's Standard/Classic request returns a token; decoded server-side it yields:

| Field | Values we record |
|---|---|
| `deviceIntegrity.deviceRecognitionVerdict` | set membership of `MEETS_BASIC_INTEGRITY`, `MEETS_DEVICE_INTEGRITY`, `MEETS_STRONG_INTEGRITY` (the three bits) |
| `appIntegrity.appRecognitionVerdict` | `PLAY_RECOGNIZED` / `UNRECOGNIZED_VERSION` / `UNEVALUATED` |
| `accountDetails.appLicensingVerdict` | `LICENSED` / `UNLICENSED` / `UNEVALUATED` |
| `appIntegrity.packageName`, `certificateSha256Digest`, `requestDetails.nonce`, timestamp | provenance, replay-guard |

### A.2 Tool of record
Use the community **"Play Integrity API Checker"** APK (gold standard for this; shows all
three bits in-app) as the **primary** probe — zero backend to stand up. Cross-check with a
**minimal self-signed probe APK** for two reasons: (1) the public checker is `PLAY_RECOGNIZED`
because it's distributed via Play, which inflates `appRecognitionVerdict` vs our own
self-signed Athena builds; (2) we want to see what a *non-Play* app (our actual situation)
gets. The self-probe needs the standard Play Integrity request flow + a tiny token-decode
endpoint (decode with Google's Playintegrity API or offline with the project's keys).

### A.3 Procedure (per image)
```bash
ADB="adb -s $SERIAL"
$ADB install -r PlayIntegrityChecker.apk
$ADB shell monkey -p <checker.pkg> 1   # launch
# tap "Check" in-app; screenshot the three verdicts:
$ADB exec-out screencap -p > out/integrity_${IMG}.png
# also self-probe APK:
$ADB install -r AthenaIntegrityProbe.apk
$ADB shell am start -n com.athena.integrityprobe/.MainActivity
$ADB logcat -d -s AthenaProbe > out/integrity_${IMG}.log   # logs decoded JSON
```
Record into the results table (§3): the verdict-bit set, plus `appRecognitionVerdict` and
`appLicensingVerdict`, for **both** the checker and the self-probe.

### A.4 Images under test
| Image | Expected device verdict | Where it runs |
|---|---|---|
| `emulator-5556` (stock Google-APIs, **no GMS**) | **empty / error** — probe can't evaluate (no Play Services) | runs **now**, plumbing only |
| Stock Pixel, **locked**, certified (control) | BASIC + DEVICE (+ STRONG) | needs a real Pixel |
| Athena **unlocked / userdebug** build | likely none, or BASIC at best | needs Athena image on a Pixel |
| Athena **relocked + custom AVB key** (GrapheneOS model) | BASIC + DEVICE, **never STRONG** | needs relocked Pixel — the decisive datapoint |

---

## B. Real-app smoke matrix

### B.1 Apps × checks
For each app record 5 outcomes: **Install? · Launch? · Login? · Core-task? · Render or BLACK?**
(the last ties to RISK #2 / IRIS's secure-surface work — does the app's main/payment screen
capture, or come back black on a virtual display).

| App | Core-task probed | Integrity sensitivity (expected) |
|---|---|---|
| **Uber** (ride-hailing) | request a ride to estimate screen | Low — usually tolerant |
| **Food** (Swiggy/DoorDash) | add to cart → reach payment step | Low for browse, risk at pay |
| **UPI** (GPay/PhonePe) | complete SIM-bind + a ₹1 payment | **Blocker** — hard-refuses w/o DEVICE |
| **Bank A/B/C** (2–3) | login + view balance + a transfer screen | Mixed — per-bank; some RASP-refuse |
| **Gmail** | sign in, load inbox | Low — tolerant, may nag |
| **Chrome** | load a page | None |
| **Netflix** | play a title; note **SD vs HD** (Widevine L1/L3) | Render-OK but DRM → L3/SD, HD frames black |

### B.2 Procedure (per app, per image)
```bash
$ADB install -r app.apk         # or note "Play Store install" if only via store
$ADB shell monkey -p <pkg> 1    # launch; watch for immediate integrity-refusal dialog
# drive login + core task (manual or via uiautomator for the scripted set)
$ADB exec-out screencap -p > out/${app}_${IMG}_screen.png
# render-or-black check (when an Athena virtual display exists, IRIS harness):
#   capture the ImageReader frame and run the §B.3 black-frame heuristic
$ADB logcat -d | grep -iE 'integrity|attestation|rooted|SafetyNet' > out/${app}_${IMG}.log
```

### B.3 Render-or-black check
Reuse MUSE idea #3 black-frame heuristic: a frame is "BLACK" if a center region is
near-zero entropy / all-black. On the stock emulator there is no Athena virtual display, so
this column is **N/A until the Phase-1 capture harness exists** (IRIS) — on `-5556` we can
only record on-physical-display render, not the virtual-display capture result.

### B.4 Results table (fill per image)
```
app    | install | launch | login | core-task | render/black | notes(verdict-driven?)
-------+---------+--------+-------+-----------+--------------+-----------------------
uber   |         |        |       |           |              |
food   |         |        |       |           |              |
upi    |         |        |       |           |              |
bankA  |         |        |       |           |              |
...
```

---

## 3. Decision gate
- If **relocked Pixel** earns `MEETS_DEVICE_INTEGRITY` **and** ≥ the Tier-1+Tier-2 set
  passes core-task → **project viable on Pixel**, PRD scope = Tier-1+2.
- If even relocked can't clear payments/UPI → **lock scope to Tier-1 + web fallbacks** and
  feed that to the PRD rewrite *before* Phase-2 lifecycle work is funded.
- `emulator-5556` cannot move this gate by itself (no GMS) — it de-risks the *harness*, not
  the verdict.

---

## 4. What runs against `emulator-5556` RIGHT NOW vs needs a Pixel

| Capability | `emulator-5556` (stock, Google-APIs, **no full GMS**) | Needs real / relocked Pixel |
|---|---|---|
| Install/launch APKs, adb scripting, screenshots, logcat scraping | ✅ runs now — full harness plumbing & matrix dry-run | — |
| Drive login/core-task for **non-integrity** apps (Chrome, and any APK installable without Play) | ✅ partial — sideload-installable apps only | apps that *require* Play Store install |
| **Play Integrity verdict bits (A)** | ❌ **no GMS → empty/UNEVALUATED/error**, not real `MEETS_*` | ✅ requires GMS; real bits only on a Play-certified locked Pixel + Athena unlocked + Athena relocked |
| UPI / most banking / Play-only apps login+core-task | ❌ won't meaningfully run (need GMS + DEVICE integrity) | ✅ |
| **Render-or-black** (virtual-display capture) | ❌ N/A — no Athena virtual display on stock emulator | ✅ needs the Phase-1 capture harness (IRIS) on the Athena image |
| Netflix HD vs SD (Widevine level) | ⚠️ emulator is L3 anyway — not representative | ✅ real device for L1/L3 truth |

**Bottom line for today:** use `-5556` to **build and shake out the scripts** (install/launch/
screenshot/logcat loop, results-table generator, self-probe APK decode path) so the harness is
turnkey the moment an Athena image boots on a Pixel. **Do not** report any verdict from `-5556`
as ground truth — flag every `-5556` integrity cell as "no-GMS, plumbing only."

---

## 5. Deliverables
1. `tools/integrity/run-probe.sh` — wraps §A.3 for a given `$SERIAL` + image label.
2. `tools/integrity/run-matrix.sh` — wraps §B.2 over the app list, emits the §B.4 table.
3. `AthenaIntegrityProbe.apk` — self-signed probe (real non-Play `appRecognitionVerdict`).
4. `out/` — per-image screenshots, logs, and the filled results tables.
5. One-page Go/No-Go summary feeding the PRD rewrite.

Effort: ~1 day to wire the scripts against `-5556`; ~1 day per real image once a Pixel +
Athena build exist. Matches MUSE's "S" estimate.

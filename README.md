# Polar ECG Clinical

Clinical-grade Polar H10 electrophysiology & cardiology diagnostic workstation for Android (Kotlin + Jetpack Compose).

Features real-time BLE streaming, 24/7 Holter recording, extrasystole detection (VEB/SVEB couplets, bigeminy), P-Q-R-S-T wave analysis, HRV, and EDR. See `APP_FEATURES_AND_TESTING_GUIDE.md` for the full feature list and testing instructions.

## Run Locally

**Prerequisites:** Android Studio

1. Open Android Studio and select **Open** on this project directory.
2. Allow Android Studio to fix any incompatibilities while importing.
3. Create `.env` in the project root with `GEMINI_API_KEY` (see `.env.example`).
4. Run the app on an emulator or a physical device with a Polar H10 sensor.

## Version Notes

- **v1.8.1**
  - **Long-term trends** — Day / Week trends card in Recordings tracking resting heart rate, HRV (SDNN), and ectopic beat counts (PAC + PVC) across saved sessions.
  - **EDF export** — streaming European Data Format (`.edf`) exporter from Holter Report and Saved Recordings (via system file picker) so external ECG viewers like EDFbrowser can inspect waveforms and cross-check beat detection.
  - **Pre-recording signal check** — live strap-contact and waveform preview dialog before starting a recording, showing clear guidance ("Strap is good" vs "Moisten the electrodes").
  - **Guided breathing with live HRV** — animated breath pacer in HRV Metrics (Coherence 5.5/5.5, Calm 4-2-6, Box 4-4-4-4) paired with live HR, rolling RMSSD, and HR swing readout.
  - **Heart rate recovery (HRR)** — live post-exercise recovery test in Activity measuring peak HR, 1-minute drop (HRR1), and 2-minute drop (HRR2).
  - **Sleep summary card** — overnight/rest summary card in Holter Report showing lowest HR, overnight HRV, pauses, and body-position estimates derived from Polar H10 accelerometer data.
  - All new automated metrics are clearly labeled as estimates/trends only (not clinician-reviewed).

- **v1.7**
  - **Rounded dark glass-inspired UI** — dark graphite surfaces, orange accent, 18.dp rounded corners, icon-only single-line snapshot actions (Inspect / Export PDF / Remove FP), dark gradient heart launcher icon, and working Remove FP directly from the live screen.
  - **Crash-safe recording fixes** — failed Room chunk writes now restore unpersisted samples in chronological order and surface a warning instead of silently dropping them; `stopRecording` closes ingestion before the final flush so the last samples cannot be stranded in memory; final analysis/summary errors no longer leave a session stuck in `RECORDING`.

- **v1.6**
  - **Clean PMD shutdown on disconnect** — explicitly stop ECG and ACC PMD measurements before closing the GATT link, with a 300 ms settle, so the H10 releases its streaming state and notifications tear down without `GATT_FAILURE 257` / `ERROR_ALREADY_IN_STATE` on the next connect.

- **v1.5**
  - **Live-hardware reconnect fix** — increased post-disconnect BLE settle delay to 2.5 s so Android finishes closing the old GATT link before reconnecting (fixes status `257`/`133` connect-then-disconnect drops).
  - **Stale PMD stream cleanup** — when the H10 returns `ERROR_ALREADY_IN_STATE`, explicitly send `STOP_MEASUREMENT(ECG)`, settle 350 ms, and retry the stream once in the same job (fixes ECG silence when another phone/app holds the PMD stream).
  - Properly rethrow coroutine cancellation instead of logging it as an ECG/ACC stream error.

- **v1.4**
  - **Stale-callback and reconnect-loop guards** — generation-based `ConnectionSessionGuard` rejects late `deviceConnected`/`deviceDisconnected` callbacks from superseded sessions, plus a 450 ms reconnect settle delay and single-flight recovery watchdog.
  - **Single PMD streaming master** — Polar ECG streaming starts strictly before ACC (deferred until the first real ECG frame), with gentle retry backoff for slow PMD negotiation when another app/phone shares the H10; stale PMD state errors no longer trigger a default-settings retry storm.
  - **Strict driver mutual exclusion** — `BleDriverCoordinator` cancels the native fallback as soon as the Polar SDK starts connecting, and waits 2.5 s before handing connection ownership back after a native fallback drop.
  - Added 9 pure-Kotlin connection-policy regression tests (66 total unit tests).

- **v1.3**
  - **Polar H10 connect-then-disconnect fix** — upgraded the official Polar BLE SDK to 9.1.0 (minSdk 26) and replaced the legacy RxJava wrapper with the SDK 9 coroutine/Flow APIs and typed disconnect diagnostics.
  - **Single connection owner** — the SDK's built-in automatic reconnection now owns brief RF drops; our recovery watchdog only runs after the SDK closes a session, and the native GATT fallback runs strictly one at a time with a cooldown so the two drivers never contend for the H10.
  - **Stable ECG streaming** — selects one concrete ECG setting from the device's available settings (the previous code passed multi-valued options), starts streams idempotently once per connection, and no longer forcibly disconnects BLE when a stream stalls; instead it retries once and shows an actionable diagnostic.
  - If another phone is also connected to the same H10, enable **2 receiving BLE devices** in Polar Flow/Beat; if pairing fails, forget the H10 in Android Bluetooth settings, wear the strap, and pair again.

- **v1.2**
  - **Dark Mode toggle** in Advanced Settings (light clinical high-contrast theme remains the default; choice is saved across restarts).
  - **Persistent Live ECG Tools settings** — `60s (6 Rows)` / `Single Sweep`, sweep speed, gain, and calipers stay as set across tab switches and app restarts.
  - **Manual False-Positive (FP) removal** — use **Remove FP** on any captured arrhythmia snapshot (live monitor, snapshot list, or Holter report) to exclude that result from lists, counts, beat annotations, and reports; removed items can be reviewed and restored.

## Version Publishing (`OC-PC` branch)

Every version of the AI Studio export is published to the `OC-PC` branch of `He-maxed/Polar-APP`. The GitHub Actions workflow (`.github/workflows/build-apk.yml`) builds a debug APK on every push and publishes it to GitHub Releases; pushing a `v*` tag creates a versioned release with the APK attached.

From PowerShell in the project root:

```powershell
.\scripts\publish-version.ps1
```

The script increments `versionCode` and `versionName` in `app/build.gradle.kts`, commits the current export to `OC-PC`, pushes the branch, and pushes a matching `v<versionName>` tag. Pass `-VersionName` / `-VersionCode` to choose explicit values, or `-DryRun` to preview without pushing.

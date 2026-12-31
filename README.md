# Polar ECG Clinical

Clinical-grade Polar H10 electrophysiology & cardiology diagnostic workstation for Android, built with Google AI Studio (Kotlin + Jetpack Compose).

Features real-time BLE streaming, 24/7 Holter recording, extrasystole detection (VEB/SVEB couplets, bigeminy), P-Q-R-S-T wave analysis, HRV, and EDR. See `APP_FEATURES_AND_TESTING_GUIDE.md` for the full feature list and testing instructions.

## Run Locally

**Prerequisites:** Android Studio

1. Open Android Studio and select **Open** on this project directory.
2. Allow Android Studio to fix any incompatibilities while importing.
3. Create `.env` in the project root with `GEMINI_API_KEY` (see `.env.example`).
4. Run the app on an emulator or a physical device with a Polar H10 sensor.

## Version Notes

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

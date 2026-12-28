# Polar ECG Clinical — Complete Features, Navigation, Screenshots & Automated Testing Guide

> **Purpose:** Reference specification for building an automated agent to test **functional correctness**, **navigation/routing**, **real-telemetry integrity**, **accessibility**, and **user-friendliness (UX)** across every screen, dialog, control, and background feature of the app.  
> **Note:** No application source files were modified to produce this document.

---

## 1. App Identity & Environment

| Property | Value |
|---|---|
| **App Title** | `Polar ECG Clinical` |
| **Application ID** | `com.aistudio.polarecg.h10med` |
| **Namespace / Package** | `com.example` |
| **Development URL** | `https://ais-dev-ptldzmxy7ewhkrftqu7mih-944794284510.asia-southeast1.run.app` |
| **Shared URL** | `https://ais-pre-ptldzmxy7ewhkrftqu7mih-944794284510.asia-southeast1.run.app` |
| **Hardware Sensor** | Polar H10 Chest Strap (BLE — 130 Hz single-lead ECG, real HR/RR, real ACC accelerometer stream, battery level) |
| **Data Integrity Rule** | **100% real telemetry only.** When disconnected or lacking sufficient cycles, UI metrics show `-`, `N/A`, or `Data unavailable` — never synthetic ECG waveforms or fabricated counts. |
| **Background Model** | Foreground Service (`connectedDevice` + `WAKE_LOCK`) + optional Root/KernelSU/Magisk keep-alive guard (never auto-prompted on launch). |

---

## 2. Existing Screenshots & Visual Assets in Repository

Only **two** visual assets currently exist in the repository:

| Asset Path | Type | Description |
|---|---|---|
| `app/src/test/screenshots/greeting.png` | PNG | Template screenshot from `GreetingScreenshotTest` (not a full multi-screen UI gallery). |
| `public/assets/aistudio/Holter_Report_20261207_160309_d8da1081.pdf` | PDF (6 pages) | Reference/uploaded Holter report PDF showing the target clinical report layout (summary page, HR trend & hourly table, calibrated ECG lead strip snapshots). |

> **Important for Test Agent:** Per-screen UI screenshots (`Live ECG`, `Analysis`, `Holter Report`, dialogs, etc.) are **not pre-committed** in the repo. Use **Section 8 (Screenshot Capture Checklist)** below to instruct your testing agent which screens, states, and dialogs to capture during automated runs.

---

## 3. Navigation Architecture & Routing Map

Navigation is driven by the `AppTab` enum in `MainViewModel.kt`. Two primary top-level modes (`Live ECG Stream` vs. `Analysis & Holter`) separate real-time acquisition from retrospective review.

```text
Persistent Shell (MainActivity.kt)
├── ClinicalTopBar (always visible)
│   ├── Corner REC / STOP Button  ───▶ Starts recording immediately
│   │                                  └─ While recording: opens Stop Recording Confirmation Dialog
│   ├── Bluetooth Action Button   ───▶ Connect / Scanning / Connecting / Disconnect
│   │                                  └─ While Connected: opens Disconnect Confirmation Dialog
│   ├── Recordings Shortcut       ───▶ AppTab.SAVED_RECORDINGS
│   ├── Analyze Shortcut          ───▶ Runs analyzeFromBeginning() ─▶ AppTab.ECG_STRIP
│   ├── Survival Guard Button     ───▶ Opens PermissionsGuardDialog
│   └── Telemetry Status Pill     ───▶ Battery (%), Live HR (bpm), Recording timer
│
├── Top Mode Switcher (TabRow)
│   ├── Live ECG Stream (top_mode_live)     ───▶ AppTab.LIVE_OSCILLOSCOPE
│   └── Analysis & Holter (top_mode_analysis) ───▶ AppTab.PERIODIC (stays active on all non-live tabs)
│
├── Active Screen Content (9 AppTab Destinations)
│   ├── AppTab.LIVE_OSCILLOSCOPE    [Live ECG stream, 60s 6-row, freeze calipers, symptom snippet, recent snapshots]
│   ├── AppTab.PERIODIC             [Analysis hub: source toggle, SVEB/VEB stats, HR trend, ST chart, sub-feature nav]
│   │   ├── AppTab.ECG_STRIP        [Full-length ECG strip reviewer, single/6-row, timeline scrubber, gain/zoom/step]
│   │   ├── AppTab.HOLTER_REPORT    [Clinical Holter report, PDF share/save, key snapshots]
│   │   ├── AppTab.ARRHYTHMIA_SNAPSHOTS [Captured PVC/PAC/SVT/Multiples/Other lead strips + PDF export]
│   │   ├── AppTab.WAVES            [P-QRS-T wave morphology & interval analysis with clinical info dialogs]
│   │   ├── AppTab.HRV              [HRV time-domain & autonomic metrics]
│   │   └── AppTab.ACTIVITY         [Accelerometer-derived physical activity & movement analysis]
│   └── AppTab.SAVED_RECORDINGS     [Saved session list, Holter/<YYYY-MM-DD>/ CSV export, load report, delete confirm]
│
├── Bottom Navigation Bar (ClinicalBottomNavigation.kt)
│   ├── Live ECG (tab_live)          ───▶ AppTab.LIVE_OSCILLOSCOPE
│   ├── Analysis (tab_analyze)       ───▶ AppTab.PERIODIC (also highlighted for HRV, ACTIVITY, WAVES, ARRHYTHMIA_SNAPSHOTS)
│   ├── ECG Strip (tab_ecg)          ───▶ AppTab.ECG_STRIP
│   ├── Holter (tab_holter_report)   ───▶ AppTab.HOLTER_REPORT
│   └── Recordings (tab_saved)       ───▶ AppTab.SAVED_RECORDINGS
│
└── Modal Dialogs
    ├── PermissionsGuardDialog               (from topbar_btn_permissions_guard)
    ├── Stop Recording Confirmation Dialog   (from topbar_corner_rec_btn while recording)
    ├── Disconnect Confirmation Dialog       (from topbar_btn_bluetooth while Connected)
    ├── Delete Session Confirmation Dialog   (from btn_delete_session_<id> in Saved Recordings)
    └── ArrhythmiaSnapshotInspectorDialog    (from tapping any snapshot card/inspect button)
```

---

## 4. Complete Feature Inventory & How to Access Every Feature

### 4.1 Global Persistent Controls (`ClinicalTopBar`)
Always visible on every screen.
- **Connection & Status Subtitle:** Displays current BLE connection status, recording state, and live signal quality summary.
- **REC / STOP Recording (`topbar_corner_rec_btn`):**
  - When idle: starts continuous recording immediately.
  - When recording: opens **Stop Recording Confirmation Dialog** (`dialog_confirm_stop_rec` to stop & save, `dialog_cancel_stop_rec` to keep recording).
- **Bluetooth Control (`topbar_btn_bluetooth`):**
  - Label adapts by state (`Connect` / `Scanning` / `Connecting` / `Disconnect`).
  - While `Connected`, tapping opens **Disconnect Confirmation Dialog** (`dialog_confirm_disconnect`, `dialog_cancel_disconnect`) to prevent accidental termination.
- **Recordings Shortcut (`topbar_btn_recordings`):** Jumps directly to `AppTab.SAVED_RECORDINGS`.
- **Analyze Shortcut (`topbar_btn_analyze`):** Runs `viewModel.analyzeFromBeginning()` and opens `AppTab.ECG_STRIP`.
- **Survival Guard (`topbar_btn_permissions_guard`):** Shows `Guard OK` or `Guard Perms`; opens `PermissionsGuardDialog`.
- **Live Telemetry Pill:** Shows `Battery: N/A` (or real `%`), `- bpm` (or live HR), and `-` (or active recording duration).

---

### 4.2 Permissions & Background Survival (`PermissionsGuardDialog`)
- **How to access:** Tap `Guard OK` / `Guard Perms` (`topbar_btn_permissions_guard`) in the top bar.
- **Features:**
  1. **Bluetooth Permissions (`btn_perm_bluetooth`):** Requests `BLUETOOTH_SCAN` & `BLUETOOTH_CONNECT` on Android 12+ (API 31+), or `ACCESS_FINE_LOCATION` on Android 11 and below.
  2. **Notifications Permission (`btn_perm_notification`):** Requests `POST_NOTIFICATIONS` on Android 13+ (API 33+) for the persistent foreground service notification.
  3. **Battery Optimization Exemption (`btn_perm_battery`):** Launches `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` to prevent Android Doze from killing BLE streaming.
  4. **Optional Root / KernelSU / Magisk Keep-Alive Guard:**
     - **Enable (`btn_perm_root_enable`)** / **Disable (`btn_perm_root_disable`)** via `RootKeepAliveManager`.
     - Never prompts automatically on app launch; only invoked explicitly by the user inside this dialog.
  5. **App System Settings (`btn_perm_app_settings`):** Deep-links to Android App Info screen for manual permission recovery.
  6. **Done (`btn_perm_done`):** Closes the dialog.

---

### 4.3 Live ECG Stream (`AppTab.LIVE_OSCILLOSCOPE`)
- **How to access:** Default launch screen, or tap `Live ECG Stream` (`top_mode_live`), or tap Bottom Nav `Live ECG` (`tab_live`).
- **Features & Controls:**
  1. **Permission Banner (`btn_live_grant_perms`):** Shown when Bluetooth/location permissions are missing.
  2. **Connection Controls:**
     - `btn_live_connect` — Initiates scan/connect to Polar H10 (also auto-rescans & reconnects if signal drops).
     - `btn_live_stop_scan` — Cancels active BLE scanning.
  3. **Signal Quality Banner (`banner_live_signal_quality`):** Real-time skin contact loss and motion artifact detection (`GOOD_CONTACT`, `POOR_SKIN_CONTACT`, `MOTION_ARTIFACT`, `UNKNOWN`).
  4. **Real-Time ECG Canvas (`RealtimeEcgCanvas` / `realtime_ecg_canvas`):**
     - Empty state text: `"N/A — Awaiting real ECG stream from Polar H10"`.
     - **Display Modes:**
       - `Single Sweep` (`chip_mode_sweep`) — 260.dp continuous strip with 1 mV calibration pulse.
       - `60s (6 Rows)` (`chip_mode_60s`) — 320.dp Holter-style 6 stacked rows of 10s each (`-50s` to `LIVE`).
     - **Sweep Speeds (Single Sweep mode):** `12.5 mm/s` (10s window), `25 mm/s` (5s window), `50 mm/s` (2.5s window). *(Note: no `testTag` on speed chips.)*
     - **Voltage Gains (Single Sweep mode):** `0.5x`, `1.0x`, `2.0x`. *(Note: no `testTag` on gain chips.)*
     - **Freeze / Resume (`btn_realtime_pause`):** Pauses live sweep and enables **interactive caliper crosshairs** (tap or drag on canvas to read voltage in `mV`).
  5. **Symptom Snippet Recorder:**
     - Trigger button: `btn_snippet_record`.
     - Displays 7 symptom chips (`chip_symptom_<symptom>`):
       - `Palpitations`
       - `Flutter / Skipped Beat`
       - `Dizziness / Presyncope`
       - `Chest Discomfort`
       - `Shortness of Breath`
       - `Fatigue`
       - `Routine Clinical Check`
     - Actions: `btn_confirm_save_snippet` (save tagged snippet) / `btn_cancel_snippet` (dismiss).
  6. **Recent Captured Snapshots Preview:**
     - Displays recent auto-captured arrhythmia lead strips.
     - Button `btn_live_open_all_snapshots` navigates to `AppTab.ARRHYTHMIA_SNAPSHOTS`.

---

### 4.4 Analysis & Holter Hub (`AppTab.PERIODIC`)
- **How to access:** Tap Top Mode `Analysis & Holter` (`top_mode_analysis`), or Bottom Nav `Analysis` (`tab_analyze`).
- **Features & Controls:**
  1. **Analysis Source Selector:**
     - `Current Session` (`chip_source_current`)
     - `Saved Recordings` (`chip_source_saved`) — navigates to `AppTab.SAVED_RECORDINGS`.
  2. **Clinical Sub-Navigation Actions:**
     - `Holter Report` (`btn_open_holter_report`) → `AppTab.HOLTER_REPORT`.
     - `Leads (<count>)` (`btn_open_snapshots`) → `AppTab.ARRHYTHMIA_SNAPSHOTS`.
  3. **Periodic Research Summary Card:**
     - Session timestamp, duration, and lead quality breakdown (`Lead Quality: Data unavailable` when unknown, or `% Clean • Contact-Loss • Artifact`).
     - Ectopy pills: `SVEB (PAC)`, `VEB (PVC)`, `Total` (displays `-` when no analyzed data).
     - `Extrapolated 24h Burden` (displays `Data unavailable` until >= 60s of analyzed data).
     - Primary button: `Inspect Full-Length ECG Strip` (`btn_inspect_full_strip`) → `AppTab.ECG_STRIP`.
  4. **Interactive Heart Rate Trend Chart (`main_hr_trend_chart`):**
     - Displays `Min / Avg / Max bpm` (`-` when empty).
     - Zoom chips: `15m`, `1h`, `4h`, `12h`, `24h`, `48h` (`chip_hr_zoom_15`, `chip_hr_zoom_60`, `chip_hr_zoom_240`, `chip_hr_zoom_720`, `chip_hr_zoom_1440`, `chip_hr_zoom_2880`).
     - Tap/drag directly on the chart canvas to scrub timestamp cursor.
  5. **Dedicated ST-Segment Deviation Chart (`card_st_segment_chart`):**
     - Strictly separated from arrhythmia tracking; plots `ST60` / `ST80` (µV at J+60ms & J+80ms). Shows `N/A` / `ST60: - • ST80: -` when empty.
  6. **Sub-Feature Navigation Row:**
     - `Waves` (`btn_wave_analysis`) → `AppTab.WAVES`.
     - `HRV Metrics` (`btn_hrv_analysis`) → `AppTab.HRV`.
     - `Activity` (`btn_activity_analysis`) → `AppTab.ACTIVITY`.
  7. **Clinical Findings Toggle (`btn_diagnostic`):**
     - Toggles visibility of the real clinical findings card (`Show Real Clinical Findings` / `Hide Real Clinical Findings`).
  8. **Detected Arrhythmias & Rhythm Events Card:**
     - Lists detected arrhythmia events (PVC, PAC, Couplet, Triplet, Bigeminy, Trigeminy, SVT/NS-SVT, NSVT/VT, AIVR, Pause, AFib suspect, Bradycardia) with filter chips and jump-to-strip links. *(Note: individual rhythm filter chips inside this card lack `testTag`s.)*

---

### 4.5 Full-Length ECG Strip Reviewer (`AppTab.ECG_STRIP`)
- **How to access:** Bottom Nav `ECG Strip` (`tab_ecg`), Top Bar Analyze shortcut (`topbar_btn_analyze`), `btn_inspect_full_strip` on Analysis, or `btn_dialog_open_full_strip` inside the Snapshot Inspector Dialog.
- **Features & Controls:**
  1. **Synchronized Heart Rate Trend Chart (`hr_trend_chart`):** Scrubbing moves the ECG strip window.
  2. **Strip View Mode Toggle:**
     - Single Strip (`chip_view_single`, 210.dp height)
     - 6-Row Strip (`chip_view_6row`, 320.dp height)
  3. **Beat Annotation Filters:** Chips for `VEB` (Red), `SVEB` (Amber), `N` / Normal (Green). *(Note: no `testTag` on these filter chips.)*
  4. **Calibrated ECG Canvas:** Renders real R-peak beat markers and X-axis time ticks.
  5. **Timeline Scrubber Slider (`slider_timeline`):** Normalized `0f..1f` scrubber with start time, `%` label, and end time.
  6. **Stepper Navigation Row:**
     - `Start` (`btn_nav_start`)
     - `-30s` (`btn_nav_prev_30`)
     - `-5s` (`btn_nav_prev_5`)
     - `+5s` (`btn_nav_next_5`)
     - `+30s` (`btn_nav_next_30`)
  7. **Locating & Action Tiles:**
     - `Locate Extrasystoles` (`btn_locate_extrasystoles`)
     - `Multiples (Couplets)` (`btn_locate_multiples`)
     - `Window Zoom (±3s - ±10s)` (`btn_ecg_signal`)
  8. **Amplitude & Sensitivity Controls:**
     - `Gain -` (`btn_amp_contract`), `Gain +` (`btn_amp_expand`)
     - `Base Up` (`btn_amp_up`), `Base Down` (`btn_amp_down`)
  9. **Time Scale Zoom Controls:**
     - `Zoom In (Time)` (`btn_temp_zoomin`), `Zoom Out (Time)` (`btn_temp_zoomout`)

---

### 4.6 Clinical Holter Report (`AppTab.HOLTER_REPORT`)
- **How to access:** Bottom Nav `Holter` (`tab_holter_report`), or `Holter Report` button (`btn_open_holter_report`) on Analysis.
- **Features & Controls:**
  - **Header:** Back (`btn_holter_back`), Refresh/Rebuild Report (`btn_holter_refresh`).
  - **PDF Export Actions:**
    - `Share Holter PDF` (`btn_export_holter_pdf`) — generates multi-page clinical PDF and launches share intent.
    - `Save PDF File` (`btn_save_holter_pdf`) — saves PDF to device storage.
  - **Empty State:** When `report == null || report.totalBeats == 0`, displays `"Awaiting Analyzed ECG Cycles"` (no fabricated charts/numbers).
  - **Populated Sections:**
    1. Recording & acquisition summary
    2. Heart rate summary (min/mean/max, pauses, bradycardia)
    3. Ventricular ectopy (PVC, couplets, triplets, VT/NSVT, bigeminy/trigeminy)
    4. Supraventricular ectopy (PAC, atrial runs, SVT, AFib suspect)
    5. ECG intervals, ST & HRV metrics
    6. Heart rate trend & ST-segment charts
    7. Hourly/interval breakdown table
    8. Clinical electrophysiology findings bullets
    9. Key ECG Lead Strip Snapshots (`View All` → `btn_holter_view_all_snapshots`; tapping a card opens `ArrhythmiaSnapshotInspectorDialog`).

---

### 4.7 Captured Arrhythmia Leads (`AppTab.ARRHYTHMIA_SNAPSHOTS`)
- **How to access:** `Leads (<count>)` (`btn_open_snapshots`) on Analysis, `btn_live_open_all_snapshots` on Live ECG, or `View All` (`btn_holter_view_all_snapshots`) on Holter Report.
- **Features & Controls:**
  - Back button (`btn_snapshots_back`).
  - **Category Filter Chips (`chip_snap_filter_<filter.name>`):**
    - `ALL`, `PVC` (isolated/bigeminy/trigeminy), `PAC` (isolated/SVEB run), `SVT` (tachycardia/NS-SVT), `MULTIPLES` (couplet/triplet/NSVT/VEB run/AIVR), `OTHER` (pause/AFib suspect/bradycardia).
  - **Snapshot Cards:**
    - Inspect full strip dialog (`btn_inspect_snap_<snapshot.id}`)
    - Export single-strip PDF (`btn_pdf_snap_<snapshot.id}`)

### 4.8 Snapshot Inspector Modal (`ArrhythmiaSnapshotInspectorDialog`)
- **How to access:** Tap any snapshot card / inspect button in `ArrhythmiaSnapshotsView` or `HolterReportView`.
- **Controls:**
  - Close (`btn_close_snapshot_inspector`)
  - Share Snapshot PDF (`btn_dialog_share_snapshot_pdf`)
  - Save Snapshot PDF (`btn_dialog_save_snapshot_pdf`)
  - Open in Full-Length Strip (`btn_dialog_open_full_strip`) — jumps to `AppTab.ECG_STRIP` centered on event timestamp.

---

### 4.9 Sub-Analysis Screens
All reached from `AppTab.PERIODIC` (and support system Back + header back button):
- **Wave Analysis (`AppTab.WAVES`):** Via `btn_wave_analysis`. Shows P/QRS/T wave morphology & interval cards with clinical explanation dialogs triggered via `btn_info_<item.name>`.
- **HRV Metrics (`AppTab.HRV`):** Via `btn_hrv_analysis`. Displays real RR-derived time-domain HRV metrics (`SDNN`, `RMSSD`, `pNN50`, etc.). Shows empty/unavailable state when insufficient beats exist.
- **Physical Activity (`AppTab.ACTIVITY`):** Via `btn_activity_analysis`. Powered by **real Polar H10 ACC accelerometer stream** (`ActivityProcessor`). Shows unavailable state when no ACC telemetry is present.

---

### 4.10 Saved Recordings & Structured Folder Export (`AppTab.SAVED_RECORDINGS`)
- **How to access:** Bottom Nav `Recordings` (`tab_saved`), Top Bar shortcut (`topbar_btn_recordings`), or `Saved Recordings` chip (`chip_source_saved`) on Analysis.
- **Features & Controls:**
  1. **Export All to `Holter/<YYYY-MM-DD>/` Folder (`btn_export_holter_folder`):**
     - Exports via `HolterDataExporter` into date-grouped folders containing timestamp-sortable CSV files:
       - `ECG_<timestamp>.csv`
       - `ACC_<timestamp>.csv`
       - `HR_<timestamp>.csv`
     - Targets public `Documents/Holter/<YYYY-MM-DD>/` with fallback to app-specific external Documents.
  2. **Per-Session Actions:**
     - Open Holter Report for session (`btn_report_session_<session.sessionId>`)
     - Delete session (`btn_delete_session_<session.sessionId>`) → opens **Delete Confirmation Dialog** (`btn_confirm_delete_session`, `btn_cancel_delete_session`).

---

## 5. Complete `testTag` Reference Table

### Global Shell & Navigation
| `testTag` | Component / Screen | Purpose |
|---|---|---|
| `topbar_corner_rec_btn` | `ClinicalTopBar` | Start recording / open Stop Recording confirmation |
| `dialog_confirm_stop_rec` | `ClinicalTopBar` Dialog | Confirm stopping active recording |
| `dialog_cancel_stop_rec` | `ClinicalTopBar` Dialog | Cancel stopping recording |
| `topbar_btn_bluetooth` | `ClinicalTopBar` | Connect / stop scan / open Disconnect confirmation |
| `dialog_confirm_disconnect` | `ClinicalTopBar` Dialog | Confirm disconnecting Polar H10 |
| `dialog_cancel_disconnect` | `ClinicalTopBar` Dialog | Cancel disconnect |
| `topbar_btn_recordings` | `ClinicalTopBar` | Navigate to Saved Recordings |
| `topbar_btn_analyze` | `ClinicalTopBar` | Analyze from beginning & open ECG Strip |
| `topbar_btn_permissions_guard` | `ClinicalTopBar` | Open `PermissionsGuardDialog` |
| `top_mode_live` | `MainActivity` TabRow | Switch to Live ECG mode |
| `top_mode_analysis` | `MainActivity` TabRow | Switch to Analysis & Holter mode |
| `tab_live` | `ClinicalBottomNavigation` | Bottom nav: Live ECG |
| `tab_analyze` | `ClinicalBottomNavigation` | Bottom nav: Analysis |
| `tab_ecg` | `ClinicalBottomNavigation` | Bottom nav: ECG Strip |
| `tab_holter_report` | `ClinicalBottomNavigation` | Bottom nav: Holter Report |
| `tab_saved` | `ClinicalBottomNavigation` | Bottom nav: Recordings |

### Permissions Guard Dialog
| `testTag` | Purpose |
|---|---|
| `btn_perm_bluetooth` | Request Bluetooth / Location runtime permission |
| `btn_perm_notification` | Request `POST_NOTIFICATIONS` permission (API 33+) |
| `btn_perm_battery` | Request ignore battery optimizations |
| `btn_perm_root_enable` | Enable optional Root/KernelSU/Magisk keep-alive guard |
| `btn_perm_root_disable` | Disable optional Root keep-alive guard |
| `btn_perm_done` | Close dialog |
| `btn_perm_app_settings` | Open Android App Info settings |

### Live ECG (`OscilloscopeView` & `RealtimeEcgCanvas`)
| `testTag` | Purpose |
|---|---|
| `btn_live_grant_perms` | Grant missing BLE permissions |
| `btn_live_connect` | Start scan / connect Polar H10 |
| `btn_live_stop_scan` | Stop BLE scan |
| `banner_live_signal_quality` | Skin contact / artifact quality indicator |
| `chip_mode_sweep` | Switch canvas to Single Sweep mode |
| `chip_mode_60s` | Switch canvas to 60s (6 Rows) mode |
| `realtime_ecg_canvas` | Live ECG waveform canvas |
| `btn_realtime_pause` | Freeze/resume stream & enable calipers |
| `btn_snippet_record` | Open symptom snippet tagger |
| `chip_symptom_<symptom>` | Select symptom (`Palpitations`, `Flutter / Skipped Beat`, `Dizziness / Presyncope`, `Chest Discomfort`, `Shortness of Breath`, `Fatigue`, `Routine Clinical Check`) |
| `btn_confirm_save_snippet` | Save tagged snippet |
| `btn_cancel_snippet` | Cancel snippet dialog |
| `btn_live_open_all_snapshots` | Navigate to Captured Arrhythmia Leads |

### Analysis Hub (`PeriodicResearchView`, `HeartRateTrendChart`, `StSegmentChart`)
| `testTag` | Purpose |
|---|---|
| `chip_source_current` | Analyze current live session |
| `chip_source_saved` | Open Saved Recordings to pick a session |
| `btn_open_holter_report` | Open Holter Report |
| `btn_open_snapshots` | Open Captured Arrhythmia Leads |
| `btn_inspect_full_strip` | Open Full-Length ECG Strip |
| `main_hr_trend_chart` | HR trend chart container |
| `chip_hr_zoom_<minutes>` | HR zoom (`15`, `60`, `240`, `720`, `1440`, `2880`) |
| `card_st_segment_chart` | Dedicated ST-segment chart card |
| `btn_wave_analysis` | Open Wave Analysis |
| `btn_hrv_analysis` | Open HRV Metrics |
| `btn_activity_analysis` | Open Physical Activity |
| `btn_diagnostic` | Toggle real clinical findings card |

### Full-Length ECG Strip (`DetailStripView`)
| `testTag` | Purpose |
|---|---|
| `hr_trend_chart` | Synchronized HR trend scrubber |
| `chip_view_single` | Single-row strip mode |
| `chip_view_6row` | 6-row strip mode |
| `slider_timeline` | Normalized timeline scrubber slider |
| `btn_nav_start` | Jump to session start |
| `btn_nav_prev_30` / `btn_nav_prev_5` | Step backward 30s / 5s |
| `btn_nav_next_5` / `btn_nav_next_30` | Step forward 5s / 30s |
| `btn_locate_extrasystoles` | Jump to next PVC/PAC |
| `btn_locate_multiples` | Jump to next couplet/run |
| `btn_ecg_signal` | Cycle window zoom (`±3s` to `±10s`) |
| `btn_amp_contract` / `btn_amp_expand` | Decrease / increase ECG gain |
| `btn_amp_up` / `btn_amp_down` | Shift baseline up / down |
| `btn_temp_zoomin` / `btn_temp_zoomout` | Time scale zoom in / out |

### Holter Report, Snapshots, Saved Sessions & Wave Analysis
| `testTag` | Screen / Component | Purpose |
|---|---|---|
| `btn_holter_back` | `HolterReportView` | Back to Analysis |
| `btn_holter_refresh` | `HolterReportView` | Rebuild report |
| `btn_export_holter_pdf` | `HolterReportView` | Share Holter PDF |
| `btn_save_holter_pdf` | `HolterReportView` | Save Holter PDF locally |
| `btn_holter_view_all_snapshots` | `HolterReportView` | Open all arrhythmia leads |
| `btn_snapshots_back` | `ArrhythmiaSnapshotsView` | Back |
| `chip_snap_filter_<name>` | `ArrhythmiaSnapshotsView` | Filter (`ALL`, `PVC`, `PAC`, `SVT`, `MULTIPLES`, `OTHER`) |
| `btn_inspect_snap_<id>` | `ArrhythmiaSnapshotsView` | Open Snapshot Inspector dialog |
| `btn_pdf_snap_<id>` | `ArrhythmiaSnapshotsView` | Export single-strip PDF |
| `btn_close_snapshot_inspector` | `ArrhythmiaSnapshotInspectorDialog` | Close inspector dialog |
| `btn_dialog_share_snapshot_pdf` | `ArrhythmiaSnapshotInspectorDialog` | Share snapshot PDF |
| `btn_dialog_save_snapshot_pdf` | `ArrhythmiaSnapshotInspectorDialog` | Save snapshot PDF |
| `btn_dialog_open_full_strip` | `ArrhythmiaSnapshotInspectorDialog` | Jump to full strip at event |
| `btn_export_holter_folder` | `SavedSessionsView` | Export `Holter/<YYYY-MM-DD>/{ECG_,ACC_,HR_}*.csv` |
| `btn_report_session_<id>` | `SavedSessionsView` | Load Holter report for saved session |
| `btn_delete_session_<id>` | `SavedSessionsView` | Prompt delete confirmation |
| `btn_confirm_delete_session` | `SavedSessionsView` Dialog | Confirm delete session |
| `btn_cancel_delete_session` | `SavedSessionsView` Dialog | Cancel delete session |
| `btn_info_<item.name>` | `WaveAnalysisView` | Open clinical wave explanation dialog |

---

## 6. Controls Missing `testTag`s (Test Agent Selector Note)

When scripting UI Automator / Compose Test interactions, use text/contentDescription selectors for these controls because they currently lack explicit `testTag`s:
- `RealtimeEcgCanvas`: sweep speed chips (`12.5 mm/s`, `25 mm/s`, `50 mm/s`) and gain chips (`0.5x`, `1.0x`, `2.0x`).
- `DetailStripView`: beat annotation filter chips (`VEB`, `SVEB`, `N`).
- `PeriodicResearchView`: rhythm-event filter chips and individual jump-to-strip event rows inside the Detected Arrhythmias card.
- Back buttons on `HrvView`, `ActivityView`, `WaveAnalysisView`, and `SavedSessionsView` (use system back or content description `"Back"`).

---

## 7. Known UX / Accessibility Audit Items to Check

Flag and measure these during automated usability testing:
1. **Touch Targets Below `48.dp`:**
   - `WaveAnalysisView`: `btn_info_<item.name>` uses `32.dp`.
   - `RealtimeEcgCanvas`: `chip_mode_sweep` / `chip_mode_60s` use `28.dp`, speed/gain chips use `24.dp`, `btn_realtime_pause` uses `40.dp`.
   - `HeartRateTrendChart`: zoom chips use `26.dp`.
   - `DetailStripView`: beat filter chips use `24.dp`; `ControlKeyButton` uses `46.dp`.
   - `HolterReportView`: `btn_holter_view_all_snapshots` uses `40.dp`.
2. **Duplicate Navigation Paths:** Live vs. Analysis can be switched via **both** the top `TabRow` (`top_mode_live`/`top_mode_analysis`) and the bottom navigation bar (`tab_live`/`tab_analyze`). Verify both stay visually synchronized and don't confuse users.
3. **Destructive Action Safety:** Confirm that Stop Recording, Disconnect Polar H10, and Delete Saved Session all require explicit confirmation and that tapping Cancel leaves state unchanged.
4. **Zero Synthetic Data Verification:** On a fresh install with no Polar H10 connected, verify no fake HR, ECG trace, ST curve, PVC/PAC count, HRV value, or activity count is rendered anywhere (`-`, `N/A`, or `Data unavailable` only).
5. **Back-Button Ergonomics:** Pressing hardware/system Back from sub-screens (`HOLTER_REPORT`, `ARRHYTHMIA_SNAPSHOTS`, `WAVES`, `HRV`, `ACTIVITY`) should return to `PERIODIC` (Analysis), not exit the app.
6. **Optional Root Guard UX:** Verify the app never prompts for Root/KernelSU/Magisk on launch or normal Bluetooth use—only when the user explicitly taps `btn_perm_root_enable` in `PermissionsGuardDialog`.

---

## 8. Screenshot Capture Checklist for the Testing Agent

Capture these screenshots in order to cover 100% of screens, key states, and dialogs:

1. `01_live_ecg_disconnected_empty.png` — Fresh launch on `Live ECG`, showing `N/A — Awaiting real ECG stream from Polar H10`, `- bpm`, `Battery: N/A`.
2. `02_live_ecg_permission_guard_dialog.png` — `PermissionsGuardDialog` showing Bluetooth, Notifications, Battery Optimization, and optional Root/KSU/Magisk section.
3. `03_live_ecg_60s_multirow_mode.png` — `Live ECG` toggled to `60s (6 Rows)` (`chip_mode_60s`).
4. `04_live_ecg_frozen_calipers.png` — `Live ECG` frozen (`btn_realtime_pause`) with caliper crosshair dragged onto canvas.
5. `05_live_ecg_symptom_snippet.png` — Symptom tagger expanded (`btn_snippet_record`) showing all 7 symptom chips.
6. `06_topbar_stop_recording_confirm.png` — Stop Recording confirmation dialog while recording.
7. `07_topbar_disconnect_confirm.png` — Disconnect confirmation dialog while connected to Polar H10.
8. `08_analysis_hub_empty_or_live.png` — `Analysis & Holter` (`PERIODIC`) top section (source selector, Holter/Leads buttons, SVEB/VEB pills, HR trend).
9. `09_analysis_hub_st_and_subnav.png` — `Analysis & Holter` scrolled to show `ST-Segment Deviation Trend`, `Waves`/`HRV`/`Activity` buttons, and rhythm events card.
10. `10_ecg_strip_single_mode.png` — `DetailStripView` in Single Strip mode with timeline slider & stepper controls.
11. `11_ecg_strip_6row_mode.png` — `DetailStripView` in 6-Row mode.
12. `12_holter_report_empty.png` — `HolterReportView` empty state (`Awaiting Analyzed ECG Cycles`).
13. `13_holter_report_populated.png` — `HolterReportView` with real analyzed beats + PDF share/save buttons.
14. `14_arrhythmia_snapshots_list.png` — `ArrhythmiaSnapshotsView` showing filter chips (`ALL`, `PVC`, `PAC`, `SVT`, `MULTIPLES`, `OTHER`).
15. `15_snapshot_inspector_dialog.png` — `ArrhythmiaSnapshotInspectorDialog` modal with PDF actions & open-in-full-strip.
16. `16_wave_analysis.png` — `WaveAnalysisView` + wave info dialog.
17. `17_hrv_metrics.png` — `HrvView`.
18. `18_activity_analysis.png` — `ActivityView`.
19. `19_saved_recordings.png` — `SavedSessionsView` showing `Holter/<YYYY-MM-DD>/` export button and session cards.
20. `20_delete_session_confirm.png` — Delete Session confirmation dialog in `SavedSessionsView`.

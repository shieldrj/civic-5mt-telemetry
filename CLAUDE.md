# Civic 5MT Telemetry Project Guide

Android telemetry, diagnostics, and prognostics application for the **2013 Honda Civic LX 5MT (1.8L SOHC i-VTEC R18Z1)**.

## Build & Test Commands
- **Run all tests**: `./gradlew.bat test`
- **Run core physics tests only**: `./gradlew.bat :core:test`
- **Run app unit tests**: `./gradlew.bat :app:testDebugUnitTest`
- **Build debug APK**: `./gradlew.bat assembleDebug`
- **Connect phone wirelessly (1-click)**: Run `.\connect-phone.bat` or `.\connect-phone.ps1` (auto-discovers phone via mDNS and Wi-Fi scan).
- **Deploy and install to phone**: Run `powershell -ExecutionPolicy Bypass -File .\deploy.ps1`
- **Manual wireless connect**:
  ```powershell
  $env:ADB_MDNS_OPENSCREEN = "1"; adb connect <phone-ip>:<port>; adb -s <phone-ip>:<port> install -r app/build/outputs/apk/debug/app-debug.apk
  ```
- **Install without the laptop**: every push to `main` runs `.github/workflows/release.yml`, which
  builds the debug APK and attaches it to a new GitHub Release. Open the repo's Releases page on
  the phone and tap the `.apk`. It is the same variant (`com.shieldrj.civic5mt.dev`) signed with
  the same key as `deploy.ps1` uses, so it upgrades the installed app in place and keeps its data.
  The key lives in the `DEBUG_KEYSTORE_B64` repo secret; the workflow fails loudly if it is gone.

## Architecture & Code Structure
- **`core/`**: Pure Kotlin JVM module.
  - Zero Android framework dependencies (`android.*` imports are forbidden in `core/`).
  - Contains all physical models, kinematics, thermodynamic solvers, and predictive algorithms.
  - 100% deterministic test coverage with `MutableClock`.
- **`app/`**: Android application module.
  - Jetpack Compose UI, Material 3, dynamic Canvas rendering for gauges.
  - **Four destinations, not six screens.** `CivicShell.kt` owns the whole chrome: the
    connection bar across the top of every screen, and a `NavigationSuiteScaffold` that is a
    bottom bar in portrait and a side rail on the car mount. Oil, clutch, codes and history are
    sections of the Health tab (`HealthScreen.kt`), not destinations of their own. Two rules
    hold it together: the connection state is drawn in exactly one place, never implied by
    which layout is on screen, and the accent colour is never spent on navigation.
  - Background `TelemetryService` running as `FOREGROUND_SERVICE_CONNECTED_DEVICE`.
  - Bluetooth SPP (Classic RFCOMM) link to OBDLink MX+.
  - Room database for trip analytics and SharedPreferences for profile persistence.

## Vehicle Physical Constants (2013 Civic 5MT)
- **Engine (R18Z1)**: 1.8L SOHC i-VTEC, 140 hp / 128 lb-ft (174 N·m). Hot idle 750 RPM; Cold/AC idle 1200–1400 RPM.
- **5MT Gearing**: 1st (3.143), 2nd (1.870), 3rd (1.235), 4th (0.949), 5th (0.727), Final Drive (4.294).
- **Tires**: 195/65R15 ($C_{\text{effective}} \approx 0.00193\text{ km}$).
- **Clutch (Exedy HCK1002)**: 215mm disc, 4500 N clamp force, $277\text{ N}\cdot\text{m}$ new clamp capacity, $500\text{ MJ}$ baseline lifetime friction budget.
- **Electrical**: Honda Dual-Mode Charging (ELD). 12.4–12.7V during steady warm cruise is normal alternator economy mode.

## Project Rules
1. **No Synthetic / Faked Metrics**: Unmeasured sensors remain null/unstated.
2. **Motion Gating**: Physical wear integrals must check `speed > 0`.
3. **Gear Latching on Slip**: Keep gear context engaged during throttle flaring.
4. **Minimal Overlay HUD**: `HudContent.kt` over Google Maps is kept clean and minimal; full metrics live on dedicated pages.
5. **Pump-Verified Fuel**: MAF gallons, speed miles and the gauge are all inferences. `FuelCalibration.kt` checks them against pump receipts. The car records every fill itself as a `FillRecord` (gauge before and after), and a receipt attaches to that record **whenever the driver enters it** — at home, days later — never to whatever tank happens to be open. Pump gallons ÷ gauge rise calibrates the gauge (and so the reserve under E). The measured gauge then corrects the MAF over the watched parts of a tank only, so a missed drive removes both halves of the ratio and biases nothing. The odometer is optional; odometer miles ÷ pump gallons between two consecutive fills to the click gives MPG that missed drives cannot touch. Invariants: spans are stored raw (factor divided out) so the correction never learns from its own output; nothing may depend on the app having watched every drive — Robert's coverage is good on weekdays but not total.
6. **Range Is Two Numbers**: distance to empty is reported as miles-to-sender-zero (comparable with the dashboard, which excludes the reserve by design) plus reserve miles. Presenting only the total is what made the app read 130 against the dash's 54.
7. **Mixture Warnings Name a Cause Only From a Pattern**: `FuelTrimStudy.kt` sorts every fuel trim reading into idling, cruising or climbing and keeps the totals across drives. Highest at idle points to an air leak; highest on climbs points to fuel supply or the air-flow sensor, and pump receipts tell those two apart. One warning on its own is never enough for a verdict. Both trims are read back to back because they are judged as a sum. The window is the last 10 drives but reaches further back for a condition with under 30 readings, so errands cannot erase the climb figure.
8. **Every Warning Is Kept**: `WarningLog.kt` turns the warnings true on each tick (`LiveMetrics.warnings`, all of them, not just the banner's) into rows in the `warnings` table. Service reminders and simulated drives are not logged. `CarReport.kt` writes the whole history as one text file for an AI, in the backup folder and from Health → History.
9. **Database Changes Only Add**: the trip database cannot be recreated. Bump the version, add a migration, commit the new schema file, and extend `MigrationTest`, which runs the upgrade in real SQLite. Extra trace columns stay null unless freshly read.
10. **Other Computers Are Only Ever Asked, Never Told**: `TireSensorFinder.kt` is the one thing that addresses anything but the engine computer. It sends read requests only (22 and 21), only while parked, skips the usual brake, steering and airbag addresses (`NEVER_ASKED`), and asks nothing further of one found elsewhere. A pressure is shown only when the reply matches a known layout.

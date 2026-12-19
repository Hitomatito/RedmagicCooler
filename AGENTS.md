# AGENTS.md — RedmagicCooler

Unofficial Android client for RedMagic/Nubia magnetic coolers over BLE. Single-module `:app` (Kotlin + Jetpack Compose), no backend, no `INTERNET` permission.

## Environment (read first)

- `java` is not on `PATH`; `./gradlew` fails with `JAVA_HOME is not set`. Export before any Gradle command:
  ```bash
  export JAVA_HOME=/opt/android-studio/jbr   # JetBrains Runtime 25 bundled with Android Studio
  ```
- Android SDK: `~/Android/Sdk` (platform `android-37.0`, build-tools `36.0.0`), resolved via the `ANDROID_HOME`/`ANDROID_SDK_ROOT` env vars; `local.properties` is gitignored and may be absent — never commit it.
- Toolchain: Gradle 9.9.1 (wrapper), AGP 9.5.1, Kotlin 2.4.21 (`gradle/libs.versions.toml`, README badge updated to match). The tracked `gradle/gradle-daemon-jvm.properties` pins the daemon JVM to **JDK 25** (JetBrains, auto-provisioned via the foojay resolver plugin in `settings.gradle.kts`): the launcher JVM only starts Gradle, and foojay downloads the pinned daemon JDK when `JAVA_HOME` doesn't match. The JBR above matches vendor and version exactly, so no provisioning happens locally. CI launches with JDK 21.
- Dependencies are declared only in `gradle/libs.versions.toml`. `settings.gradle.kts` sets `RepositoriesMode.FAIL_ON_PROJECT_REPOS`, so adding a `repositories {}` block to a module build file fails configuration — add repos centrally in `settings.gradle.kts`.
- `.idea/` is partially tracked (code styles, run configurations, inspection profiles are committed; `caches/`, `workspace.xml` etc. are gitignored). Don't commit IDE noise blindly.
- Android Studio may rewrite `gradle/libs.versions.toml` and `gradle/wrapper/gradle-wrapper.properties` on sync (version upgrades). If those are dirty and you didn’t touch them, don’t commit them blindly. The current wrapper bump keeps `retries=0` and `retryBackOffMs=500`; change those only when intentionally updating Gradle.

## Commands

```bash
./gradlew testDebugUnitTest   # unit tests (matches CI)
./gradlew assembleDebug       # -> app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease     # -> app/build/outputs/apk/release/
./gradlew lintDebug           # AGP lint; currently clean, not run by CI
# Single test: ./gradlew :app:testDebugUnitTest --tests "com.hitomatito.redmagicooler.ThermalLogicTest"
# Telemetría térmica (solo build debug): adb exec-out run-as com.hitomatito.redmagicooler cat files/thermal/thermal.jsonl
```

- CI (`.github/workflows/ci.yml`) runs `testDebugUnitTest`, `assembleDebug`, `assembleRelease` on JDK 21 with `--no-daemon` (push/PR to `main`, plus `workflow_dispatch`) — the same tasks the README documents. No custom lint/detekt/ktlint/spotless configured — don’t invent those tasks. `gradle.properties` sets `kotlin.code.style=official`.
- Bumping the Android SDK means editing three places in sync: `app/build.gradle.kts` (`compileSdk { version = release(N) }` and `targetSdk`), CI's `sdkmanager` line, and the requirements table in `README.md`.
- App version lives in `app/build.gradle.kts` `defaultConfig`: `versionCode = 10`, `versionName = "1.5.0"` (bump both for `chore: subir versión` commits).
- `assembleRelease` enables R8 minify + resource shrinking (v2/v3/v4 signing when `keystore.properties` exists); keep `app/proguard-rules.pro` WorkManager/line-number rules when adding workers.
- Release signing is conditional on root `keystore.properties` (gitignored, never commit); without it release builds unsigned.
- `--offline` works for `testDebugUnitTest`, `assembleDebug`, `lintDebug` and `assembleRelease` once cached; `assembleRelease` may need network for uncached artifacts.

## Architecture

Package root `com.hitomatito.redmagicooler`. `:app` is the only module.

| Area | Files |
| --- | --- |
| BLE engine, single GATT owner | `ble/CoolerBleManager.kt` |
| BLE diagnostics and issue reports | `ble/BleDiagnosticLog.kt` (bounded in-memory history plus the latest failure snapshot in app-private storage), `data/BleIssueReport.kt` (device/app context and GitHub issue draft), `ui/ReportIssueDialog.kt` (user confirms model and description) |
| Centralized runtime permissions | `BlePermissionManager.kt` |
| Compose UI + navigation | `MainActivity.kt`, `ui/` |
| Auto-mode foreground service (client of BLE engine) | `CoolerService.kt` (FGS via `ServiceCompat.startForeground` with `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE`; deferred manual→auto stops pass the intent's `startId` to `stopSelf(startId)` — do not add a mutable `currentStartId` field. Auto-mode pacing lives exclusively in `ThermalLogic` — no wall-clock adjust guard in the service; writes fire only when `recommendedSpeed` differs from both the echo-reported `currentSpeed` and `lastCommandedSpeed`, because the `FanSpeedChanged` echo overwrites `currentSpeed` with spin-up RPM; `lastCommandedSpeed` resets to -1 on Connected/Disconnected so a cooler power-cycle during a reconnect always gets re-commanded. `currentSpeed`/`lastCommandedSpeed`/`currentTemp` are `@Volatile` — the BLE event collector and the thermal collector run on different `Dispatchers.Default` threads) |
| Thermal sensing + two independent flows | `ThermalMonitor.kt` (Android wrapper: role-based zone reads, control loop, lock, plus `readUiSnapshot()` for raw sensors), `ThermalLogic.kt` (thin facade over the Rust core), `ThermalSnapshot.kt` (raw UI snapshot), `ThermalMonitorManager.kt` (singleton; `initialize()` is idempotent from MainActivity and CoolerService). `thermalData` is the controller stream: adaptive 5-45 s, process-owned, consumed only by `CoolerService`. `uiSnapshot` is separate: 1 s raw sensors, started/stopped by `MainActivity.onStart/onStop`, never touches the controller state. The UI shows labelled real sensors (skin/battery primary, CPU/GPU chips) and the smoothed control signal only as a clearly labelled secondary line. `noisePreference` 0=rendimiento/100=silencio flows to `ThermalLogic` via `setNoisePreference`) |
| Per-model thermal zones + debug telemetry | `ThermalZoneMapping.kt` (pure `ThermalZoneRole` classifier/aggregation, defaults for `xiaomi|2107113sg|vili`), `data/ThermalZoneProfileRepository.kt` (load-only per-model overrides from prefs `thermal_zone_profiles` — written by hand for debugging, no UI/save API), `data/ThermalTelemetry.kt` (JSONL in `filesDir/thermal/`, debug-only, 1 MiB rotation) |
| Profile persistence (SharedPreferences + JSON, `StateFlow`) | `data/ProfileRepository.kt` (singleton; manual per-field `profileToJson`/`jsonToProfile` — new `CoolerProfile` fields must be added in **both** or they are silently lost across save/load) |
| Global prefs / first-run gate | `data/AppPreferences.kt` (`app_prefs` / `onboarding_done`) |
| Scanner/connection helpers | `utils/BleConnectionHelper.kt` |
| Supported cooler models (manufacturer subtype + drawable) | `CoolerDeviceType.kt` (**package root, not `model/`**) |
| BLE UUIDs, `RGBConfig`, `LightEffect` | `model/CoolerModels.kt` (`CoolerBleConstants` lives here) |
| Profile model | `model/CoolerProfile.kt` |
| Device DTO/list | `CoolerDevice.kt` |

**`CoolerBleManager` is the single BLE GATT owner.** `MainActivity` and `CoolerService` are clients: they observe `CoolerBleManager.state`/`events` and issue commands through its public API (`startScan`, `connect`/`connectByMac`, `setFanSpeed`, `setRGBLight`, `setAutoMode`, `readFanSpeed`, `applyPendingRGB`, `requestReconnect` — `enqueueOp` itself is private). Do not create a second `BluetoothGatt` in Activity/Service; extend the manager’s op queue instead.

BLE diagnostics record scan, connection, service discovery, GATT operation and reconnect events. Each scan records an aggregate result count without identities; relevant RedMagic/Nubia advertisements also retain a sanitized name/model, RSSI and protocol hints. A GATT attempt that remains `CONNECTING` for 30 seconds records a failure snapshot but leaves connection-state recovery to Android callbacks. Reports omit Bluetooth addresses, raw advertisement payloads and thermal readings. Event history is bounded, and the latest failure snapshot stays in app-private storage until replaced. The user reviews the cooler model and description, chooses where to save a text report, then opens a prefilled GitHub issue in an external app or browser. The app itself does not upload reports or request `INTERNET`.

Automatic mode state is coordinated through `CoolerService` intents (`ACTION_START_AUTO`, `ACTION_STOP_AUTO`, `ACTION_SWITCH_TO_MANUAL`, `ACTION_SET_DEVICE_TYPE`, `ACTION_USE_CONNECTED_DEVICE`) and the selected profile in `ProfileRepository`. There is no static service handle (`getInstance()`/`instance` were removed as dead code): MainActivity drives RGB straight through `CoolerBleManager` even in auto mode. No separate persisted active-profile id is kept (the legacy `active_profile` key is actively removed on startup). Manual-mode UI stays available while disconnected, but is disabled when the profile’s auto mode is on.

A duplicated profile is created with a **blank `macAddress`** and binds to the real MAC on first connect (`ProfileRepository.updateMacAddress`); auto mode is refused until then (`MainActivity` shows a toast). `AppPreferences.isOnboardingDone` gates the permission-onboarding route at startup.

The auto-mode notification uses the same honesty split as the tile: `NotificationState` carries a **raw** skin/battery temperature (labelled "en directo") plus the smoothed controller signal as a separate secondary line; avatar/level come from `tempLevelForSignal(rawTemp)`, never from the controller level. `CoolerService.startNotificationSampling()` owns a 5 s job that reads `ThermalMonitorManager.currentUiSnapshot()` while the service lives; `updateNotificationIfNeeded` throttles to raw-temp changes >= 0.5 °C, speed/status/level change, or a 10 s heartbeat — never faster than the 5 s read.

`CoolerService.performInitialCalibration()` is a cancellable job: cancel it on manual/stop/destroy and route its writes through `shouldWriteToCooler`. Without this it resumed 2 s later and wrote a fan speed even after the user switched to manual and the service was destroyed (observed on device). Reconnects from `onCreate`/`ACTION_SET_DEVICE_TYPE` must go through `reconnectIfFree` (`isBusyWith`) for the same reason as the other call sites. Its `catch` blocks rethrow `CancellationException` — a plain `catch (e: Exception)` swallows the cancellation and the fallback write fires anyway.

`CoolerBleManager.setPersistentReconnect(enabled, mac, type)` arms a 60 s guard that retries after the 5 fast attempts are exhausted or Bluetooth is found off; only `CoolerService` enables it while auto mode is active, and `disconnect()` cancels it. Emitting `ConnectionFailed` must never be the end of the chain: the guard re-arms from that same state. `suppressReconnectOnce` stops a late `STATE_DISCONNECTED` from bypassing the daily DeadObject limit.

Thermal sampling reads every cached sysfs zone in debug builds; in release `ThermalMonitor.readThermalZoneReadings` filters to `CONTROL_ZONE_ROLES` (CPU/GPU/SKIN/SOC, resolved by index+type without opening the file), so the "Otros: ..." zone text in `tempSources` is debug-only by design.

## Rust thermal core

`rust/thermal-core/` (crate `thermal_core`, UniFFI 0.32.2 pinned by `Cargo.lock`) is the single source of truth for the thermal controller and zone classifier. `ThermalLogic.kt` and `ThermalZoneMapping.kt` are now **thin facades** that convert Kotlin domain types to the generated records and call the crate; they contain no logic. All JVM tests of those files therefore exercise the Rust code. `cargo test` runs 45 Rust tests mirroring the JVM suite; `cargo clippy --all-targets -- -D warnings` is clean (CI pins `CARGO_BUILD_JOBS=1`: the all-targets build of `uniffi_bindgen` can exhaust memory when parallel jobs run next to the Gradle daemon).

Generated Kotlin bindings are checked in at `app/src/main/java/com/hitomatito/redmagicooler/thermalcore/thermal_core.kt` — never hand-edit. Regenerate with `rust/thermal-core/scripts/generate-bindings.sh --write` and gate drift with `--check` (also in CI). `ThermalCoreBridge.ensureReady()` must be called before generated calls: UniFFI 0.32 checks checksums only inside `uniffiEnsureInitialized()`, and record field changes are checksum-blind. The bridge uses JNA; JVM tests load a host `libthermal_core.so` via `jna.library.path` built by the Gradle `buildRustHost` task.

**Device-verified JNA traps:** (1) `implementation(libs.jna) { artifact { type = "aar" } }` is mandatory — the plain JAR lacks `libjnidispatch.so` and throws `UnsatisfiedLinkError` at startup; JVM tests additionally need `testImplementation(libs.jna)` because the AAR has no desktop dispatch. (2) `app/proguard-rules.pro` must keep `com.sun.jna.**` (JNA's native code looks up `Pointer.peer` by reflection) and `com.hitomatito.redmagicooler.thermalcore.**` — without them release builds crash with `Can't obtain peer field ID`. Both were reproduced and fixed on device in debug and release.

Gradle builds one `cdylib` for each 32/64-bit ARM and x86 ABI (`buildRust_arm64_v8a`, `buildRust_armeabi_v7a`, `buildRust_x86`, `buildRust_x86_64`) into `build/generated/rust/jniLibs/<abi>/libthermal_core.so`; `preBuild` depends on them and `sourceSets.main.jniLibs` picks them up. Android link flags live in `rust/.cargo/config.toml` (build-id, 16 KiB max page size on 64-bit); verified `0x4000` LOAD segments on arm64/x86_64. Keep `--locked`, per-ABI target dirs, and no inherited `RUSTFLAGS` in those tasks.

API mapping: `decide`/`smooth`/`targetSpeedFor`/`socEquivalentTemp`/`adaptiveInterval`/`shouldWriteToCooler`/`isThermalReadingFresh` live in `logic.rs`; zone classification/aggregation/`default_zone_profile`/`control_zone_roles` in `zones.rs`; `ffi.rs` is the thin export adapter. Deliberate differences: `ThermalZoneReading.type` is `kind` (Rust keyword); the zone map is a `ZoneTemperatures` record with `Option<f32>` per role; `ThermalTuning::default()` is **50**, not Rust's derived 0 — a ported test caught it. Preserved quirks: SoC rescaling at 45 °C, classifier precedence, 5 %/10 % deadbands, 100 % jump at critical, and the echo-safe write gate. Preserved numerical contract: Kotlin `.toInt()` on non-negative floats == Rust `as i32`; all inputs to that cast are non-negative.

## Reviewed-and-rejected decisions (do not reintroduce)

These proposals came from the 2026 critical-logic refactor review. The process documents that recorded them (`docs/*_report.md`, `docs/plan_refactorizacion_logica_critica.md`, `egm_lite_checklist.md`) were deleted after the repair cycle — this section is now the only source of truth:

- **EMA 40 °C seeding in `ThermalLogic`**: dampens the first reading of an already-hot phone (65 °C → ~48 °C), suppressing the fan exactly when it is needed most, and breaks the unbiased first-reading assertions in `ThermalLogicTest`. Keep `if (initialized) ema(...) else raw`.
- **`RECEIVER_NOT_EXPORTED` on the sticky-battery `registerReceiver(null, …)` in `getCurrentBatteryLevel()`**: a null receiver on a protected sticky broadcast registers nothing and can throw `SecurityException` on some Android 13/14 builds. Leave the call unchanged (future alternative: `BatteryManager.getIntProperty(BATTERY_PROPERTY_CAPACITY)`).
- **Wrapping `readCurrentFanSpeed()` in `withTimeoutOrNull`**: adds competing cancel timers; it already retries internally 20 × 100 ms.
- **`CoolerBleManager` `BleState` sealed interface / removal of the `@Volatile` watchdog flags**: conflates external UI state with Binder-thread synchronization latches required by the firmware `status == 22` recovery path. Keep `StateFlow<ConnectionState>` and the volatile flags.
- **GATT read injection after a write timeout**: a write timeout means a degraded link; injecting reads starves the op queue and can block clean disconnects/watchdog recovery.

## BLE protocol facts (reverse-engineered, no public spec)

- Fan service `d52082ad-e805-9f97-9d4e-1c682d9c9ce6`; characteristics (names verified against the official app `cn.nubia.externdevice` V3.4.0, decompiled Dec 2026): `0x1011` (hall/magnet switch; read current state, write `02` on and `03` off), `0x1012` (fan level; standard models raw 40–80, Heat Sink 8 Pro raw 40–100), `0x1013` (RGB), `0x1014` (cooler temperature; official app reads it and subtracts 6 before display), `0x1015` (NOT a temperature notify — it is a **multiplexed status frame channel**: payload `[mode][value...]`, common modes 1=hall, 2=fan, 3=light, 4=temperature, 5=output-load status; the legacy "temperature notify" attribution was the official app's own write-echo traffic), `0x1016` (logger, ASCII), `0x1018` (auto channel: the official app's `writeAutoOn` and `writeAutoOff` both write `00` for older models, while 8 Pro/6 Pro/6 Pro+ use `01` to enable), `0x1019` (8 Pro fan RPM, big-endian 16-bit), `0x101A` (fan power), `0x101C` (8 Pro fan RPM read, big-endian 16-bit), `0x101D` (8 Pro fan power read). On 8 Pro status frames, modes 7=fan limit progress (0–60, corresponding to raw fan value 40–100), 8=RPM (big-endian 16-bit), 9=fan power, 10=temperature-warning event `[type,eventId,temperature]`.
- The cooler does not push `0x1015`/`0x1014` notifications just because the CCCD is written; the official app subscribes `0x1015` (STATUS task) and reads `0x1014` on demand. This engine subscribes `0x1015` (`TEMPERATURE_NOTIFICATION_UUID` is a legacy name for it — it holds `0x1015`) and `0x1012`, logs `0x1015` `data[0]` (the frame's mode byte) as `BleEvent.TemperatureRaw`, and performs exactly one `0x1012` fan-speed read right after discovery to sync `currentSpeed` — it never polls the cooler continuously.
- **Cooler temperature is currently not used.** Probes on a real Heat Sink 5 Pro did not produce a usable reading (candidate zones returned static payloads and no `0x1015` notifications arrived), and raw→°C is uncalibrated. The UI and auto mode rely on the phone's `ThermalMonitor`.
- **Cooler model specific controls (official APK V3.4.0, static evidence only):** Jacket3 manager exposes `0x1017` overclock read/write and is the superclass of Jacket4, Jacket5/Lite and Jacket6 managers. Jacket6 Pro has its own processor with the same `0x1017` operation; Jacket6 Pro+ also exposes it; Jacket8 Pro has its own implementation. Read is one status byte; write `[1]` on / `[0]` off. The repository exposes this control for models 3–6 and 8, but device behavior is unverified. Only the 8 Pro manager adds RPM/power reads and `0x101F` temperature-warning configuration. It accepts manufacturer bytes `[5, 8]`, uses the common fan service and characteristics `0x1011`–`0x1015` plus `0x1018`, and adds `0x1019`/`0x101C` for RPM read, `0x101A`/`0x101D` for fan-power read, and `0x101F` for temperature-warning configuration. RPM values are big-endian 16-bit. On `0x1015`, modes 7/8/9/10 report fan limit/RPM/power/temperature-warning event. Temperature from `0x1014` and status mode 4 is adjusted by -6 by the official app; client display of all such cooler readings remains device-unverified. `0x101F` read payload is `[flags,eventId,highThreshold,lowThreshold]`; flags bits 0/1/2/3 are master/high/low/ack. The app writes a four-byte ACK `[ackFlags,eventId,highThreshold,lowThreshold]`; default ACK thresholds are `255/255`, whose meaning as a user threshold is not established. Keep cooler alert fields separate from phone sensor readings and do not label sentinel values as calibrated °C. Auto on/off writes `1`/`0` for Heat Sink 8 Pro, Heat Sink 6 Pro and Heat Sink 6 Pro+; the official app writes `0` for both on/off on Heat Sink 5/5 Lite.
- **Official cooler BLE name aliases (APK, not hardware-verified):** include `RedMagic Turbo Cooler` / `红魔涡扇背夹` for Jacket2, `Redmagic Magcooler` / `红魔磁吸背夹` for Jacket3, `红魔散热器5` for Jacket5 Lite, `RM Magcooler 6` / `红魔散热器6` for Jacket6, `PA1246` / `红魔散热器6pro` / `RM Magcooler 6pro` for Jacket6 Pro, and `RM Magcooler 8pro` for Jacket8 Pro. Jacket6-family names can share manufacturer subtypes, so use the name to disambiguate rather than assuming the subtype is unique.
- All official-app writes use `WRITE_TYPE_NO_RESPONSE`.
- **Official auto mode (the manufacturer's own controller, shared curve across jacket gens 3–6):** read phone battery temp (tenths °C) → piecewise lerp to raw 40–80 → write single byte to `0x1012`, no smoothing/ramps: `<33 °C→40`, `33–35→40..50`, `35–38→50..60`, `38–40→60..70`, `40–40.5→70..80`, `>40.5→80`. The foreground service `JacketTempControlService` just forwards battery-temp broadcasts to this curve.
- Detection accepts advertising service `00004a41-...` **or** manufacturer data (company ID `2250` / `0x08CA`, byte `[0] = 5` fan, byte `[1] = generation subtype`). Several models share subtypes (4, 5 and 6 — e.g. `JACKET_6` advertises `[4, 6]`), so BLE-name matching (`matchesBleName`) disambiguates: subType 5 without "Pro" in the BLE name falls to `JACKET_5_LITE` (display name **"Heat Sink 5"**, renamed from "Heat Sink 5 Lite"); other name ties take the lowest generation. Keep `CoolerDeviceType.fromScanRecord` as the source of truth when adding models.
- RGB command = 4 bytes: `[effectCode, r, g, b]`. Effect codes: `0x01` colorful, `0x02` full-color breath, `0x03` single-color breath, `0x04` always bright.
- The official cooler managers expose a cooling switch on `0x1011`: read the characteristic for its current status; write `[0x02]` to enable and `[0x03]` to disable. This client exposes the switch for the catalog cooler types through the single GATT queue. The read/write behavior is static APK evidence; connected cooler hardware has not been tested here.
- `status == 22` (`GATT_CONN_TERMINATE_LOCAL_HOST`) is a known cooler firmware limitation, not an app bug. The engine auto-reconnects with backoff and `discoverServices()` has a watchdog that forces a retry/reconnect.
- GATT lifecycle rules that matter: always `disconnect()` **then** `close()`; closing before the stack confirms the disconnect breaks the next service discovery. Use `BleConnectionHelper.safeCloseGatt` / `safeStopScan`.
- One commander at a time: before `connect`/`connectByMac`/`requestReconnect`, callers must skip the call when `CoolerBleManager.isBusyWith(mac)` is true. Reconnecting while the link is up but `discoverServices()` is still pending tears down the GATT and surfaces as `Servicios descubiertos: 0`.
- Both discovery failure paths (`onServicesDiscovered` with a non-success status, and a missing fan characteristic) must `scheduleReconnect()`; closing the GATT there without a retry leaves auto mode dead until the cooler is power-cycled.
- `CoolerBleManager` queues GATT operations one at a time; Android drops bursted writes. Preserve the op queue when adding characteristics. A callback advances the queue only when it matches the in-flight op (by characteristic/descriptor instance; reads also complete via an early notification on the same characteristic). The 3 s op timeout force-advances by op identity, so a late callback after a timeout is ignored instead of popping the next in-flight op and dispatching two concurrent GATT ops.
- BLE compatibility failures should log the model (when known), operation/characteristic, and Android GATT status or payload length using `Log.w`/`Log.e`, which remain in release. Never include the cooler MAC or raw payload bytes in warning/error diagnostics. `Log.d`/`Log.i` are stripped in release; README documents collecting `CoolerBleManager` and `CoolerService` Logcat entries for issue reports.

### Fan-speed range

The live mapping is `CoolerBleConstants.percentageToRaw` / `rawToPercentage` → raw **40–80**. The README documents the same range; don't widen it to 40–200.

## Conventions

- **UI strings are hardcoded Spanish** — `res/values/strings.xml` contains only `app_name`, and there is zero `stringResource` usage in the codebase. Inline Spanish literals are the existing convention; don’t route new strings through `strings.xml` unless asked to localize.
- Code comments, KDoc and log messages are in **Spanish**; the README is in **English**. Match the file you edit.
- Compose animations use `rememberReduceMotion()` from `ui/MotionUtils.kt` to respect the system reduced-motion setting; follow it for new animations.
- Connection/permission error banners are persistent until the user dismisses them — do not reintroduce the old 8 s auto-dismiss in `HomeScreen`/`AddDeviceScreen`. The thermal tile reads `uiSnapshot` and shows a value only when `sampleAtElapsedMs > 0` and the primary sensor is positive; otherwise it shows `—`. The sampled signal (`thermalData.maxTemp`) is labelled separately and is not mixed into the raw reading. `isThermalReadingFresh` / `THERMAL_FRESH_MAX_AGE_MS` live in the Rust core and are only exercised by tests — do not claim the tile applies that gate.
- In the RGB sheet, effects write on tap and color writes after a 250 ms debounce (keyed on color, not effect); there is no "Aplicar color" button. Undo for duplicate/move profile is owned by `MainActivity` (`UndoState`), not by the repository.
- Commit messages are Conventional Commits, usually **Spanish** subjects: `feat(ui): ...`, `fix(ble): ...`, `chore: subir versión a 1.4.0`, `docs: ...`. Branch names are Spanish too, either `origin/<issue-number>-<description>` or Conventional-Commits style (`feat/...`, `refactor/...`); PRs target `main`.
- `settings.gradle.kts` has `rootProject.name = "RedmagiCooler"` (missing "c") while the application id, package and app label are `RedmagicCooler` / `redmagicooler`. Don’t rename casually — it changes the Gradle module name.
- `CoolerService.DEBUG` follows `BuildConfig.DEBUG` (verbose in debug, off in release); R8 also strips `Log.d`/`Log.i` in release via `app/proguard-rules.pro`. No manual flip needed.
- **No emojis anywhere** — code, comments, KDoc, log/UI strings, markdown, commit messages. Typographic characters (`→`, `°C`, `—`) are fine. Professional, dry prose is the house style.

## Documentation policy

- The only durable docs are `README.md` (user-facing, English), this `AGENTS.md` (agent-facing), `docs/branding/` (logo), and `docs/screenshots/` (README screenshots: `auto-mode.png`, `fan-control.png`, `rgb-control.png`). There is no other documentation tree — do not create one.
- README screenshots come from a real device over adb: `adb exec-out screencap -p > shot.png`, then process with ImageMagick — crop the status bar (`1080x2296+0+104`), resize to 540px wide (`magick shot.png -crop WxH+0+104 +repage -resize 540x -strip out.png`). Before capturing manual-fan screenshots, crop the "Información" card out of frame — it contains the real MAC address. Never commit shots with personal data (MACs, profile names that identify the owner).
- Do not commit ad-hoc process documents (plans, review reports, execution checklists, scratch analysis). They served one repair cycle and were deleted in Nov 2026. When a durable decision or protocol fact is established, record it in the right `AGENTS.md` section in the same change.
- Docs must state current, verified reality: no line-number anchors into code files (they rot — reference functions by name), exact test/build claims must be re-runnable, and superseded claims get corrected rather than annotated.

## Rules for changes

- Before committing any code change: `./gradlew testDebugUnitTest` and `./gradlew assembleDebug` must pass (export `JAVA_HOME` first; `--offline` works once dependencies are cached).
- New behavior that is testable goes in pure Kotlin files (like `ThermalLogic.kt` / `ThermalZoneMapping.kt`) with JVM unit tests in `app/src/test/`. Do not add test dependencies (MockK, Robolectric, Turbine) to `gradle/libs.versions.toml` without being asked.
- BLE protocol constants (UUIDs, byte layouts, raw ranges, thermal curves) change only with real-hardware captures or official-app decompilation evidence — cite that evidence in the commit message.
- Version bumps (`versionCode`/`versionName` in `app/build.gradle.kts`) are separate commits (`chore: subir versión a X.Y.Z`), never folded into a feature commit.

## Testing reality

- Real coverage exists only for thermal logic: `ThermalLogicTest.kt` and `ThermalZoneMappingTest.kt` (pure JVM — no Android classes, no new deps). Everything else is still the AS templates (`ExampleUnitTest`, `ExampleInstrumentedTest`). No mocking library is wired up (`testImplementation` is plain JUnit4 only — no MockK, no Robolectric, no Turbine); adding Android-dependent tests means adding deps to `gradle/libs.versions.toml`.
- Code that touches Android framework classes (`Context`, `BluetoothGatt`, `SensorManager`) is untestable as written; extracting pure logic (as done with `ThermalLogic.kt`) is the established path to coverage.

## Do not

- Add an `INTERNET` permission — the app is local-first by design and the README advertises it.
- Add a `strings.xml` extraction or i18n layer without being asked.
- Enable `SCHEDULE_EXACT_ALARM` requests at runtime: the permission is declared but intentionally filtered out of the runtime prompt list; reconnect alarms fall back to inexact alarms when `canScheduleExactAlarms()` is false.
- Assume `FanAdjustmentWorker` is wired up — it is scaffolding that only logs; scheduled automation is unfinished by design.
- Packaging: debug symbol stripping cannot process `libandroidx.graphics.path.so`; it is intentional kept in `app/build.gradle.kts` (`packaging.jniLibs.keepDebugSymbols`). Don’t remove that keep rule.

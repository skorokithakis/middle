# Middle agent guide

## purpose and scope
- This file is for coding agents working in this repository.
- Keep changes small, explicit, and consistent with existing code.
- This repository currently contains two code paths:
- `src/main.cpp`: ESP32-S3 firmware (Arduino via PlatformIO).
- `android/`: Android companion app that syncs, transcribes and processes recordings.

## repository facts discovered
- Build system: PlatformIO (`platformio.ini`).
- Firmware environment: `seeed_xiao_esp32s3`.
- Android unit tests live under `android/app/src/test/` (see test commands).
- No `.cursor/rules/`, `.cursorrules`, or `.github/copilot-instructions.md` files were found.

## cursor and copilot rules
- Cursor rules: none found in this repository.
- Copilot instructions: none found in this repository.
- If these files are added later, treat them as authoritative and update this guide.

## build, lint, and test commands
- Run all commands from repo root: `/home/stavros/Code/Hardware/middle`.

## firmware commands (platformio)
- Install PlatformIO Core if missing: `pipx install platformio` or equivalent.
- Build firmware: `pio run -e seeed_xiao_esp32s3`.
- Build and upload firmware over USB: `pio run -e seeed_xiao_esp32s3 -t upload`.
- Open serial monitor: `pio device monitor -b 115200`.
- Upload filesystem image (LittleFS): `pio run -e seeed_xiao_esp32s3 -t uploadfs`.
- Clean build artifacts: `pio run -e seeed_xiao_esp32s3 -t clean`.
- Print detected serial devices: `pio device list`.

## static analysis and linting
- There is no configured formatter or linter config checked into this repo.
- Use PlatformIO static checks for firmware when needed:
- `pio check -e seeed_xiao_esp32s3`.
- If you add a formatter or linter, document exact commands here.

## test commands
- Current state: Android unit tests exist under `android/app/src/test/`
  (`ActionTest`, `ActionMatcherTest`, `ActionRunnerTest`, `ClickActionRunnerTest`,
  `PipelinePolicyTest`, `PendantScanPolicyTest`, `FileTransferAttemptTest`,
  `WebhookClientTest`, `TimeParseClientTest`, `SpotifySearchClientTest`,
  `RecordingSaverTest`, `SpeechEndpointerTest`, `BatteryVoltageTest`,
  `RingButtonSequenceTest`); no firmware tests are present.
- Run all Android unit tests (from `android/`): `./gradlew :app:testDebugUnitTest`.
- Firmware test harness command (if tests are added under PlatformIO):
- Run all firmware tests: `pio test -e seeed_xiao_esp32s3`.
- Run a single firmware test by name: `pio test -e seeed_xiao_esp32s3 -f <test_name>`.

## style guidelines

## source of truth
- Firmware behavior is defined by code in `src/main.cpp`, not by `ARCHITECTURE.md`.
- Android sync behavior is defined by code in `android/`, not by TODO notes.
- Update docs when behavior changes, but do not change behavior to match stale docs.

## general
- Prefer clear, direct code over abstractions.
- Keep functions focused and small when possible.
- Avoid speculative infrastructure and unused helpers.
- Keep behavior deterministic and explicit.
- Preserve current protocol and storage compatibility unless a task requires migration.

## comments and documentation
- Keep comments minimal and only for non-obvious intent.
- Prefer comments that explain why a choice was made.
- Remove comments that restate code line-by-line.
- When changing commands or workflows, update this file in the same change.

## naming
- Use descriptive names with domain meaning.
- C++ (this repo): keep existing local style (`snake_case` functions and variables, lower-case local class names currently used in `main.cpp`).
- BLE UUID constants should remain explicit and grouped.

## imports and includes
- C++ includes belong at top of file.

## typing and interfaces
- C++: use explicit fixed-width types where protocol size matters (`uint8_t`, `uint16_t`, `uint32_t`).

## formatting
- Match existing formatting in each file.
- C++: keep brace and spacing style consistent with `src/main.cpp`.
- Keep logs concise and prefixed by subsystem tags already in use (for example `[ble]`, `[rec]`, `[flash]`).
- Serial output must use `\r\n` line endings (e.g. `Serial.printf("...\r\n")` and `Serial.println()` — note that `println` already appends `\r\n`).

## error handling
- Do not silently swallow errors.
- Fail fast for invariant violations.
- For device and BLE operations, log actionable context before returning.
- Keep recovery paths simple and explicit.
- Avoid broad exception handling unless boundary code needs it.

## firmware-specific conventions
- Maintain current sample rate and file format unless intentionally changing protocol.
- Recording storage format is IMA ADPCM (`.ima`) with a 4-byte little-endian
  sample-count header, consumed by the Android app.
- Keep command constants synchronized with the Android app.
- Any BLE command or characteristic change requires coordinated update in both the firmware and the Android app.
- Preserve LittleFS path normalization behavior.
- Keep memory allocation checks in recording paths.
- Be careful with timing loops and blocking delays, since they affect sample quality and transfer throughput.

## architecture and docs alignment
- If implementation changes behavior, update `ARCHITECTURE.md` in the same change.
- Keep protocol docs and actual chunk sizes consistent.
- Avoid stale comments that describe behavior no longer in code.

## version control expectations
- Keep diffs focused; avoid unrelated drive-by changes.
- Do not reformat entire files unless asked.
- Preserve user changes in a dirty tree unless explicitly told to revert them.
- Do not commit build artifacts under `.pio/` or generated recordings.

## change management for agents
- Before editing, read the relevant section in `src/main.cpp` or the matching Android source file fully.
- Prefer minimal diffs over broad rewrites.
- Do not rename files or symbols without clear benefit.
- Do not introduce new dependencies unless required by the task.
- If introducing a dependency, document why and how to run affected commands.

## validation checklist before finishing
- Firmware compiles: `pio run -e seeed_xiao_esp32s3`.
- If firmware protocol touched, verify matching constants in `android/app/src/main/java/com/middle/app/ble/BleConstants.kt`.
- If tests exist for touched area, run them.
- Confirm docs updated when behavior changes.

## notes for future improvements
- Add a real lint stack (`clang-format` or `clang-tidy` for C++).
- Add automated tests for sync protocol parsing and audio conversion.
- Add a minimal hardware-in-the-loop smoke test script for upload and BLE handshake.


## android app

- There's an Android companion app in android/, it saves and manages recordings.
- Debug builds sign with the committed `android/app/debug.keystore`, so they are
  reproducible across machines and no per-machine debug key is generated.
- When working on the Android app, try to install it when done, with
 `./gradlew installDebug`.
- Before pushing any change upstream, build the debug APK (`./gradlew assembleDebug`
  from `android/`) and copy `android/app/build/outputs/apk/debug/app-debug.apk` to
  `/mnt/htdocs/middle.apk`, replacing the existing file.
- Dependencies: Silero VAD (`com.github.gkonovalov.android-vad:silero`) is only
  published on JitPack, so `settings.gradle.kts` adds the `https://jitpack.io` repo.
- TAKE_PHOTO uses CameraX (`androidx.camera:camera-core`, `camera-camera2`,
  `camera-lifecycle`, version pinned in `android/app/build.gradle.kts`) for the
  rear-camera capture and save to `Pictures/Middle`.
- Build environment: the default Java 25 and the read-only `$HOME` break Gradle, so
  set `JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64`, `ANDROID_HOME=/home/stavros/.cache/android-sdk` and `GRADLE_USER_HOME=/home/stavros/.cache/gradle-home`.

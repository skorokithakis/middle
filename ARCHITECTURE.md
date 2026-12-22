# Middle — Architecture document

## Product concept

A small wearable pendant with a button and microphone. Press and hold the button, speak
your thought, release, and the recording is stored on-device and synced to your phone
over BLE when available.

---

## Repository layout

```
middle/
├── src/main.cpp          # ESP32-S3 firmware (Arduino via PlatformIO)
├── android/              # Android companion app (Kotlin + Jetpack Compose)
│   └── app/src/main/java/com/middle/app/
│       ├── ble/          # BLE managers, sync loops and foreground sync service
│       │   ├── BleConstants.kt         # UUIDs and command bytes (single source of truth for Android)
│       │   ├── PendantBleManager.kt    # Nordic BLE manager: scan, connect, sync orchestration
│       │   ├── IndexSyncLoop.kt        # Drives the vendor library for the Index 01 ring
│       │   └── SyncForegroundService.kt# Foreground service keeping BLE sync alive in background
│       ├── data/         # Recordings, actions, webhook client, pipeline queue, settings
│       │   ├── Action.kt               # Action data class + ALARM/CALENDAR/WEBHOOK/FAKE_CALL/PLAY_MEDIA/MEDIA_KEY/HANG_UP/TAKE_PHOTO/VOICE_ASSISTANT enum; list persisted as one JSON array string, click actions as one JSON object
│       │   ├── ActionMatcher.kt        # Pure ordered pattern/rest rules, no time parsing (unit tested)
│       │   ├── ActionRunner.kt         # Runs ALARM/CALENDAR/FAKE_CALL/PLAY_MEDIA/MEDIA_KEY/HANG_UP/TAKE_PHOTO/VOICE_ASSISTANT hits: time-parse, clock app, calendar write, Telecom fake call or call end, Spotify Web API search, media transport key, photo capture or voice assistant
│       │   ├── ClickActionRunner.kt    # Runs the action bound to a button click count (one best-effort attempt, no queueing)
│       │   ├── PipelineQueue.kt        # Durable transcribe-then-webhook jobs; runs the action phase after a transcription
│       │   ├── PipelinePolicy.kt       # Pure backoff/outcome rules (unit tested)
│       │   ├── Recording.kt            # Data class; parses filename for timestamp + duration
│       │   ├── RecordingsRepository.kt # StateFlow of recordings; encodes IMA→M4A on save
│       │   ├── RecordingSaver.kt       # Saves phone PCM16 as M4A then queues transcription/webhook
│       │   ├── Settings.kt             # EncryptedSharedPreferences wrapper (keys, toggles, calendar, actions, device); migrates the legacy webhook; version 2 JSON backup
│       │   ├── WebhookClient.kt        # OkHttp POST, Basic Auth from URL credentials, $transcript/$rest body substitution
│       │   └── WebhookLog.kt           # In-memory StateFlow log (max 50 entries) for the UI
│       ├── telecom/      # Fake incoming calls handed to Android Telecom
│       │   ├── FakeCallAccount.kt      # PhoneAccount handle/registration + Calling accounts settings opener
│       │   └── FakeCallConnectionService.kt # Managed ConnectionService: rings, answers, rejects, 45 s missed timeout
│       ├── audio/        # IMA ADPCM decoder, audio encoder, phone mic capture and VAD
│       │   ├── ImaAdpcmDecoder.kt      # Pure-Kotlin ADPCM decoder (mirrors firmware exactly)
│       │   ├── PhoneRecorder.kt        # AudioRecord mic capture → PCM16, 5-minute cap, optional endpointer
│       │   ├── SpeechEndpointer.kt     # Reframes PCM16 chunks into 1024-byte frames; continue/save/discard decisions
│       │   ├── SileroClassifier.kt     # Silero VAD adapter for SpeechEndpointer (JitPack dependency)
│       │   ├── CaptureEndReason.kt     # Why a mic capture ended (speech/no speech/cap/failed)
│       │   └── AudioEncoder.kt         # MediaCodec AAC encoder → M4A via MediaMuxer
│       ├── transcription/
│       │   ├── SpotifySearchClient.kt  # Spotify Web API client-credentials token + top-track search (play-media action)
│       │   ├── TimeParseClient.kt      # OpenAI chat completion that extracts a time/title as strict JSON (gpt-5.6-luna)
│       │   └── TranscriptionClient.kt  # OpenAI, ElevenLabs or Soniox speech-to-text via raw OkHttp (Soniox uploads, polls, then deletes)
│       ├── ui/           # Compose screens
│       │   ├── ActionsScreen.kt        # Ordered action list; add by type, edit pattern/stop/webhook/fake-call (voice picker and preview)/play-media/hang-up/take-photo, reorder/delete; contact picker, calendar picker, ANSWER_PHONE_CALLS and CAMERA prompts and overlay-permission card
│       │   ├── FakeCallVoice.kt        # Screen-scoped TextToSpeech listing the installed voices and previewing a fake call's message
│       │   ├── RecordingsScreen.kt     # List of recordings with play/share/delete/retry-pipeline
│       │   ├── SettingsScreen.kt       # Provider/API key, Spotify Client ID/Secret, toggles, sync device and ring picker, settings backup export/import
│       │   ├── LogScreen.kt            # Pipeline and webhook delivery log (monospace, error-coloured)
│       │   └── theme/Theme.kt          # Material3 theme
│       ├── viewmodel/
│       │   ├── ActionsViewModel.kt     # Reads/writes the ordered action list; adds by type with its default pattern, moves, lists calendars for the picker
│       │   ├── RecordingsViewModel.kt  # Playback (MediaPlayer), delete, manual pipeline retry
│       │   └── SettingsViewModel.kt    # Thin wrapper exposing Settings as StateFlows; reads bonded devices for the ring picker; reads/writes backup files
│       ├── MainActivity.kt             # Permission request, starts SyncForegroundService, nav host
│       ├── AssistActivity.kt           # System ASSIST/VOICE_COMMAND target: VAD mic capture in a dialog card
│       ├── PhotoCaptureActivity.kt     # No-UI rear-camera capture for TAKE_PHOTO actions, saves to Pictures/Middle
│       ├── BootReceiver.kt             # Restarts SyncForegroundService after reboot when permissions allow
│       └── MiddleApplication.kt        # App singleton: RecordingsRepository, PipelineQueue, notification channels
└── platformio.ini        # PlatformIO build config
```

---

## Stack

### Firmware (`src/main.cpp`)
- **Platform**: ESP32-S3 (esp32-s3-devkitc-1)
- **Framework**: Arduino via PlatformIO (`platformio.ini`)
- **BLE**: Arduino BLE wrapper over NimBLE; `ble_gatts_notify_custom()` called
  directly to enable retry on mbuf exhaustion (the Arduino wrapper aborts on
  non-zero return, causing ~70–80% data loss).
- **Storage**: LittleFS (~3 MB partition, `huge_app.csv`)
- **Audio**: INMP441 I2S MEMS mic; IMA ADPCM encoding at 16 kHz mono (~8 KB/s)
- **Concurrency**: FreeRTOS — sampling loop on core 1, flash writer task on core 0
- **Power**: CPU at 80 MHz (`board_build.f_cpu` in `platformio.ini`), the
  minimum Bluetooth allows, and BLE transmit power at 0 dBm. Both are set to
  save battery; the chip is either fully awake or in deep sleep, with no light
  sleep in between.

### Android app (`android/`)
- **Language**: Kotlin 2.2.21 (AGP 8.13.2, Gradle 8.14.3)
- **UI**: Jetpack Compose + Material3 (`compose-bom:2025.09.00`)
- **Navigation**: `navigation-compose` with a `ModalNavigationDrawer` (hamburger menu)
- **BLE**: Nordic BLE library (`no.nordicsemi.android:ble:2.7.4` + `-ktx`) for the
  pendant; haversine Android library (`io.github.coredevices.haversine:haversine-android`)
  for the Index 01 ring
- **HTTP**: OkHttp 4.12.0 (webhook delivery and transcription API calls)
- **Transcription**: OpenAI, ElevenLabs or Soniox API via OkHttp (raw HTTP, not SDK)
- **Storage**: Encrypted SharedPreferences (`security-crypto`) for API key and all
  settings; plain JSON job files under `filesDir/pipeline/` for the queue;
  M4A files under `filesDir/recordings/`
- **Playback**: `MediaPlayer` (standard Android, not ExoPlayer despite the dependency)
- **Audio encoding**: `MediaCodec` AAC encoder + `MediaMuxer` → M4A (not MP3, because
  Android has no built-in MP3 encoder; all three transcription providers accept M4A)
- **Speech detection**: Silero VAD (`com.github.gkonovalov.android-vad:silero:2.0.10`,
  only published on JitPack) drives automatic capture stop for the phone mic and the
  system-assistant path
- **SDK levels**: minSdk 26 / targetSdk 35 / compileSdk 36 (compileSdk 36 because the haversine AAR declares minCompileSdk 36)

---

## BLE protocol

**Service UUID**: `19b10000-e8f2-537e-4f6c-d104768a1214`

| Characteristic | UUID suffix | Properties | Purpose |
|---|---|---|---|
| File Count   | `0001` | Read        | Number of pending recordings on flash (uint16 LE) |
| File Info    | `0002` | Read        | Byte size of the file currently being sent (uint32 LE) |
| Audio Data   | `0003` | Notify      | Chunked IMA ADPCM stream (MTU-sized packets) |
| Command      | `0004` | Write       | Commands from phone to pendant |
| Voltage      | `0005` | Read        | Battery millivolts (uint16 LE); optional — older firmware may omit it |
| Pairing      | `0006` | Read+Write  | Ownership token: read returns 0x00 (unclaimed) or 0x01 (claimed); write sends 16-byte token |
| Click Count  | `0007` | Read        | Clicks in the last completed button gesture (uint8, 1–3). Reads 0 for an unauthenticated connection without clearing; an authenticated read returns the count and clears it |

**Commands**: `REQUEST_NEXT=0x01`, `ACK_RECEIVED=0x02`, `SYNC_DONE=0x03`, `START_STREAM=0x04`

**MTU**: Firmware requests 517; chunk size = MTU − 3 (ATT header overhead).

**Sync sequence** (per file):
1. Phone reads `Pairing` characteristic; if pendant is unclaimed (0x00), phone writes a fresh 16-byte random token and stores it + the MAC. If pendant is already claimed (0x01) and the phone has a stored token, phone writes the stored token; firmware disconnects if it doesn't match.
2. Phone reads `Click Count`; the authenticated read returns the last gesture's count and clears it, and a count above 0 runs the shared click slots off the sync path.
3. Phone reads `File Count`.
4. Phone writes `REQUEST_NEXT`; firmware opens the file and sets `File Info` but does not stream yet.
5. Phone waits 100 ms, then reads `File Info` for expected byte count.
6. Phone writes `START_STREAM`; firmware begins sending the file as BLE notifications.
7. Phone reassembles chunks until `expected_size` bytes received. An attempt fails
   after 10 s without a chunk, counted from `START_STREAM` and then from the last
   chunk; there is no limit on the total transfer time.
8. Phone writes `ACK_RECEIVED`; firmware deletes the file from flash.
9. Repeat for each file.
10. Phone writes `SYNC_DONE` as the last thing it sends. After a transfer it
    turns audio notifications off first; with no files it never turned them on
    and writes `SYNC_DONE` straight after the file count. The firmware
    deauthenticates and disconnects the client when it processes an
    authenticated `SYNC_DONE`; see Firmware device lifecycle for what follows.

The app builds one `PendantBleManager` per sync and calls `close()` on it when
the sync ends, on every path. The Nordic library registers a pairing-request
broadcast receiver in the manager's constructor and only `close()` unregisters
it, so a manager that is only disconnected leaks one receiver per sync until
Android's limit of 1000 receivers crashes the app.

**Retry**: up to 3 attempts per file, each on the same connection. An attempt
drops every chunk that arrives before it writes `START_STREAM`, so a chunk still
in flight from the abandoned stream is not counted into the next attempt. Arming
before the write does not prove that every chunk received afterwards belongs to
the new attempt; it only stops the first chunk of the new stream from being lost
to the command's ATT response.
Firmware retries each notification up to 200 times (5 ms delay) on mbuf
exhaustion and then ends the stream silently, which is why silence has to be the
failure signal.

---

## Audio pipeline

```
INMP441 (I2S, 32-bit stereo) → left channel >> 16 → int16 PCM
  → IMA ADPCM encoder (firmware, src/main.cpp)
  → packed nibbles in LittleFS (.ima file, 4-byte sample-count header)
  → BLE notify stream
  → reassembled on Android
  → IMA ADPCM decoder (android/.../ImaAdpcmDecoder.kt)
  → signed 16-bit PCM
  → AAC/M4A (MediaCodec, Android)
  → optional transcription (OpenAI gpt-4o-transcribe, ElevenLabs scribe_v2 or Soniox stt-async-v6)
  → optional actions (ActionMatcher → ActionRunner: clock app, calendar event, fake call or play media)
  → optional per-action webhook delivery (POST with a JSON body template, $transcript/$rest)
```

**File format**: `.ima` — 4-byte little-endian uint32 sample count, followed by
packed IMA ADPCM nibbles (low nibble first, two samples per byte).

**Sample rate**: 16 kHz mono. Approximate data rate: ~8 KB/s ADPCM on flash,
~8 KB/s AAC at 64 kbps on Android.

**Startup discard**: first 1600 samples (~100 ms) are discarded after I2S init
to skip the INMP441's internal startup transient.

**Minimum recording**: presses shorter than 1000 ms save nothing. A press under
400 ms is delivered to the phone as a click instead (see Button gestures); a
press of 400 ms or more is not a click and drops any clicks counted before it.

---

## Pipeline queue

Transcription and webhook delivery are handled by
`android/.../data/PipelineQueue.kt`; `PipelinePolicy.kt` holds the pure
backoff and outcome rules (unit-tested by `PipelinePolicyTest.kt`).

Key details:
- One JSON job file per recording under `filesDir/pipeline/` (survives process
  death). The file stores the stage: `TRANSCRIBE`, `RUN_ACTIONS` or `WEBHOOK`,
  and for a `WEBHOOK` job the ordered `webhookActionIds` still to deliver. The
  old `filesDir/webhooks/` format is discarded on startup, not migrated.
- A saved recording is enqueued at `TRANSCRIBE`; a successful transcription runs
  the action phase (see Actions), then advances the job to `WEBHOOK` with the
  matched WEBHOOK action ids, or deletes the job when none matched.
- Webhook delivery walks the ids in order. An id leaves the job only when it
  succeeds or is abandoned, so a retried id stays first and later ids cannot
  overtake it; an id whose action was deleted, disabled or blanked is skipped.
  If the job file was removed (recording deleted), delivery stops without
  recreating it.
- A manual retry always replans from the recording: a recording with no
  transcript is queued at `TRANSCRIBE`, and one whose transcript already exists
  is queued at `RUN_ACTIONS`, which re-runs the full action phase and then
  advances to `WEBHOOK` exactly as a successful transcription would. An existing
  `WEBHOOK` job is replaced, so an ALARM re-fires. `RUN_ACTIONS` rewrites itself
  as `TRANSCRIBE` when the transcript is missing at run time, and drops the job
  when the recording is gone. A `TRANSCRIBE` job whose transcript is already on
  disk (a crash between saving it and advancing the job) is still planned by
  pattern only, so a crash cannot re-fire an alarm.
- Backoff is in memory, not persisted: starts at 2 s, doubles per failed
  attempt, capped at 30 minutes. A restart resets per-job state.
- A missing API key is not an attempt: it waits a fixed 60 s recheck instead of
  the attempt backoff.
- A `ConnectivityManager` callback provides an advisory offline gate. A job
  parked offline is let through once it has been offline for the 30-minute cap,
  so a wrong offline signal cannot hold it forever.
- Error classes: transcription errors are transient (retry), auth (401/403,
  skips the rest of this pass), or bad-file (400/413/415/422, drops the job).
  A blank transcript from any provider is no-speech: the job is dropped with an
  info line in the in-app log and no transcript is saved; manual retry still
  re-queues it. A missing text field or unparseable JSON stays transient.
  Webhook responses are success, drop (4xx except 408/429), or retry. Nothing
  is abandoned except transcription bad-file, no-speech and webhook 4xx.
- The transcription provider is read from Settings for every attempt: OpenAI
  (`gpt-4o-transcribe`) and ElevenLabs (`scribe_v2`) return the text in the POST
  response. Soniox (`stt-async-v6`) uploads the audio, polls the job once a
  second for up to 2 minutes, fetches the transcript, then deletes the
  transcription and the uploaded file on success and on failure; a cleanup
  failure is logged and never fails a transcript that was already fetched.
- HTTP delivery is in `WebhookClient.kt` (OkHttp, 10 s connect / 30 s read
  timeout, Basic Auth extracted from URL credentials). The body template
  substitutes `$transcript` and `$rest` (JSON-escaped, single pass) and defaults
  to `{"phrase": "$transcript"}`.
- Manual retry is available from `RecordingsViewModel.retryPipeline()` (triggered
  from the recordings list UI).

---

## Actions

Actions are user-defined rules that run once against a transcript after it is
produced, before any webhook delivery. `Action.kt` is the data class and the
`ALARM`/`CALENDAR`/`WEBHOOK`/`FAKE_CALL`/`PLAY_MEDIA`/`MEDIA_KEY`/`HANG_UP`/`TAKE_PHOTO`/`VOICE_ASSISTANT`
enum,
`ActionMatcher.kt` holds the pure ordered matching rules (unit-tested by
`ActionMatcherTest.kt`; `ActionTest.kt` covers JSON parsing and
round-tripping), `ActionRunner.kt` performs the
ALARM/CALENDAR/FAKE_CALL/PLAY_MEDIA/MEDIA_KEY/HANG_UP/TAKE_PHOTO/VOICE_ASSISTANT
side effects
(unit-tested by
`ActionRunnerTest.kt`), and `TimeParseClient.kt` asks the model for a time
(unit-tested by `TimeParseClientTest.kt`). A separate `ClickActionRunner.kt`
runs one action for a button click (see Button clicks).

Key details:
- The whole list is one JSON array string under a single `Settings` key
  (`actions`), and the array order is the evaluation order. An absent key reads
  as an empty list; an entry with an unknown type or malformed fields is skipped
  and logged rather than failing the list.
- Every action has a case-insensitive regex `pattern`, an `enabled` flag and a
  `stop` flag. `WEBHOOK` actions also carry `webhookUrl` and
  `webhookBodyTemplate`; `$rest` is the transcript after that pattern's match,
  trimmed (empty for the `.*` catch-all). `FAKE_CALL` actions also carry the
  caller `callerName`, `callerNumber`, the spoken `message` and the `voiceName`
  (all serialized always and read as empty when absent); a blank `voiceName`
  means the engine's default voice. `PLAY_MEDIA` actions carry no extra
  fields: their query is
  `$rest`. Its default pattern is `^play\b`, anchored at the start so a normal
  note like "I will play tennis" does not fire.
- Evaluation happens exactly once, in
  `PipelineQueue.advanceAfterTranscription()` on the only successful
  transcription of a recording, on the IO dispatcher. `ActionMatcher.plan()`
  walks the list in order and collects each enabled action whose pattern matches,
  up to and including the first hit with `stop = true`. An invalid pattern is
  reported and never matches, but does not stop the list.
- `stop` is applied optimistically: if a stopping ALARM/CALENDAR/PLAY_MEDIA hit
  produces nothing (no time, LLM failure, blank query), evaluation resumes after
  it with `ActionMatcher.planFrom()`. WEBHOOK hits are collected into the job's
  `webhookActionIds`, for delivery in that order.
- ALARM/CALENDAR need an OpenAI key: `TimeParseClient` sends the whole transcript,
  the local date/time, weekday and zone, and the command kind (`CommandKind.ALARM`
  for an ALARM hit, `CommandKind.REMINDER` for a CALENDAR hit), and asks the
  `gpt-5.6-luna` model for a strict JSON object `{start, end, allDay, title}` with
  local `YYYY-MM-DDTHH:MM` times. An explicit am/pm or 24-hour time is taken
  literally; a bare hour is read as a morning time for an alarm and as a time in
  the 08:00–22:00 waking range for a reminder, with the nearest future reading
  winning when both are plausible. A missing key, an HTTP/parse failure, or a null
  start posts an info notification and counts as no result.
- An ALARM starts the system clock app with `AlarmClock.ACTION_SET_ALARM`
  (hour/minute, `EXTRA_SKIP_UI`, the parsed title or app name). A time more than
  24 hours ahead is rejected (exactly 24 hours is allowed); an all-day command
  has no clock time and is treated as no time.
- A CALENDAR writes directly to the calendar chosen in Actions (its
  `calendarId`) through `CalendarContract.Events`, without opening the calendar
  app. A timed event uses the parsed end, or half an hour after the start, in the
  system zone, and adds a `CalendarContract.Reminders` row at 0 minutes. An
  all-day event sets `ALL_DAY=1`, timezone `UTC`, and spans UTC midnight of the
  date to UTC midnight of the next date; the parsed time of day is ignored. A
  missing or failed reminder row is logged but does not fail the event.
- A FAKE_CALL hands the call to Android Telecom through Middle's managed
  calling account (`telecom/FakeCallAccount.kt` and
  `telecom/FakeCallConnectionService.kt`, declared in `AndroidManifest.xml` with
  `BIND_TELECOM_CONNECTION_SERVICE`). The account is registered with
  `CAPABILITY_CALL_PROVIDER` and stays disabled until the user enables it once
  in the system Calling accounts settings. The enabled state cannot be read
  without a phone permission, so the action just attempts the call: while the
  account is not enabled, `addNewIncomingCall` throws a `SecurityException`,
  which the action logs, turns into an info notification and treats as no
  result. Otherwise
  `TelecomManager.addNewIncomingCall` is called with the `tel:` address from
  `callerNumber` and the caller name and spoken `message` in custom extras, and
  the system dialer shows its own incoming-call screen with the user's ringtone
  and DND rules. No overlay permission is needed. The connection rings for 45 s,
  then disconnects as missed; answering activates it, rejecting or disconnecting
  ends it.
- An answered FAKE_CALL speaks its `message` through `android.speech.tts.TextToSpeech`
  as call audio. The engine is created when the connection starts ringing (so it
  is initialised by the time the user answers) and is set to
  `USAGE_VOICE_COMMUNICATION`/`CONTENT_TYPE_SPEECH`. The action's `voiceName` is
  selected when the engine lists it; a blank name keeps the engine default, and
  an unknown name (the voice was uninstalled after the action was saved) is
  logged and also keeps the default. On answer, after a 1 s
  delay, the message's non-blank lines are queued in order with a 2 s silent
  pause after each (4 s after the last), and the final pause's completion queues
  the next cycle, so it repeats until the call ends. A blank message or a failed
  TTS init stays silent and is logged. Any reject, disconnect or missed-call
  timeout stops and shuts the engine down and drops pending callbacks. The
  Actions screen keeps one `TextToSpeech` instance of its own to list the
  installed voices for the picker and preview the first non-blank message line;
  it offers the device language's offline, installed voices sorted by name, plus
  "Default" and any saved name that is no longer installed.
- A PLAY_MEDIA resolves `$rest` through Spotify. "Liked songs" and "my liked
  songs" (case-insensitive) skip the search and open the fixed
  `spotify:collection:tracks` URI, labelled "Liked Songs"; a client-credentials
  token cannot read the user's library, so the saved-tracks URI is the only way
  to reach them. Any other query is searched on Spotify's Web API:
  `SpotifySearchClient` fetches a client-credentials token (Basic auth with the
  Client ID/Secret configured in Settings, body `grant_type=client_credentials`,
  one token per play, never cached or logged), then calls
  `GET /v1/search?q=…&type=track&limit=1` with the Bearer token and takes the
  first `tracks.items[0]` as `artist - name`. The URI is opened with
  `Intent.ACTION_VIEW` addressed to `com.spotify.music`, carrying the app's
  package as `EXTRA_REFERRER`, so the Spotify app comes to the front and starts
  playback. Like the alarm, that start needs the overlay permission; without it
  a tap-to-play notification with the same "Playing …" text is posted instead.
  A blank query, a missing Client ID/Secret, an empty result, a failed search
  and a missing Spotify app each post a distinct info notification and count as
  no result.
- A HANG_UP ends the active call, or rejects one that is ringing, with
  `TelecomManager.endCall()`. It needs API 28+ and the `ANSWER_PHONE_CALLS`
  runtime permission; a missing permission, an older SDK or an unavailable
  Telecom manager each log under `[action]`, post a distinct info notification
  and count as no result. Once `endCall` is invoked the action counts as a
  result so `stop` behaves predictably; `endCall`'s `false` (no call to end) is
  only logged. `endCall` is deprecated since API 29 but is still the only way to
  end a call without being the default dialer, so the warning is suppressed
  locally.
- A TAKE_PHOTO starts `PhotoCaptureActivity`, a no-UI activity in its own task
  (excluded from recents, like the assistant popup), and takes one photo with
  CameraX's `ImageCapture` on the rear camera. The activity writes straight
  through `MediaStore` to `Pictures/Middle` as a JPEG: Android 10+ uses
  `RELATIVE_PATH`, while Android 9 and below need an explicit `DATA` path and
  `WRITE_EXTERNAL_STORAGE`. Android 11+ blocks camera access from a background
  service, so the activity performs the capture; starting it from the background
  needs the overlay permission, and without it a tap-to-take-photo notification
  is posted instead. A missing `CAMERA` permission posts an info notification
  and counts as no result. The activity sets show-when-locked and
  turn-screen-on, posts a success notification (or an info notification on
  failure), and always finishes, including after a 15 s timeout. Failures log
  under `[action]` and through `WebhookLog`.
- A VOICE_ASSISTANT starts the phone's voice assistant with an implicit
  `Intent.ACTION_VOICE_COMMAND` carrying `FLAG_ACTIVITY_NEW_TASK`, exactly as a
  Bluetooth headset sends it: no package and no chooser filtering, so Android's
  own chooser (with its "Always" option) decides, and Middle's `AssistActivity`
  competes like any other assistant. Starting it from the background needs the
  overlay permission; without it a tap-to-open-assistant notification carries
  the same intent, so the tap opens whatever the system resolves for it (the
  user's chosen assistant, or the system chooser, which may include Middle's
  `AssistActivity`) rather than Middle's main screen, and a failure after that
  tap happens outside the app and is not reported. A missing handler
  (`ActivityNotFoundException`) or a refusal (`SecurityException`) on the direct
  background start logs under `[action]`, logs through `WebhookLog`, posts an
  info notification and counts as no result. The type is offered only as a
  button click choice, never as a transcript action, so it has no default
  pattern.
- The clock app is only started when the app can draw overlays. Without
  `SYSTEM_ALERT_WINDOW` the alarm is posted as a notification the user taps;
  `ActionsScreen.kt` shows a card to grant it. The alarm intent needs
  `com.android.alarm.permission.SET_ALARM`, reminders need
  `READ_CALENDAR`/`WRITE_CALENDAR`, take photo needs `CAMERA` (plus
  `WRITE_EXTERNAL_STORAGE` on Android 9 and below), and hang up needs
  `ANSWER_PHONE_CALLS`;
  requested from the Actions screen when the action is added or a hang-up click
  count is picked.
- All action notifications use the `middle_actions` channel. Successes, the
  tap-to-set alarm, tap-to-play media, tap-to-take-photo and
  tap-to-open-assistant use ID 5 so a later result replaces the pending one;
  failures and other info use ID 6 so they cannot replace it. Failures and other
  info open the app's main screen when tapped; the tap-to-set alarm,
  tap-to-play media and tap-to-take-photo re-send their own intent instead, and
  the tap-to-open-assistant re-sends `ACTION_VOICE_COMMAND`, so it opens whatever
  the system resolves for it (the user's chosen assistant, or the system chooser,
  which may include Middle's `AssistActivity`) rather than Middle's main screen.
  A failure after that tap happens outside the app and is not reported.
- The legacy global webhook settings are migrated into a catch-all WEBHOOK
  action (`pattern = ".*"`, `stop = false`) by
  `Settings.migrateGlobalWebhookToAction()`. A non-empty legacy URL migrates
  whether or not it was enabled, and the action's `enabled` flag mirrors the
  legacy `webhookEnabled`; the migration guard is the only thing that stops a
  duplicate. It runs on `MiddleApplication`
  startup and again at the end of every backup import, and it appends the new
  action so existing rule order is preserved; the legacy keys are then cleared
  and a guard stops it repeating. A version 1 backup's webhook is migrated the
  same way.
- Action handling is best-effort: a runner exception on one ALARM/CALENDAR hit
  is logged and treated as producing nothing, so the ids already collected are
  kept and planning continues. If the phase still throws outside a single hit,
  it falls back to collecting WEBHOOK ids by pattern alone; with no matching
  WEBHOOK action the job is deleted.
- A manual retry runs the action phase again from the existing transcript, so an
  ALARM re-fires and webhooks are collected anew; it never re-transcribes. The
  retry only writes the job file and wakes the worker, so the runner never blocks
  the main thread. A `TRANSCRIBE` job whose transcript is already on disk (a
  crash between saving it and advancing the job) is still planned by pattern
  only. `$rest` is recomputed at delivery with `ActionMatcher.restFor()`.

---

## Sync device selection

The app syncs from the devices chosen by the `deviceType` setting: `pendant`,
`ring`, or `both`. Pendant is the default so existing installs keep working. An
older build that reads `both` falls into its pendant branch, which is accepted.

`SyncForegroundService` runs `runPendantSyncLoop()` (the original custom-GATT
scan loop) and/or `runRingSyncLoop()` (which drives `IndexSyncLoop` and the
vendor haversine library), each in its own long-lived job. The two loops share
nothing at the transport level; the only seam is `RecordingsRepository`, which
both feed. `Settings.usesPendant()` and `Settings.usesRing()` are the single
definition of which loops a device type wants, used by the service and the
screens.

A device type change starts or stops only the loops whose wanted state changed.
A change from pendant to both keeps the running pendant loop, so an in-flight
pendant sync and its scan carry on. A change from both to ring keeps the running
ring loop, so its vendor session is not interrupted. The in-flight pendant sync
and the pendant scan belong to the pendant loop and are stopped only with it, so
the ring loop never touches either. A ring address change restarts only the ring
loop, keeping the pending index reset and the bounded teardown wait; the new
loop waits for every earlier ring loop's teardown before it starts, so two
vendor sessions do not run at once across a switch. If a vendor session does not
stop within the timeout, a warning is logged and the loop carries on, so a stuck
vendor can still overlap its replacement, as before.

An SOS reset clears the ring's collection store and always requires a new
pairing. `SyncForegroundService` listens for
`BluetoothDevice.ACTION_BOND_STATE_CHANGED` for its whole lifetime, with the
exported flag because on API 33 and above the Bluetooth process's broadcast is
otherwise suppressed, and uses the API 33 device getter with the older one
below. When the selected ring becomes bonded, it clears
`lastSuccessfulCollectionIndex` immediately — also when the current device type
does not use the ring — and, if the ring is in use, restarts the ring loop. The
fresh loop repeats the reset once the old session has stopped, so that session
cannot commit an index over it. A re-pair sets `ringBacklogDecided` in the same
write as the reset, because the ring's store was just cleared and everything on
it is new; an address change still skips the
backlog. If both are pending, the latest change decides: changing to another
ring skips its backlog, while re-pairing the selected ring imports its cleared
store. A `BOND_BONDED` broadcast whose previous state was already bonded is
ignored.

Each loop restarts itself after a failed or finished session, and the service
cancels the loop when its wanted state goes away, so no app restart is needed.
The ring loop waits 30 seconds between attempts: each restart is a scan start by
the vendor library, and the five-starts-in-30-seconds quota is shared with the
pendant loop, so a fast retry loop would silently stop the pendant scan. Both
paths hand each saved recording to the process-wide `PipelineQueue` (via
`MiddleApplication`), which transcribes and delivers it outside the sync
session, so a cancelled session cannot affect an in-flight job.

The recordings screen's status bar is shown for every choice. The pendant fills
in its status text and its voltage characteristic's reading. The ring
deliberately shows a fixed `Index` label rather than transfer progress (the
vendor does report per-collection status, but the bar does not surface it) and
reads voltage from the `batteryVoltageMilliV` field of the vendor's collection
metadata during a transfer. It is a per-collection value, not a live battery
query. In both mode the card has two lines: the pendant's status text with its
voltage, then the `Index` label with the ring's voltage. Only the pendant loop
writes the status text and the foreground notification while it runs; the ring
loop writes its fixed `Waiting for ring…` text only in ring mode.

Readings are tracked per device (the pendant, plus the ring's address), one
tracker per device slot, so the pendant and the ring keep their own displayed
values while both loops run and switching device type or ring never shows
another device's value.
Each device's last reading is also persisted under that same per-device key, so
the selected device's value is shown again after an app or service restart. The
pendant keeps its original stored key so an upgrade preserves a value saved
before readings were stored per device; a ring that has never reported one
shows `N/A`. For the ring a missing (null or zero) reading leaves the current
value alone instead of becoming `0.00V` and is not persisted; the pendant path
is unchanged, so a non-null pendant 0mV still displays and persists as `0.00V`
and still runs the low-battery alert. Only the pendant's low-battery alert is
posted; the ring has no alert.

`BootReceiver` restarts `SyncForegroundService` after `BOOT_COMPLETED` when the
runtime permissions it needs are already granted; otherwise the user must open
the app so it can request them.

`Settings` exposes `addSessionChangeListener`/`removeSessionChangeListener`
because `EncryptedSharedPreferences` change listeners only fire on the writing
instance, and the settings UI and the service each build their own `Settings`.
The change carries its kind so a repeated device type write restarts nothing
while a ring address write always invalidates the running ring session.

---

## Button clicks

The pendant and the ring both report button gestures as a click count, and the
app runs the same slots for either device.

The Index 01 ring reports button presses through the vendor's transfer statuses,
not as a separate command. `IndexSyncLoop` feeds every `TransferStatus` to the
vendor's `ButtonSequenceDebouncer`, which merges the ring's partial sequences
over a 700 ms window into whole gestures; when a gesture completes,
`parseRingButtonClickCount()` turns it into a click count. Only sequences made
entirely of `short` presses count: a `long` token means a hold (or the first half
of hold-to-record), and counts outside 1..3 are not clicks. The longer partial
sequence can arrive after the vendor's window, so the debouncer can emit "2
clicks" and then "3 clicks" for one triple-click. To stop both actions running,
the app runs 3 clicks at once but holds 1 or 2 clicks for 200 ms
(`RING_CLICK_HOLD_MILLIS`); a higher click count that arrives in that time
replaces the held one. The pendant reports a
finished gesture by keeping the count in the `Click Count` characteristic until
an authenticated read collects it (see Button gestures above).

`Settings.clickActions` maps each count (1, 2, 3) to at most one `Action`,
persisted as one JSON object under a single preference key. A click with no bound
action, or one whose action is disabled, does nothing.

`Settings.hangUpClickCount` (0 = off, the default) is a separate setting, not a
slot: its click first tries to end a call through `ActionRunner.endCall()`. When
a call was ended the click stops there and the bound slot action is skipped; when
there was no call to end (or the override is off, or the click is another count)
the slot runs as usual. The override applies even when no action is bound to that
count. The Actions screen offers Off / 1 / 2 / 3 in the Button clicks section and
asks for `ANSWER_PHONE_CALLS` when a non-Off count is picked.

A click is a bare collection: it carries no audio and no transcript, so it is not
run through the durable pipeline queue. The ring delivers each click through
`IndexSyncLoop`'s `onClicks` callback; the pendant path in
`SyncForegroundService` reads the count once the pairing token is accepted, before
the file count. Either path launches `ClickActionRunner` on the service scope's
IO dispatcher — deliberately not a ring session's scope, so a session restart or a
file transfer cannot cancel or delay an in-flight webhook.
The runner reads the bound action and:

- `WEBHOOK`: one best-effort POST via `WebhookClient` with `$transcript` and
  `$rest` both empty and the action's body template (or the default). There is no
  queueing and no retry; a blank URL is logged and skipped. The outcome is logged
  through `WebhookLog`.
- `FAKE_CALL` / `MEDIA_KEY` / `TAKE_PHOTO` / `VOICE_ASSISTANT`: run directly
  through `ActionRunner` with an empty transcript.
- `ALARM` / `CALENDAR` / `PLAY_MEDIA`: logged and ignored because a click has no
  transcript; the click-action UI never offers them.
- `HANG_UP`: logged and ignored; hang up is a setting now. A HANG_UP bound to a
  click slot by an earlier build (or supplied by a hand-edited backup) is
  therefore inert.

Each click is caught individually, so a failure is logged and can never crash the
sync service. A non-audio collection is not followed by `TransferComplete`, so
`IndexSyncLoop` commits the click's collection index at
`TransferStatus.TransferTypeDetermined`; without that the ring would re-deliver
the same click every session.

---

## Button gestures

Presses are counted by a GPIO interrupt on the button pin (any edge), installed
at the top of `setup()` before the NVS and LittleFS work. `loop()` blocks for the
whole of a recording and for every file create, scan and delete, so a tap that
both starts and ends inside one of those blocks would never reach its 20 ms poll.
The handler is registered with `ESP_INTR_FLAG_IRAM`, because this core is built
without `CONFIG_ARDUINO_ISR_IRAM`: `attachInterrupt()` would register a non-IRAM
interrupt that the flash driver masks for every page write and erase, which is
exactly when a click is most likely to be missed. The handler therefore lives in
IRAM, touches only DRAM, and reads the GPIO input register instead of
`digitalRead()` (both that and `.rodata` live in flash).

The handler is stateless: every edge is pushed to a lock-free queue with its
timestamp and the level it found, and `loop()` owns all button state. Splitting
that state between the interrupt and `loop()` let the two disagree about the
button, and a disagreement could block a finalize or a sleep forever. `loop()`
drains the queue in order, applies the 30 ms debounce there (measured against
the previous physical edge), and builds presses with their start and duration.
After every drain it reconciles against the live pin: a button it thinks is down
while the pin is HIGH is released at the last edge time (or now), and one it
thinks is up while the pin is LOW is pressed now. A dropped edge or a debounced
one therefore costs accuracy at worst, never a stuck state.

Every press still starts the microphone at once, from the same pin poll that
always did (`record_from_button()`). The duration decides afterwards what the
phone is told:

| Press duration | Result |
|---|---|
| under 400 ms | click, counted into the open gesture |
| 400 ms or more | not a click, and drops the clicks counted before it |

Gesture rules, all in edge order:

- A press that starts more than 400 ms after the previous release begins a new
  gesture even when both presses arrive in one drain: the open count is
  finalized first, and a discard ends before this press is classified.
- A count of 1, 2 or 3 is delivered once 400 ms pass with the button up.
- A fourth click drops the gesture and enters a discard state, which swallows
  clicks until a real 400 ms gap with no press at all; a press that starts after
  that gap clears it and begins a fresh gesture. The discard only affects
  classification, so it never holds sleep off.

Clicks live in RAM only. A finalized count brings BLE up through
`start_ble_if_needed()`, which otherwise only advertises while recordings are
pending, and the phone reads it from the `Click Count` characteristic. An
unauthenticated read returns 0 without clearing it; an authenticated read
returns the count and clears it in one atomic exchange so a concurrent finalize
cannot lose a click. Advertising is not started while the firmware knows of a
connected client: that phone already owns the session. (The stack reports a
connection late, so advertising can still start in that gap; the check
described below stops it.) Finalizing therefore refreshes
the 10 s BLE window itself rather than relying on the advertising start, so a
phone that is already attached still has time to read the count. While a count
is pending and that window is active neither sleep path runs; the 30 s hard
deadline remains the absolute bound, because a click is not worth staying awake
for. A pending count also keeps advertising alive after a disconnect on the same
10 s window a recording gets, so the disconnect cannot end the session before
the phone has read it. If the pendant deep-sleeps first the click is lost, which
is intended: the phone runs a click action when it arrives, and one that arrives
minutes late would fire against the wrong moment.

Only one client can own a session. `onConnect()` disconnects a second peer
immediately without touching `client_connected` or `connection_authenticated`,
and `onDisconnect()` only clears state and may request a sleep when the
disconnecting handle is the owner's. Every privileged characteristic callback
(pairing write, command write, click count read) also compares the descriptor's
connection handle with the owner before touching session state. The ownership
check uses the descriptor handle because the NimBLE backend keeps `m_connId`
from the last connect and does not update it on disconnect; every disconnect in
the firmware targets the stored owner handle for the same reason.

Advertising is handed back by a level-triggered check at the end of every
`loop()` pass: when no client is connected, no recording runs, something is
waiting (files or a count), the BLE window is active and the radio is not
already advertising, it starts advertising. None of the connect, disconnect or
recording paths has to win a race to restart it, and the check never touches
the sleep timers, so only the initial bring-up extends the window.

The same check stops advertising while a client is connected, because "no
client and not advertising" does not mean "no link". The NimBLE build in this
Arduino core has `CONFIG_BT_NIMBLE_ENABLE_CONN_REATTEMPT`: at connection
complete it clears its advertising state at once, but calls `onConnect()` only
after the version and feature exchange with the peer, about 50 ms later. In
that gap the restart fires on a link that is already up. Left running, that
advertising let the phone start a new session on the same link about once a
second: Android keeps a link for 4 seconds after the app lets go of it, the
app's scan found the pendant again within that time, every session pushed the
hard deadline out, and no disconnect ever reached the firmware, so the pendant
stayed awake until the battery was empty. The stop costs some tens of
milliseconds of advertising on a live link, and a second client that connects
in that time is refused in `onConnect()`.

The one press the interrupt cannot see is the one that woke the pendant: it
started before `setup()` ran. `setup()` samples the pin once, right after arming
the interrupt, and only seeds `loop()`'s initial state: a press still down began
at boot, and a button already HIGH on an EXT0 wake is one completed click at
that moment. Any edge in the race window is reconciled against the pin by the
same drain logic.

---

## Firmware device lifecycle

```
[Deep sleep, ~7µA] → button press (ext0 wakeup)
  → every press starts the microphone; the interrupt counts its duration
  → if the button is still held when setup() samples it: stop advertising,
    deauthenticate and drop any client, then record IMA ADPCM to LittleFS
  → if the press was under 400 ms it is a click instead (see Button gestures)
  → a saved recording or a finalized click starts BLE advertising (10 s window,
    30 s hard deadline)
    → phone connects → sync all pending files → ACK → delete from flash
      → SYNC_DONE → pendant drops the link
    → no connection → recordings accumulate on flash, clicks are lost on sleep
  → deep sleep
```

An authenticated `SYNC_DONE` ends the session: the firmware deauthenticates the
connection, so a command still queued or arriving on the dying link is
rejected, then disconnects the client, and the disconnect rule decides what
follows. With no file and no click
pending it requests a sleep; with one pending the pendant stays awake and
advertises again inside the BLE window. The pendant drops the link itself
because Android keeps it for a 4 second idle timer after the app lets go, and
the pendant would stay awake for all of it. It disconnects rather than sleeping
with the link up, because a deep sleep leaves the phone holding a dead link
until the 5 second supervision timeout, and a recording made in that time
fails its first sync attempt. If the disconnect event never arrives, the 30 s
hard deadline still ends the session, because the app sends nothing after
`SYNC_DONE`. The connection is not closed to a new token: a client that writes
the token again before the link is gone authenticates again and refreshes the
deadline. That is left open on purpose, because the pendant no longer
advertises on a live link, so the app has no trigger to start a session there,
and a client that holds the token could do the same at any time.

The 30 s hard deadline is refreshed at advertising start, at token accept, for
every authenticated command `loop()` processes, and after every chunk sent
during a stream. A session is therefore cut only after 30 s without real
activity, instead of between two commands of a long sync. Unauthenticated
activity never extends it: advertising is restarted by a level-triggered check
in `loop()` that deliberately leaves both timers alone.

A recording never overlaps a BLE connection. When `loop()` starts a recording
(a button edge, or the button press that abandoned a stream) it stops
advertising, clears `connection_authenticated` on the Arduino task so a command
already queued or arriving on the dying link is rejected when `loop()` pops it,
and disconnects the client. `recording_in_progress` is set before that teardown,
so `onDisconnect()` neither resumes advertising nor requests a sleep; it is
cleared only after `start_ble_if_needed()` has run once the file is saved. Both
rules exist because `loop()` cannot refresh File Info while it records: a phone
that stayed connected read a stale File Info and could ACK a value of 0, which
made the pendant delete a file it had never streamed, and re-advertising while
still connected let the phone reuse the link, so the pendant never saw a
disconnect and never slept. The cost is that an ACK lost to the disconnect now
leaves the file on flash and the phone syncs it twice, which is accepted.

An abandoned transfer is not ACKed, so the file stays on flash and syncs again
in the next session. A saved recording clears any pending sleep request,
including one raised by a disconnect that happened while the recording was in
progress. Without that, `loop()` would deep sleep right after
`start_ble_if_needed()` and the new recording would wait for another button
press.

**Battery reading**: 10-sample average via ADC on pin 3 (GPIO3), through a 2×
voltage divider. Non-linear correction applied: `factor = 13020 − 65 × raw_mV / 100`.

---

## Android app screens

| Screen | Route | Description |
|---|---|---|
| Recordings | `recordings` | List of synced recordings (newest first). Each card shows timestamp, duration, transcript preview (3 lines), and play/share/delete/retry-pipeline buttons. A header card always shows the sync status and battery voltage: one line for the pendant, one fixed `Index` line for the ring, or both lines in Both mode. A hold-to-record mic button saves a phone voice note through the same transcribe/webhook pipeline (no new-recording notification). |
| Actions | `actions` | Ordered list of actions. Each card has a type label, enable toggle, editable pattern, a "stop after this action" switch, move up/down and delete; webhook cards add URL and body template fields, and fake-call cards add caller name/number fields, a multiline message field (prefilled with filler lines), a contact picker and a hint with a button to open the phone app's Calling accounts settings. Top bar adds an alarm, reminder, webhook, fake-call, play-media, hang-up or take-photo action; adding a hang-up action or picking a non-Off hang-up click count asks for the `ANSWER_PHONE_CALLS` permission, and adding or binding a take-photo action asks for `CAMERA` (plus `WRITE_EXTERNAL_STORAGE` on Android 9 and below). The Button clicks section binds each of the 1/2/3 clicks to an action (nothing, play/pause, next or previous track, fake call, webhook, take photo or voice assistant) and offers a "Hang up calls with" Off/1/2/3 dropdown as the separate hang-up override. It is shown for every device type, because the pendant and the ring share the slots. A calendar row picks the calendar for reminders, and a card is shown when the overlay permission is missing. |
| Log | `log` | Monospace pipeline and webhook delivery log (last 50 entries, errors in red). |
| Settings | `settings` | Sync device choice (pendant, ring or both) with a bonded-ring picker when the ring is included, transcription provider and its API key (masked), Spotify Client ID and Client Secret (masked), background sync toggle, transcription toggle, pairing token and unpair, settings backup export/import, and a link to the system's digital-assistant picker. |
| Assistant | `ASSIST` / `VOICE_COMMAND` | Not a nav route: a dialog-style card shown when the system assistant is triggered (long-press power). Shows "Listening…" and elapsed time with a Stop button; Silero VAD ends the recording when the speaker stops, then it saves through the same pipeline. Has no launcher icon and is excluded from recents. |

Navigation uses a `ModalNavigationDrawer` (hamburger icon in each screen's top bar).

The system assistant target is `AssistActivity`. Android's assistant role
(`ROLE_ASSISTANT`) cannot be requested, so the Settings screen only deep-links to
`Settings.ACTION_VOICE_INPUT_SETTINGS` for the user to pick Middle. Once selected,
long-pressing power starts the activity, which captures from the phone mic with a
Silero VAD endpointer (`audio/SpeechEndpointer.kt` wrapping `audio/SileroClassifier.kt`)
instead of running until the user stops. The model's 1500 ms silence hysteresis
supplies the speech-to-silence edge, and a 5 s no-speech timeout discards a capture
in which nobody spoke. After the save the card stays open: it shows `Transcribing…`,
then the transcript once the pipeline writes it (observed through
`RecordingsRepository.recordings`), and closes 3 s later or immediately when the
user taps outside. With transcription disabled, no transcript within 30 s, or a
failed or empty save, it shows a short message instead. Leaving while still
recording stops and saves without waiting for the transcript, like releasing the
in-app record button, and the save runs on the application scope so finishing the
dialog cannot cut it short. The Silero model and its ONNX runtime are
only published on JitPack (`com.github.gkonovalov.android-vad:silero`), which is why
the build adds the JitPack Maven repository.

The Settings screen can export the configuration to a JSON file and import one
back. The file is one flat object tagged `version: 2` (`BACKUP_VERSION`), keyed
by the same preference names `Settings.kt` uses. An import parses and
type-checks the whole file before showing a confirmation dialog and writing
nothing until it is confirmed; keys absent from the file keep their current
value and unknown keys are ignored. The import writes through the `Settings`
property setters so a device type or ring address change restarts the sync
service. Actions are included, as their serialized JSON array under the same
`actions` key. Version 1 files still import: their global webhook keys are
written first, then migrated into a WEBHOOK action (see Actions). The file holds
the API keys and pairing token as plain text, so the user must keep it private.

A new recording saved by either sync path posts a "New recording added" notification on its own channel, separate from the battery alerts channel. A fixed notification ID means several files saved in one sync collapse into a single notification, and tapping it opens the app on the Recordings screen.

---

## Key hotspots

| Path | Reason |
|---|---|
| `src/main.cpp` | Entire firmware: recording, BLE server, ADPCM encoder, notification retry |
| `src/main.cpp:send_notification()` (line 570) | NimBLE notification retry loop (up to 200 attempts, 5 ms delay) |
| `src/main.cpp:record_and_save()` (line 434) | I2S capture, ring buffer, FreeRTOS writer task, ADPCM encoding |
| `android/.../PipelineQueue.kt` | Durable transcribe/webhook jobs, in-memory backoff, network gate |
| `android/.../PipelinePolicy.kt` | Pure backoff and outcome classification rules |
| `android/.../WebhookClient.kt` | OkHttp POST, Basic Auth from URL credentials |
| `android/.../BootReceiver.kt` | Restarts the sync service after reboot when permissions allow |
| `android/.../PendantBleManager.kt` | Nordic BLE manager: scan, connect, sync orchestration |
| `android/.../SyncForegroundService.kt` | Foreground service: runs the pendant loop, the ring loop, or both, pairing handshake, per-file sync, enqueues saved recordings for the pipeline |
| `android/.../IndexSyncLoop.kt` | Ring path: awaits Bluetooth, collects vendor satellite statuses, persists completed ring audio (centred, fixed 2x gain with saturation, faded and resampled to 16 kHz by `RingAudioPreprocessor`) |
| `android/.../TranscriptionClient.kt` | OpenAI, ElevenLabs and Soniox transcription API calls |
| `android/.../AudioEncoder.kt` | MediaCodec AAC encoder + MediaMuxer → M4A |
| `android/.../ImaAdpcmDecoder.kt` | Pure-Kotlin ADPCM decoder (must stay in sync with firmware tables) |
| `android/.../BleConstants.kt` | Single source of truth for UUIDs and command bytes on Android |

---

## Build and run commands

### Firmware
```sh
pio run -e esp32-s3-devkitc-1          # build
pio run -e esp32-s3-devkitc-1 -t upload  # build + flash
pio device monitor -b 115200           # serial monitor
pio run -e esp32-s3-devkitc-1 -t uploadfs  # flash LittleFS image
pio check -e esp32-s3-devkitc-1        # static analysis
```

### Android app
```sh
# from android/
./gradlew assembleDebug
./gradlew installDebug
```

---

## Conventions

- **Error handling**: fail fast; no silent swallowing. BLE and device errors are
  logged with context before returning. Webhook 4xx errors are abandoned
  immediately (not retried). `TranscriptionClient.transcribe()` returns a
  `TranscriptionResult` (`Success`/`HttpError`/`NetworkError`/`ParseError`);
  `PipelinePolicy` classifies it into retry/skip/drop.
- **Logging**: firmware uses `Serial.printf` with subsystem tags (`[ble]`, `[rec]`,
  `[bat]`, `[flash]`). Android uses `android.util.Log` + `WebhookLog` (in-memory
  StateFlow for the UI).
- **Naming**: C++ uses `snake_case` throughout. Kotlin follows standard Android
  conventions (`camelCase`, `PascalCase`).
- **Types**: C++ uses fixed-width types (`uint8_t`, `uint16_t`, `uint32_t`) where
  protocol size matters.
- **Protocol constants**: BLE UUIDs and command bytes are defined in both
  places — `src/main.cpp` and `android/.../BleConstants.kt` — any change must be
  coordinated across both.
- **Settings storage**: all settings (including the API keys) are stored in
  `EncryptedSharedPreferences` using AES-256-GCM. No plaintext secrets on disk.

---

## Open questions / known gaps

- **No security on BLE**: any device that knows the service UUID can connect and
  download recordings. A pre-shared key is listed in `TODO.md` but not yet
  implemented.
- **Limited automated tests**: `PipelinePolicyTest.kt` unit-tests backoff and
  outcome classification; `ActionTest.kt` covers action JSON parsing and
  round-tripping; `ActionMatcherTest.kt` the ordered pattern/rest rules;
  `ActionRunnerTest.kt` the time/calendar helpers; `ClickActionRunnerTest.kt` the
  click dispatch rules; `WebhookClientTest.kt` the
  body template substitution; `TimeParseClientTest.kt` the time-parse response;
  and `SpeechEndpointerTest.kt` the VAD endpointer's reframing and stop/discard
  rules. There are no firmware tests or Android instrumentation
  tests. `AGENTS.md` documents the intended commands.
- **`backgroundSyncEnabled` setting is stored but not enforced**: `Settings.kt`
  exposes the toggle and `SettingsScreen.kt` renders it, but
  `SyncForegroundService` does not read it — the service always scans regardless
  of the toggle value. The pendant loop keeps one `SCAN_MODE_BALANCED` scan
  running instead of cycling a scan window, because Android allows an app five
  scan starts in 30 seconds and silently refuses the rest (the refusal never
  reaches `onScanFailed`). `PendantScanPolicy` therefore starts a scan no
  sooner than 30 s after the previous start and restarts it once it is 8
  minutes old, since Android 14+ downgrades a filtered scan to
  `SCAN_MODE_LOW_POWER` after 10 minutes. The loop polls
  `SystemClock.elapsedRealtime()` rather than sleeping until a deadline, because
  a coroutine delay does not advance while the CPU is suspended. Constants live
  in `BleConstants.kt`.
- **ExoPlayer dependency is declared but unused**: `media3-exoplayer:1.2.1` is in
  `build.gradle.kts` but playback uses `MediaPlayer` directly in
  `RecordingsViewModel.kt`.

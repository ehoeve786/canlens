# CANLens — agent notes

Onboarding for people and agents working in [ehoeve786/canlens](https://github.com/ehoeve786/canlens). The file map was last checked against `git ls-files` at `f1d02d0` (#81); history rows are added with each PR. Do not treat this as a substitute for the code.

## Purpose

Kotlin/Jetpack Compose Android app for reverse-engineering CAN buses: open logs or a live stream, decode with DBC files, find and name new signals, and (when armed) transmit through a DashKit.

Two Gradle modules, JDK 17:

| Module | Role |
|---|---|
| `:core` | Pure Kotlin, no Android. Frame store, DBC, log formats, filters, analysis, AutoDecode, Fill, Naming, Tx rules, local-API path/token/layout helpers. Covered by `./gradlew :core:test`. |
| `:app` | Android UI and device I/O. `AppModel` loads data and ties together state holders; one file per screen. |

**Live sources (current):** a comma device over Wi-Fi (openpilot `can` service on ZeroMQ; optional dashkitd chassis bus as candump on port 62401 → bus 3); a DashKit on the phone’s USB-C port. The DashKit’s Wi-Fi link was removed in #20. Bluetooth LE is for **transmit** when the DashKit’s USB port belongs to a comma 3X (`DashKitBle`), not a live frame source.

**DashKit firmware through the comma:** the comma's setup page sends (no live stream needed; host from the address field, else `commaAddress`, else `CommaFinder` on the Wi-Fi) an app-only `.bin` to dashkitd’s install port **62402** (`LiveState.flashThroughComma`, `COMMA_INSTALL_PORT`). Protocol: `OTA <size> <sha256> <token>\n`; dashkitd answers `R <why>` (wrong/missing token, size outside 1..0x200000) or `S`, then takes the image, checks sha256 and `0xE9`, pauses its own port writes (`/tmp/dashkit_ota`), runs the firmware’s USB install (`O,<size>`, 512 bytes per `K`), sends `B <bytes> <size>` (what the DashKit took, every 16 KiB and at the end), `P <percent>` (every 5 %), `W` (all written; the DashKit checks it), `L <line>` (the DashKit’s `G` log lines during the install), and relays the final `O,ok` / `O,error …`; waits up to 180 s after the last chunk; `O,restarted` when the port went away after the image with no answer (the build line then tells whether it took). Since 2026-12-10 (hardened dashkitd, sha256 `942e53e5…`), before `O,restarted` it reopens the port, sends `L,1` once a second and relays the DashKit's first `boot: reset=…` line as `L …` (up to 20 s); CANLens reads only that last line before `O,restarted` as the new boot line. The token is the comma’s `/data/tools/dashkit-ota-token` (mode 600), kept in `SecretStore` as `commaInstallToken` (saved as typed: *Connect to comma* closes the sheet). A `DashKitWatch` (its own `CandumpStream` to 62401, reconnecting, from before the install until the end) collects the DashKit's lines. Steps go to `InstallSteps` (`:core`): find, accept, upload (from `B`), check (from `W`), restart (any new line 1 s after `O,ok`), build (`V` matching `EspImage.sameBuild`: the date and time, plus the commit when both the image's version and the line give one; else failed), running (an `M` after that `V`), stays (another `M` 10 s on with no new `V`; the firmware marks the slot valid at 10 s). Newer firmware's own lines (`FirmwareLog`, `:core`) refine this: `fw_update: begin/all … written/verified, next boot/stopped at` give the slots (kept as `InstallSteps.fact`s for *Share log*, not shown in the dialog) and a stop's reason; its boot line (`boot: reset=N … running=… state=… boot=… last_invalid=… V=…`; fields read by name, so the `(<reset name>) prev_uptime=…` the firmware added on 2026-12-09 and later ones change nothing, and `, <n> ms ago` is cut from V) ends restart, gives the build, and fails the install on a crash/watchdog reset, the written slot marked invalid, or another slot running; `app confirmed valid` ends stays. Firmware without these lines falls back to `V`/`M`. The DashKit has run firmware with these lines since 2026-12-07 (`V,Dec  7 2026 01:35:00`, over Bluetooth); the first comma install on it succeeded on 2026-12-09 (`V,Dec  9 2026 15:42:58`), so the `V`/`M` path matters only for older builds. The DashKit’s log goes under the step it came in (`L` lines, then the 62401 feed’s `G` lines after the restart); the dialog (`InstallContent`) shows each step as a mark, its title, one plain line and its time; the DashKit's lines stay folded under *Show details (n)* (the last 8), open only on the failed step; once it ended, one line from `Snapshot.summary` (`Installed 0.3.2 (79567d3) · confirmed valid`, also the notification); *Share log* sends all of it. A `V` naming another build fails with the old firmware still running. 60 s for restart..running, 25 s for stays. `LiveState.install` holds the snapshot; the progress dialog (Messages screen) keeps the screen on and can be hidden; `InstallService` (foreground, `connectedDevice`, wake lock ≤ 5 min) shows progress in a notification and leaves the result as one. Allowed while driving (owner's call): the comma's `iq_carstate.py` reads the DashKit's frames (via dashkitd's FIFO) only for `dasLanesValid` → lane-change OK, which goes false while they are stale, and for logged raw values. The firmware is unsigned: sha256 is the only integrity check; rollback is the firmware’s (`CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE`). dashkitd lives on the comma (`/data/tools/dashkitd.py`), not in this repo.

**Remote start:** another app (PocketPilot rules on Bluetooth connect/disconnect) starts, stops and asks about a live recording with explicit broadcasts to `RemoteControlReceiver` (exported; actions `com.ehoeve.canlens.action.LIVE_START|LIVE_STOP|LIVE_STATUS`, extras `token`, `source` = `comma`/`dashkit`, `address`). Off by default (Settings › *Remote start*, prefs `remoteEnabled`, `remoteToken`; its own token, not the local API's). `RemoteControl` in `:core` (tested) decides: token compared in constant time; start while that source runs = no-op (recording turned on only if it is off and not waiting for the first frame, so no empty file), stop while idle = no-op, the other source running = 409, `dashkit` with no DashKit or no USB access yet = 409 (`DashKitUsb.notReady`). Status `frames` counts a stream's frames only (0 with no stream). The answer is the ordered broadcast's result code and JSON. `AppModel` is now held by `CanLensApp` for the whole process (not by `MainActivity`), so a stream can start with no screen (`onCleared` no longer runs); the session restore at start leaves the screen to a stream that began before its file was read (a remote start, or a quick tap on Live), since its log load would stop it; leaving the screen no longer stops a stream, and the local API keeps answering while the process lives; a guided test ends when the screen is finished (`MainActivity.onDestroy`). `LiveService` ends the stream instead of crashing when `startForeground` is refused. A background start needs battery use Unrestricted (else `ForegroundServiceStartNotAllowedException` → 503); `LiveState.start` undoes itself when the service is refused, and `LiveService` falls back to `connectedDevice` only when the location type is refused. Local API `/live` (read) returns the same status.

**Logs:** openpilot `rlog`, candump, DashPilot CSV, Vector ASC, SavvyCAN/Cabana CSV; plain or zstd/bzip2/gzip. Recordings go to `Download/CANLens/<source>/<recording>/`: the CAN log (frames and markers, `can-log-<source>-<time>.log.zst`) and, beside it, one plain-text log per device, `comma-log-<time>.log` and `dashkit-log-<time>.log`, made at that device's first line, each line as it came after the phone's local time with its UTC offset (`appendDeviceLine`, `:core`; written and flushed by the recorder's thread). Older recordings held those lines as `diag` lines in the CAN log (`LogReader` skips them); the local API's `/list` and `/open` skip the device logs (`ApiLogPath.isLogName`); a stream starts its recording at its first frame unless *Record when a stream starts* is off (`LiveState.autoRecord`, on by default); a new file starts in the same folder at the size set in Settings › Recordings (25 MiB, 100 MiB default, or GitHub's 2 GiB limit; `RecordingUpload.splitBytes`, pref `recordSplitMiB`; `Recorder`, `Sources.kt`), or earlier when a file would be too big for the phone to load whole.

**Upload:** with *Upload finished recordings to GitHub* on (Settings › Recordings upload; off by default) and a GitHub token (`SecretStore` `githubToken`; the prefs file is kept out of backup/transfer), each finished file under `Download/CANLens/{comma,dashkit,merged}/` (`.zst`, `.csv`, `.log`, `.zip`; not `comma-rlogs/`, not empty) goes as an asset of the last `recordings*` release of `uploadRepo` (default `ehoeve786/canlens-logs`), the same REST calls as the owner's `~/canlens_upload.sh`. Each pass `GET`s `/repos/{repo}` once and uploads only when `private` is true; a public repo, or a 404/403, is reported as a token or privacy error and is not retried. The token to use is a fine-grained PAT for only the logs repo, Contents: Read and write, short expiry; that permission also allows pushes, so the repo stays logs-only. Recordings are created with MediaStore `IS_PENDING=1` and cleared on close (`Recorder`); the uploader skips pending files. The phone copy is deleted only when a fresh read hashes to the same sha256 GitHub stored and the file is still the listed size and not pending. `DATE_MODIFIED` and `GENERATION_MODIFIED` are not compared: MediaStore bumps them on a rescan (publishing clears them to force a scan, and opening the file can start another) while `fstat` size and the bytes stay put. Requiring them to match the listing made one finished CAN log look changed on every pass, so the pass uploaded it and then deleted the new asset (`left 1 for the next pass`, nothing on GitHub). A file that is busy, pending, or a different size is left, and an asset this pass just created is removed so the next pass can send the whole file. Settings names each file left and why (busy, changed while checking, upload in progress on GitHub, name taken but not found, not verified). A name already on GitHub is deleted only when a hash of the local file matches that digest; a missing or different digest is a conflict and the phone copy stays. A non-uploaded asset is replaced only when `updated_at` is older than 30 min (`STALE_ASSET_MS`); a newer one is skipped this pass. Busy files (`Uploads.opened/closed`) are checked again immediately before each upload and each delete. A 422 is a duplicate only when the body has `errors[].code` of `already_exists`; any other 422 fails that file, the pass continues, and the file is tried at most 3 times (`FILE_ATTEMPTS`, counts in preferences `uploadAttempts`). A release with 990 assets is full: the next is `recordings-<yyyy-mm>`, then `-b`, `-c`, … (`RecordingUpload`, `RecordingUploader`, `GitHubReleases` in `:core`, tested). `UploadJob` (JobScheduler, exponential backoff from 60 s, persisted) runs it on unmetered Wi-Fi. *Allow uploads over cellular* (Settings › Recordings upload, off by default, pref `uploadCellular`) schedules the job on any validated network that is not roaming, and at run time binds to a validated unmetered Wi-Fi network when one is up, otherwise the job's network. A job with no network does not upload. Roaming is excluded on that path. A VPN that is up is used instead, so the upload is not sent outside it. Toggling the switch reschedules the job (`UploadRoute` in `:core`). Everything waits while a live stream runs. A 401/403/404 is not retried until the token, repo or a new file changes it. Progress (`UploadProgress`: file, bytes sent / total, done / waiting / failed) shows in Settings with a bar, and in a low-importance notification with a progress bar while a pass runs (at most once a second; removed at the end). Settings also shows the last status (including failed files) and what is waiting.

**Decode / naming:** *Decode everything* lays out messages with no DBC entry. *Name the events* and *Fill in the bits* call an ordered chain of AI providers (Settings › Naming). *Check the community DBCs* downloads Tesla community files and offers signals the user’s DBCs lack, if they fit the frames seen (`AutoDecode.fromCommunity`).

**Local Termux API:** HTTP on loopback `[::1]:62403` only, **off until turned on** in Settings. Read token (`Download/CANLens/api-token.txt`): `/status`, `/messages`, `/signals`, `/values`, `/changed`, `/stats`, `/list`, `/ble` (the DashKit Bluetooth link's last 50 steps: `{linked, state, steps: [{t, time, step}]}`). `/signals` returns each signal’s start bit, length, byte order (`intel` little-endian or `motorola`), sign, factor and offset (`key=bus:id:signal` reads one). Full token (`api-token-write.txt`, only while *Allow changes* is on): also `/rename`, `/layout`, `/name`, `/plot`, `/open`. `/layout` changes one existing signal’s layout in the loaded DBC (start, length, order, signed, factor, offset; omitted fields stay; an invalid layout is a JSON error and is not written). It is persisted the same way as a rename (`DbcState.saveSignal`: the in-memory DBC, the private copy, the outside file, and `Download/CANLens/dbc/history/` on the first change of a run). Paths for `/open` stay under `Download/CANLens` (`ApiLogPath`). All-files access (`SDK_INT >= R`) is needed for logs Termux copied there; CANLens’s own recordings are visible through MediaStore on Android 10+.

## Repository structure

Verified against `git ls-files` (nothing below is generated). Gitignored and not listed: `build/`, `.gradle/`, `.idea/`, `local.properties`, `.kotlin/`, `captures/`, `*.apk`, `*.aab`, `*.jks`, `.cxx/`.

```
.
├── AGENTS.md                          # this file: onboarding for people and agents
├── HANDOFF.md                         # status, on-device dashkitd, charging findings, TODO for the next agent
├── README.md                          # user-facing features, live sources, Termux API, build
├── .gitignore
├── settings.gradle.kts                # includes :app and :core
├── build.gradle.kts                   # root plugins
├── gradle.properties
├── gradlew, gradlew.bat
├── gradle/
│   ├── libs.versions.toml             # version catalog
│   └── wrapper/                       # gradle-wrapper.jar + properties
├── tools/
│   └── charge.py                      # charging analysis of a comma recording (pack, BMS limits, temps, heater); Python 3
├── .claude/                           # Claude Code project config (loaded by every session)
│   ├── settings.json                  # PostToolUse hook on Edit|Write → hooks/test-after-edit.sh (300 s)
│   ├── hooks/test-after-edit.sh       # after an edit to core/**/*.kt(s): ./gradlew :core:test; exit 2 + last 40 lines on failure
│   └── agents/                        # subagents: explorer (haiku; Read/Grep/Glob; ≤200-word summary),
│                                      #   fixer (sonnet; Read/Edit/Bash; smallest patch, no commits),
│                                      #   checker (sonnet; Read/Grep/Glob/Bash; patch vs callers, no edits)
├── .github/workflows/
│   └── build.yml                      # :core:test, release APK, lint, emulator tests; publish canlens.apk on main
│
├── core/                              # pure Kotlin, no Android; unit-tested
│   ├── build.gradle.kts
│   └── src/
│       ├── main/kotlin/com/ehoeve/canlens/core/
│       │   ├── FrameStore.kt          # in-order frame buffer (off-heap chunks); `owner` for writers next to a live stream
│       │   ├── Dbc.kt                 # DBC parse/write, signals, mux, value names
│       │   ├── LogReader.kt           # rlog, candump, CSV, ASC, compressed
│       │   ├── Filter.kt              # frame filter language (bus, id, bytes, signals); `hiding` copies
│       │   ├── Analysis.kt            # value/correlation search, layout guesses
│       │   ├── AutoDecode.kt          # automatic layout + fromCommunity
│       │   ├── Fill.kt                # fill-in checks; few/thin/burst/enum confidence caps
│       │   ├── Naming.kt              # AI provider clients and fallback chain
│       │   ├── Align.kt               # clock offset between two recordings of one drive
│       │   ├── Export.kt              # write candump / signal CSV
│       │   ├── MessageShare.kt        # one message as text: header, frame, DBC lines
│       │   ├── Live.kt                # comma ZeroMQ discovery; dashkitd TCP (62401)
│       │   ├── CommaStatus.kt         # comma device health from cereal (not CAN 0x7F0)
│       │   ├── Tx.kt                  # transmit safety (Park, critical ids, confirmations)
│       │   ├── ApiAccess.kt           # read vs full local-API tokens
│       │   ├── ApiLogPath.kt          # /open paths confined to Download/CANLens
│       │   ├── SignalLayout.kt        # /layout: partial signal layout update and checks
│       │   ├── Json.kt                # small JSON reader/writer for :core (no org.json)
│       │   ├── LinkLog.kt             # last N timestamped link steps (BLE), thread-safe
│       │   ├── EspImage.kt            # DashKit firmware .bin checks, app description, sha256, V-line match
│       │   ├── InstallSteps.kt        # comma install's steps, states, times, upload bytes/rate
│       │   ├── FirmwareLog.kt         # DashKit fw_update / boot / confirm log lines, reset names
│       │   ├── Reconnect.kt           # live retry backoff, sweep limit, no-frames stop, sensor rest
│       │   ├── Upload.kt              # recordings upload: which files, release roll-over, GitHub REST, checked delete
│       │   ├── RemoteControl.kt       # remote start/stop/status: token, idempotent decisions, JSON answer
│       │   └── UploadRoute.kt         # which network an upload may use (Wi-Fi only, or cellular as fallback)
│       └── test/
│           ├── kotlin/com/ehoeve/canlens/core/
│           │   ├── CoreTest.kt
│           │   ├── AutoDecodeTest.kt
│           │   ├── FillTest.kt
│           │   ├── NamingTest.kt
│           │   ├── StoreTest.kt
│           │   ├── ApiAccessTest.kt
│           │   ├── ApiLogPathTest.kt
│           │   ├── MessageShareTest.kt
│           │   ├── SignalLayoutTest.kt
│           │   ├── LinkLogTest.kt
│           │   ├── EspImageTest.kt
│           │   ├── InstallStepsTest.kt
│           │   ├── FirmwareLogTest.kt
│           │   ├── ReconnectTest.kt
│           │   ├── UploadTest.kt
│           │   ├── RemoteControlTest.kt
│           │   └── UploadRouteTest.kt
│           └── resources/
│               └── sample.rlog        # fixture for log tests
│
└── app/                               # Android UI and device I/O (Compose)
    ├── build.gradle.kts               # lint: warningsAsErrors, no baseline; release signing
    ├── debug.keystore                 # public debug key (debug installs; not for release)
    ├── proguard-rules.pro
    └── src/androidTest/java/com/ehoeve/canlens/   # emulator tests (CI job `emulator`, API 34)
    │   ├── TestStore.kt               # MediaStore helpers: put/list/delete under Download/CANLens, waitFor
    │   ├── AppScreensTest.kt          # launch + rotation, no Read the screen / CAMERA, log → Message tab → Decode everything report, a stream started during a load
    │   ├── RecorderTest.kt            # real Recorder: size split (256 KiB in the test), zstd, pending, device log, every frame once
    │   ├── UploadQueueTest.kt         # RecordingUploader + real MediaStoreFiles vs a fake GitHub; job network rule
    │   ├── RemoteControlReceiverTest.kt  # the exported receiver: token, idempotent start/stop, status
    │   └── InstallDialogTest.kt       # install dialog: one line per step, Details folded, failed step open, one-line result
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/ehoeve/canlens/
        │   ├── CanLensApp.kt          # Application: holds the one AppModel for the process
        │   ├── MainActivity.kt        # activity host (uses CanLensApp's model)
        │   ├── RemoteControlReceiver.kt  # exported: remote start/stop/status of a live recording
        │   ├── Ui.kt                  # App shell, tabs, time/hex helpers
        │   ├── Theme.kt               # always-dark Material theme
        │   ├── AppModel.kt            # loads logs, wires state, naming + fill-in
        │   ├── MessageList.kt         # Messages tab, live source picker, time bar
        │   ├── Trace.kt / TraceState.kt  # Frames tab; cursor, marks, markers, filter
        │   ├── MessageDetail.kt       # Message tab: bit grid, signals, fill-in, Share, Send
        │   ├── Plots.kt / PlotState.kt / Chart.kt  # Plots tab and charts
        │   ├── Tools.kt               # Decode screen, find-signal, markers, key dialog
        │   ├── SignalState.kt         # decode list, community check, nameField caps
        │   ├── SignalEditor.kt        # define/edit a signal (plot + histogram)
        │   ├── Settings.kt            # naming chain, car string, local API, tokens
        │   ├── Command.kt             # unified search: time, message, plot, filter
        │   ├── Session.kt             # named workspaces (logs, plots, marks, filter)
        │   ├── DbcState.kt            # loaded DBC files, undo, export
        │   ├── LocalApi.kt            # loopback HTTP on [::1]:62403
        │   ├── LiveState.kt           # live stream + recording
        │   ├── LiveService.kt         # foreground service / notification / wake lock
        │   ├── InstallService.kt      # foreground service for a comma firmware install (progress notification)
        │   ├── Sources.kt             # USB DashKit I/O, log open, All-files vs MediaStore
        │   ├── DashKitBle.kt          # BLE GATT transmit client
        │   ├── Tx.kt                  # transmit UI (USB or BLE)
        │   ├── Firmware.kt            # DashKit metrics, firmware log, install
        │   ├── SecretStore.kt         # Keystore-encrypted API keys and the GitHub token
        │   ├── Uploads.kt             # recordings upload job (JobScheduler, Wi-Fi or cellular), MediaStore files, status
        │   ├── PhoneSensors.kt        # phone motion/GPS/etc. as bus 9
        │   ├── OpenpilotBus.kt        # openpilot carState as a reference bus
        │   └── GuidedTest.kt          # hands-free in-car test with repeated markers
        └── res/
            ├── values/strings.xml     # app_name
            ├── drawable/              # launcher + notification icons
            └── xml/
                ├── backup_rules.xml
                ├── data_extraction_rules.xml  # keys/tokens kept out of backup/transfer
                └── usb_devices.xml    # DashKit USB filter
```

### Key files

| Path | Role |
|---|---|
| `core/.../AutoDecode.kt` | Automatic layout + `fromCommunity` (length, mux pages, always-0 skip, misfit marking, lower-bus copies). `isCopy` (one rule for Decode, `fromCommunity` and the lists: ≥90 % of a message's first 200 frames among a lower bus's frames of the same stretch of time, ±0.5 s, so a bus that wakes later still counts; only lower buses of the same recording, `FrameStore.Message.recording` from `FrameStore.MERGED_BUS`, so a merged log is no copy of the open one); `decideCopies`: the messages the lists hide behind *Show copies (N)*, each decided once. `Suggestion.thinCapped(note)` caps at 0.4 with a note (same-name, burst). |
| `core/.../Fill.kt` | Validates “Fill in the bits” proposals; few-frames/flips cap (0.3); thin/once/edge cap (0.4); `sharedStem`; `caveats` (thin + unnamed enum, for *Fill in the bits* and *Name the events*); `bursts` (every change in one 1 s window with ≥4 other such fields → 0.4); `Steps`/`enumLike` (2–32 bits, 3–16 values, ≥¼ of changes skip a value, not a fixed step → named without value names → 0.4). |
| `core/.../Naming.kt` | Provider clients and fallback chain (Claude, Grok, Gemini, OpenRouter, Mistral, Custom). |
| `core/.../FrameStore.kt` | In-order frame buffer (off-heap chunks), one writer, many readers. `SENT_BUS` (128 + car bus) and `MERGED_BUS` (10: a merged log's buses, merge by merge; `Message.recording`, `sourceBus` in `DbcState`). |
| `core/.../Dbc.kt` | DBC parse/write, signals, mux, value names, statuses. A signal's `[min\|max]` is kept (`Signal.min`/`max`, null for `[0\|0]`) through rename, `withLayout`, the signal editor and a rewritten message: all three derive through `Signal.copy`, so a field added to `Signal` carries over by default. |
| `core/.../Analysis.kt` | Value/correlation search and layout guesses. |
| `core/.../Tx.kt` | Transmit safety: Park, critical messages, send-once confirmation text. |
| `core/.../Live.kt` | comma discovery / ZeroMQ; dashkitd TCP candump (port 62401). |
| `core/.../LogReader.kt` | Log format readers. |
| `core/.../ApiAccess.kt` | Read vs full local-API tokens (constant-time compare). `/layout` is a write. |
| `core/.../ApiLogPath.kt` | `/open` path confinement under `Download/CANLens`. |
| `core/.../MessageShare.kt` | Text for Message tab › Share: header, frame at the cursor, signals as a DBC block (via `Dbc.write`). |
| `core/.../EspImage.kt` | DashKit firmware image: refuses empty, over 2 MiB, no `0xE9`, no `esp_app_desc_t` (merged/bootloader images); reads project/version/date/time; `sameBuild` matches the `V` line (`<date> <time>[,<ver>]` or `<date> <time> <commit>[-dirty]`, spaces squeezed; a commit must equal the image's version when that is a commit). |
| `core/.../SignalLayout.kt` | `/layout` partial update: start, length, byte order, sign, factor, offset; rejects a layout that does not fit. DBC `+` is unsigned, `-` is signed. |
| `core/.../CommaStatus.kt` | comma *device* health from cereal (`deviceState`, pandas, logs) — not CAN id `0x7F0`. |
| `app/.../AppModel.kt` | Loads logs, wires state, asks the naming chain, applies fill-in fits. |
| `app/.../SignalState.kt` | Decode list, community check, `nameField` / thin caps, rejected keys. |
| `app/.../Settings.kt` | Naming chain, car string, local API, tokens. |
| `app/.../LocalApi.kt` | Loopback HTTP server on port 62403. `/layout` calls `DbcState.saveSignal` on the loaded DBC. |
| `app/.../LiveState.kt` | Live stream + recording (writer thread, wake lock with timeout). Retries back off 2/5/15/30/60 s (`Reconnect`), the comma sweep runs at most once a minute (the known address is tried every time), and a stream with no frame for 10 min stops itself (service and wake lock go). Phone sensors start at the first car frame and rest after 10 s without one. `LiveService` posts its notification at most every 10 s. The recorder thread sleeps while nothing is pending. |
| `app/.../Tx.kt` | Transmit UI (USB or BLE). |
| `app/.../DashKitBle.kt` | BLE GATT transmit client; per-step timeout; DashKit matched by address. `TxState` closes it while the app is out of view (`MainActivity.onStop`, unless a send is running) and reopens it on return, and the Bluetooth state (Send sheet, `/ble` `state`) then says it was closed for that; its 1 s clock runs only while a GATT client is open (`isOpen`). Connecting is given up after 15 s with the step that got no answer; service discovery goes ahead without an MTU answer after 3 s; no cache refresh on connect (only when the transmit service is missing). Each link step goes to a 50-step `LinkLog` (Send sheet › *Show the Bluetooth link log*, local API `/ble`) and to logcat at WARN under `CANLensBle`: on the owner's Samsung (Android 17) no app's INFO lines reached logcat, and on build 445 (2026-12-09) not the WARN lines either: read `LinkLog` there. |
| `app/.../Sources.kt` | USB DashKit I/O, log open, All-files vs MediaStore. |
| `app/.../SecretStore.kt` | API keys encrypted with Android Keystore; left out of backup/transfer. |
| `app/.../DbcState.kt` | Loaded DBC files, undo, export. |
| `core/src/test/.../` | `CoreTest`, `FillTest`, `NamingTest`, `StoreTest`, `AutoDecodeTest`, `ApiAccessTest`, `ApiLogPathTest`, `SignalLayoutTest`, `MessageShareTest`, `LinkLogTest`, `ReconnectTest`, `EspImageTest`, `InstallStepsTest`, `FirmwareLogTest`, `UploadTest`, `UploadRouteTest`, `RemoteControlTest`. |
| `core/.../Upload.kt` | Recordings upload: `RecordingUpload.wanted` (a name GitHub keeps as is: letters, digits, `._-`, starting and ending with a letter or digit), `verified` (name, size, `sha256` digest), `stale` (30 min), `FILE_ATTEMPTS`, `skippedStatus`; `GitHubReleases` (REST, `requirePrivate`); `RecordingUploader` (one pass: size and pending, re-hash, busy re-check, then delete; date and generation are not a change). |
| `core/.../UploadRoute.kt` | Which network an upload may use. Default is unmetered Wi-Fi. Cellular allowed: a VPN if one is up, else validated unmetered Wi-Fi, else the job's validated non-roaming network. A null job network does not upload. |
| `app/.../Uploads.kt` | `Uploads` (schedule, open files, stream pause, status, persisted 422 counts; the cellular switch reschedules the job), `MediaStoreFiles` (size from the fd, date and generation by column name; delete refuses only a new size or pending), `UploadJob`. |
| `core/.../RemoteControl.kt` | Remote start/stop/status decisions for `RemoteControlReceiver`: off/token checks (403), start idempotent per source (409 for the other source), stop idempotent, answer JSON. |
| `tools/charge.py` | Charging analysis of a comma recording, per time bin: 0x132 pack V/A/kW, 0x292 SoC and capability, 0x212, 0x312 (mux), 0x332, 0x3A1 heater, 0x472 limit target and modes; then 0x472 mode changes and raw 0x27D / 0x29D / 0x472. Layouts: `HANDOFF.md` › *Charging-limit findings*. Not part of the app or CI. |
| `.github/workflows/build.yml` | On push: `:core:test` + release APK; `:app:lintDebug`; `emulator`: `:app:connectedDebugAndroidTest` on an API 34 `aosp_atd` x86_64 emulator (KVM, AVD snapshot cached by `actions/cache`; report, results and logcat as the `emulator-tests` artifact, on failure only, kept 3 days); on `main`, publish `canlens.apk` and `canlens-mapping.txt` (R8 mapping of that APK) to the `latest` release (`versionCode` = run number). The APK and mapping artifacts are kept 1 day. |

Community DBC URLs (in `SignalState.COMMUNITY`): opendbc `tesla_model3_party.dbc`, `tesla_model3_vehicle.dbc`, joshwardell `Model3CAN.dbc`.

## Change history (this line of work)

Recent `main` history, newest first. #22 is a merge commit; #23–#27 were squash-merged.

| PR | What landed |
|---|---|
| [#84](https://github.com/ehoeve786/canlens/pull/84) | CI keeps artifacts briefly (owner's request: Actions storage full): `canlens-mapping` 90 → 1 day and published beside the APK as `canlens-mapping.txt` on the `latest` release; `emulator-tests` only on failure, 14 → 3 days. Rule added under Conventions. |
| 2026-12-23 upload results | `HANDOFF.md` › *Recordings storage*: the stuck `starter` asset was replaced after 30 min, and the roll-over to `recordings-2026-12` at 990 assets worked. Docs only. |
| 2026-12-17 subagents | `.claude/`: subagents `explorer`, `fixer`, `checker` and a PostToolUse hook that runs `:core:test` after an edit to Kotlin under `core/` (owner's request). No app change. |
| 2026-12-17 upload note | `HANDOFF.md` › *Recordings storage*: a second asset GitHub left `starter` (2026-12-16 173146 CAN log, replaced after 30 min by design) and the `recordings` release at 968 of 990 assets. Docs only. |
| [#82](https://github.com/ehoeve786/canlens/pull/82) | `HANDOFF.md`: the DashKit's USB write-lock fix runs (`f097a3b`, drop counter 0). Docs only. |
| 2026-12-11 charging log | `HANDOFF.md` › *Charging-limit findings*: the 2026-12-10 session (no mode 13, mode 6 with user mode 1, a station limit 19:31–19:40 MST, mode 4 → 7 at 100 %), 0x212 as the station's offer, 0x27D not constant. Docs only. |
| 2026-12-11 docs audit | `AGENTS.md` / `HANDOFF.md` checked against `f1d02d0`: history sorted, #70 added, stale shas, devices, dashkitd, branch and on-device notes fixed. Docs only. |
| [#81](https://github.com/ehoeve786/canlens/pull/81) | `HANDOFF.md`: dashkitd reader timing result (gaps ≤ 124 ms, not the cause); the DashKit's USB write drops come from two firmware writers colliding on the USB driver's lock (fix held by DashPilot). Docs only. |
| [#80](https://github.com/ehoeve786/canlens/pull/80) | `HANDOFF.md`: dashkitd with the reader's timing log deployed on the comma (18:41 Z), USB write drops item. Docs only. |
| [#79](https://github.com/ehoeve786/canlens/pull/79) | `HANDOFF.md`: #78 merged, phone on 0.1.493, owner's decisions (emulator job required after 7 green days from 2026-12-10; next on-device run with a comma install). Docs only. |
| [#78](https://github.com/ehoeve786/canlens/pull/78) | TODO 11, suggestion filters (owner's choices): **bursts** — a named field whose every change lies in one 1 s window shared with ≥4 other such fields (any messages, anywhere in the log; a shutdown or wake-up) is capped at 0.4, `changed only in a burst with N others at <t> s` (`Fill.bursts`, applied in `AppModel.fits` and after *Name the events* by `SignalState.capBursts`, from change spans worked out once per decode, `SignalState.spans`); **enums** — a field of ≥2 bits with 3–16 values that jumps (`Fill.Steps` / `enumLike`) is marked `(enum, N values: name each)` in the events report, the prompt asks for every value's name, and one named without value names is capped at 0.4 (`enum without value names`); **copies** — messages that copy a lower bus (`AutoDecode.isCopy`, the rule Decode uses; sent frames never) are hidden in Messages and Frames behind a *Show copies (N)* chip (`AppModel.copies`: `AutoDecode.decideCopies` decides each message once, during a stream when it and its lower-bus messages have 200 frames, reading only its first 200 and the lower buses' frames over that time (`Analysis.payloads` `limit` / `span`), off the main thread, at most every 3 s, not while loading; decided again when a merge replaced the messages, and for the rest once a stream stops; Frames and *Save frames* via `Filter.hiding`). A name joining several fields keeps the model's value names. Tests in `FillTest`, `AutoDecodeTest`. Also: the comma install's check reads the boot line dashkitd relays (the last `L` line before `O,restarted`); `HANDOFF.md` documents 0x29D's unreliable current (TODO 6) and the hardened dashkitd deploy. |
| [#77](https://github.com/ehoeve786/canlens/pull/77) | `HANDOFF.md`: on-device run 2 (build 483): live comma stream, remote start (step 18) passes; #76's race not hit by hand. Docs only. |
| [#76](https://github.com/ehoeve786/canlens/pull/76) | A stream started while a log loads (the session restore at start, then a tap on Live or a remote start) no longer shares the store with the load: the load writes only while it owns the store (`FrameStore.owner`, bumped by every `clear`, checked under the store's lock by `ifOwner`; tested in `StoreTest`), so a stream's start ends it, and it shows nothing; the session's merges are skipped; `mergeLogs` refuses while live. The live sink keeps a connection open when the store refuses a frame (the 2026-12-10 recording kept one frame per 2 s reconnect). Emulator test in `AppScreensTest`. |
| [#75](https://github.com/ehoeve786/canlens/pull/75) | Quieter comma-install dialog (owner's request after the 79567d3 install): one plain line per step (`Uploaded 694 KiB in 5.8 s`, `Verified`, `Back after 12 s`, `Runs the new build (79567d3)`, `Confirmed valid`), the DashKit's raw lines folded under *Details* (open on the failed step), one-line result `Snapshot.summary` in the dialog, Share log and the notification. `InstallSteps.commit` (the result line ends with the last step's own line), `EspImage.commitOf` (tested); `InstallDialogTest`. |
| [#74](https://github.com/ehoeve786/canlens/pull/74) | False rollback after the 03b507c comma install (2026-12-10): the `V` line now ends in the short commit and the boot line gained `(<reset name>) prev_uptime=…` and `, <n> ms ago`. `EspImage.sameBuild` matches the date and time (and the commit when the image's version is one); `FirmwareLog.boot` reads fields by name and only a `boot: reset=` line. Tests in `EspImageTest`, `FirmwareLogTest`. |
| [#73](https://github.com/ehoeve786/canlens/pull/73) | Remote start for PocketPilot: `RemoteControlReceiver` (broadcast start/stop/status with its own token, off by default), `RemoteControl` in `:core` (tested), `CanLensApp` holds `AppModel` for the process, `/live` in the local API, `LiveService` without the location type when it's refused. Emulator test `RemoteControlReceiverTest`. |
| [#72](https://github.com/ehoeve786/canlens/pull/72) | A session log that is no longer on the phone (the upload removed it) gets a plain message instead of `FileNotFoundException: No item at content://…` (`AppModel.openLogs`). |
| [#71](https://github.com/ehoeve786/canlens/pull/71) | `tools/charge.py` (charging analysis, checked against the 2026-12-06 release values). Upload review leftovers: names GitHub would rename (leading/trailing dot) are not uploaded; `validRepo` refuses `.` / `..`; API replies capped at 8 MiB (`readCapped`); a device log whose MediaStore entry could not be made no longer stays in the busy set. Declined with reasons in `HANDOFF.md` TODO 12. |
| [#70](https://github.com/ehoeve786/canlens/pull/70) | `HANDOFF.md`: docs audit (merge times for #60 and #69, on-device step 17 passed, stale wording). Docs only. |
| `58dd971` (direct push, no PR) | `HANDOFF.md`: the first comma install done, devices, analysis tooling (the charging script, committed later in #71), related repos. Docs only. |
| [#69](https://github.com/ehoeve786/canlens/pull/69) | `HANDOFF.md`: on-device run 1 continued (DashKit USB recording, cellular upload). Docs only. |
| [#68](https://github.com/ehoeve786/canlens/pull/68) | `HANDOFF.md`: #67 merged, build 445 on the phone, on-device run 1. Docs only. |
| [#67](https://github.com/ehoeve786/canlens/pull/67) | Emulator tests in CI (`emulator` job, `app/src/androidTest`): launch and rotation, *Read the screen* gone (no `CAMERA`), a candump fixture through Messages › Message › Decode everything's report, the real `Recorder` (split, zstd, pending, device log), and the upload queue against a fake GitHub with the real `MediaStoreFiles` (verified delete, digest mismatch kept, pending/busy left, public repo refused, 422 tried 3 times, job network rule). `Recorder` takes `maxFileBytes` (tests use 256 KiB); `Uploads.jobInfo` is internal. Stale lint-baseline comment in `build.yml` fixed. |
| [#65](https://github.com/ehoeve786/canlens/pull/65) | One lookup for a plot key and one for a paged message's selector (`AppModel.signalOf` / `messageOf`, `SignalState.selectorFor`): the Plots tab, the Message tab's plots, signal export, the correlation search and the local API read a key the same way (DBC first, then a plotted or suggested one). Fixes: export used a plotted suggestion's old layout after it was saved; the Message tab and correlation search ignored suggestions; an event's paged fields were plotted from every page. |
| [#64](https://github.com/ehoeve786/canlens/pull/64) | Speed, no change in results: all plotted signals (Plots tab, Message tab plots, signal export) read in one pass (`FrameStore.series(requests)`); a series pass stops at the next chunk once its result is no longer wanted (`stop`, from the coroutine); the three community DBCs download at once; the session file is read off the main thread at startup (saving still waits for it). |
| [#63](https://github.com/ehoeve786/canlens/pull/63) | Copies and lookups written once, no behaviour change except named events keeping their DBC message name: `Suggestion.copy` / `sameNameCapped`, `Message.sent` / `carBus` (sent frames are bus 128 + car bus), `DbcMessage.changed`, `DbcState.owner` (bus's DBC, then all-bus, then the only one defining the id), one `Reconnecting` loop for the comma's chassis feed, its services and `DashKitWatch`. |
| [#62](https://github.com/ehoeve786/canlens/pull/62) | Repo-wide cleanup, no behaviour change: dead `Naming.ask` gone, one `hex` encoder in `:core`, `Upload.kt` rate-limit and rejected-file logic written once, `FrameStore.frameAt` binary-searches its chunk, the merged-log bus check stops early. |
| [#61](https://github.com/ehoeve786/canlens/pull/61) | `Signal.copy`: `renamed`, `withLayout` and the signal editor derive through it, so new `Signal` fields carry over. No behaviour change. |
| [#60](https://github.com/ehoeve786/canlens/pull/60) | A MediaStore rescan no longer leaves a finished recording on the phone forever. Date modified and generation are not treated as new bytes; the phone copy goes only when a fresh hash matches GitHub's digest and the size is unchanged. A file left for the next pass is named with why. |
| [#58](https://github.com/ehoeve786/canlens/pull/58) | DBC signal ranges `[min\|max]` are read and written back when a message is rewritten (rename, `/layout`, editor, new signal); before, they became `[0\|0]`. Redone from the unmerged `ccr-6b4f88f6-s32p8g` (deleted). |
| [#56](https://github.com/ehoeve786/canlens/pull/56) | *Allow uploads over cellular*, off by default (`UploadRoute`). Unmetered Wi-Fi unless the switch is on; then a validated non-roaming network, with Wi-Fi preferred over cellular. Roaming is excluded. A VPN that is up is kept. |
| [#55](https://github.com/ehoeve786/canlens/pull/55) | Keep a recording unless its digest and stat still match: `sha256` digest check, fresh stat before delete, `IS_PENDING` while recording, stale `starter` assets replaced after 30 min, private repo required. |
| [#54](https://github.com/ehoeve786/canlens/pull/54) | CANLens uploads finished recordings to the `canlens-logs` release by itself (Wi-Fi only, token in Settings), deletes the phone copy after a checked upload, and starts a new release when one is nearly full. Upload progress in Settings and a notification. Recording file size is a setting (25 / 100 / GitHub limit; default 100 MiB). |
| [#53](https://github.com/ehoeve786/canlens/pull/53) | `HANDOFF.md` › *Recordings storage*: recordings are uploaded from the phone to the private repo `ehoeve786/canlens-logs` (release `recordings`) and deleted on the phone; how to fetch them from a cloud session. Docs only. |
| [#52](https://github.com/ehoeve786/canlens/pull/52) | Three files per recording: the CAN log, `comma-log-<time>.log` and `dashkit-log-<time>.log` (owner's request: lines went missing when copying the DashKit's log view). Every device line as it came, after the phone's time; no more `diag` lines in the CAN log. `appendDeviceLine` (tested); `/list` and `/open` skip the device logs. |
| [#50](https://github.com/ehoeve786/canlens/pull/50) | `HANDOFF.md`: the owner's phone runs `0.1.368` (#49); the install-latest to-do is done. Docs only. |
| [#49](https://github.com/ehoeve786/canlens/pull/49) | *Read the screen* removed (owner's call): it crashed the release app on every tap (`TextRecognition.getClient` got a null ML Kit component). `CameraReader.kt`, its chip, `readingName`, CameraX, ML Kit and the `CAMERA` permission are gone; typed readings (`range=312`) stay. |
| [#48](https://github.com/ehoeve786/canlens/pull/48) `2477c1e` | `HANDOFF.md` refreshed with the CANLENS Bot recheck of 2026-12-07 17:32–17:41 Z. Docs only. |
| [#47](https://github.com/ehoeve786/canlens/pull/47) | `HANDOFF.md` brought current (branches, release, devices, to-do with acceptance criteria, open questions); `AGENTS.md` and `HANDOFF.md` both kept current with every change. Docs only. |
| [#46](https://github.com/ehoeve786/canlens/pull/46) `aad5e5e` | `HANDOFF.md` trimmed to this repo only. Docs only. |
| #45 | Install steps read the new firmware's log: `fw_update` lines (slot, verified, stopped) in upload/check; the boot line (reset reason, running slot, failed slot, build) decides restart/build and names why it went back; `app confirmed valid` ends stays (`FirmwareLog`, tested). App waits 200 s for dashkitd's answer (it waits 180 s). |
| #44 | Install diagnostics after the first real try (686 KiB taken, no `O,` line in 60 s, back on the old build): dashkitd waits 180 s, relays the DashKit’s log (`L`), reports `O,restarted`; the app shows the log per step, *Share log*, and the upload rate stays what it was at the end (it kept falling). |
| #43 | Comma install progress: steps with spinner/✓/✗, detail and time; upload bytes, %, KiB/s from the DashKit’s own `K`s (dashkitd `B`/`W` lines); restart, build, metrics, still up at 10 s; foreground `InstallService` with a progress notification; screen kept on while shown (`InstallSteps`, tested). |
| #42 | Comma firmware install without a live stream: host from the address field, the last address or a Wi-Fi search; a `DashKitWatch` (own connection to 62401) checks the restart's `V` / `M` lines. The install token is saved as typed (*Connect to comma* closed the sheet and dropped it). |
| [#41](https://github.com/ehoeve786/canlens/pull/41) `307176e` | DashKit firmware through the comma: live sheet › comma › *Install firmware through the comma* sends the `.bin` to dashkitd on port 62402 with the comma’s install token; file details first, no Park or car-off check (works while driving), no live stream needed; after the restart, a `V` match and a fresh `M` line are awaited and the missing one is named (`EspImage`, `DashKitStatus.builds` / `metricsLines`, tested). Needs the matching dashkitd on the comma. |
| [#40](https://github.com/ehoeve786/canlens/pull/40) | Performance review, no behaviour change: the USB stream asks Android whether the DashKit is still listed once a second on a silent bus (it asked at every 20 ms read timeout); a recording's time stamps are written without a string per frame (`appendSeconds`); `hexId` / `hexBytes` no longer go through `String.format` (every list row, every refresh); `FrameStore` writes a payload with one bulk put through the writer's own buffer view. Looked at and left: the 20 ms USB read timeout (transmit latency), sensor batching (frame order), the empty screen's logo animation. |
| [#39](https://github.com/ehoeve786/canlens/pull/39) | Battery review fixes: live retries back off to 60 s and the comma's network sweep runs at most once a minute; a stream with no frames for 10 min stops (it used to retry every 2 s with the wake lock held until Stop); phone sensors (GPS at 10 Hz) only while car frames come; stream notification at most every 10 s; recorder thread idle without a timeout; `GuidedTest` binds text-to-speech only while a test runs (it was bound for the app's whole life). Rules in `Reconnect` (`:core`, tested). Not done: pausing *keep decoding* off screen. |
| [#38](https://github.com/ehoeve786/canlens/pull/38) `47f0a3e` | After the Bluetooth link closes because the app left the screen, its state (Send sheet, `/ble` `state`) says so instead of still reading "Connected over Bluetooth" (build 293 phone test). `DashKitBle.close(why)`. |
| [#37](https://github.com/ehoeve786/canlens/pull/37) `45f3792` | Bluetooth link steps readable without logcat (build 288 test: no `CANLensBle` lines, and no INFO lines from any app on the phone): steps logged at WARN, and the last 50 kept in `LinkLog` (`:core`, tested), shown in the Send sheet and returned by `/ble` (read token). |
| [#36](https://github.com/ehoeve786/canlens/pull/36) `8ce4333` | Bluetooth connect that hung on "Connecting to the DashKit" (phone test of build 283, link shared with DashPilot and the car's apps): no cache refresh on every connect, discovery without an MTU answer after 3 s, a 15 s connect timeout that says which step got no answer (and, when the link was already up, that another app such as DashPilot holds it: on the phone, connecting worked only once DashPilot's GATT client was gone), failed discovery reported with its status, and `CANLensBle` logcat lines for every link step. Cause on the phone not yet confirmed. |
| [#35](https://github.com/ehoeve786/canlens/pull/35) | Battery drain with the app closed: the DashKit Bluetooth link stayed open in the background (status read every second, keepalive ping) and its 1 s loop kept running after the link ended, for as long as the process lived. The link now closes when the app leaves the screen (unless a send is running) and reopens on return; the loop stops when the link ends. Also: a live store drops the gaps of the chunks it drops (`FrameStore.dropGapsBefore`, tested in `StoreTest`), and the session writer's thread ends when the model is cleared (`SessionState.close`). |
| [#33](https://github.com/ehoeve786/canlens/pull/33) `0d44a97` | A live stream starts its recording at its first car frame (`LiveState.autoRecord`, on by default; *Record when a stream starts* in the live source sheet). A stream with no frames makes no file. The Record chip still starts and stops a recording by hand. |
| [#32](https://github.com/ehoeve786/canlens/pull/32) `b636376` | Share button on the Message tab: the message as text (bus, id, name, rate, the frame at the cursor, signals as DBC lines), built by `MessageShare` in `:core`. |
| [#31](https://github.com/ehoeve786/canlens/pull/31) | `/layout` `signed=-` is signed and `signed=+` is unsigned, matching a DBC (`@1-` / `@1+`). `1`, `true`, `yes` and `signed` stay signed; `0`, `false`, `no` and `unsigned` stay unsigned. |
| [#30](https://github.com/ehoeve786/canlens/pull/30) `ba60850` | Local API `/layout` updates one loaded signal’s start bit, length, byte order, sign, factor and offset (`DbcState.saveSignal`, so the running DBC changes, with the usual file and history write). Omitted fields stay. Invalid layouts return a JSON error. `/signals` includes the layout (`key=` reads one). |
| [#28](https://github.com/ehoeve786/canlens/pull/28) `b6b5660` | Recordings roll to a new file in the same folder at 25 MiB compressed. A batch is not split. |
| [#27](https://github.com/ehoeve786/canlens/pull/27) `a74b6db` | Community signals whose raw value is 0 on every applicable frame are skipped (mux: that page only); multiplexors and constant non-zero stay. AI names capped at **0.4** (below the 0.7 auto-tick) when the field changed only once, or every change is in the first/last **5%** of the log, capped at **30 s**; evidence e.g. `changed only once, only at end of log`. Same cap for sibling names that differ only by a trailing digit stem (`powerDownMode12`). Fill-in “few frames” (&lt;50) or “few flips” (&lt;6) still caps at **0.3**. |
| [#26](https://github.com/ehoeve786/canlens/pull/26) `1309cb5` | Ordered naming chain with automatic fallback: Gemini, OpenRouter, Mistral, Claude, Grok, or a custom OpenAI-compatible base URL. Several keys per provider. Rate (60 s) / credits+auth (until process restart) / transient (15 s) cooldowns, then the next entry. Defaults: `gemini-3.5-flash-lite`, `openrouter/free`, `mistral-small-latest`, `claude-opus-5-5`, `grok-4.7`. Existing Claude/Grok keys migrate in. |
| [#25](https://github.com/ehoeve786/canlens/pull/25) `8cf40cf` | Local API `/list` and `/open` for logs under `Download/CANLens`. `MANAGE_EXTERNAL_STORAGE` / `isExternalStorageManager()` only on **API 30+** (`SDK_INT >= R`); Android 10 uses MediaStore only. |
| [#24](https://github.com/ehoeve786/canlens/pull/24) `1b31a2e` | Grok (xAI chat completions) as a naming provider next to Claude; separate encrypted key and model. |
| [#23](https://github.com/ehoeve786/canlens/pull/23) `5d435f8` | Cleared and **deleted** the lint baseline. New warnings fail CI. Dependency/SDK-version lint checks are disabled so upstream releases do not fail a clean tree. |
| [#22](https://github.com/ehoeve786/canlens/pull/22) `3519ecb` | Review fixes: local API off by default with separate read/full tokens; keys encrypted and excluded from backup/transfer; recording and session save off the main thread; phone sensors off the main thread; send-once confirmation where Tx rules would block; BLE step timeouts and DashKit by address; wake lock timeout; release builds refuse the public debug key unless `-PallowDebugSignedRelease=true`; lint job starts failing on new issues. |
| [#15](https://github.com/ehoeve786/canlens/pull/15) `7661db8` | Decode speed, no change in results (a dump of 11,120 lines identical before and after): Decode 23–25% faster on the phone (19.1 M frames: 5.08 → 3.81 s without a DBC, 4.10 → 3.15 s with the Tesla DBCs). `FrameStore.values()` reads many signals in one pass (same as `series()`, checked on 21,401 signals); `windowFlips()` takes a message filter and counters sized to the payload. The event report, *Share a report* and *Fill in the bits* read the log once; *keep decoding* pauses at least twice a decode's time and skips when no new frames came; a cancelled decode stops; one Claude request at a time. |
| [#7](https://github.com/ehoeve786/canlens/pull/7) `3193a5f` | Variable DLC: a payload that grows or shrinks counts its added or removed bytes as changed in changed-byte and bit-flip scans (`FrameStore`, tested). A DashKit log that did not fit the store is reported as partly added, not as added. |
| [#6](https://github.com/ehoeve786/canlens/pull/6) `d1bfb1c` | Payloads moved off the heap into the store's shared-memory chunks (limit a quarter of free memory), so a 63-min comma recording (44.7 M frames) loads whole. Review fixes: automatic sending stops when the live stream stalls; BLE arm/disarm clear the queue; the DashKit clock survives a long bus silence; DBC edits go to the owning bus's DBC; failed Claude events are asked again; no double frames at a log part's boundary; CSV export of short extended ids; an earlier install's `api-token.txt` is reported; each session merge restored on its own. |

Also relevant, earlier: #20 removed the DashKit Wi-Fi link.

After #27, `AGENTS.md` was added on `main` as onboarding for people and agents (and must stay in date with later changes).

## Known issues and gaps

No `TODO`/`FIXME` markers in the Kotlin sources (`XXX` in DBC text is the standard unnamed node, not a task).

**Suggestion filters:** the shutdown-burst cap, enum value naming and hiding cross-bus copies landed with TODO 11 (see history). Still open: grouping a burst's fields as one event in the Decode list (they are only capped), and a burst or enum check on community suggestions (they are not named by a model).

**Operational:**

- An X Premium / Grok *subscription* does not include xAI API credits. Grok naming needs a key from [console.x.ai](https://console.x.ai).
- Settings › **The car** is blank by default (`carName` in preferences) and is prepended to naming prompts when set. The owner’s working string has been `2023 Tesla Model Y RWD LFP`; it is not a repo default.

**Not verified in this tree:** a Nov 30 session note that CAN id `0x7F0` (`COMMA_status`) was missing from a log. There is no `0x7F0` / `COMMA_status` message in the repo. `CommaStatus.kt` is comma *device* status over cereal, unrelated.

## Conventions

- **Keep `AGENTS.md` and `HANDOFF.md` current: update them in the same commit as any change.** `HANDOFF.md` holds the status (branches, release, devices), the ordered to-do with acceptance criteria, and open questions; write both so any agent can pick up cold. This repo only. If the change is a bug fix, feature, or convention shift, adjust the relevant sections (history, files, gaps, commands) in that commit. Do not leave the notes stale.
- Logic that can be unit-tested belongs in `:core`. Android, UI, and device I/O stay in `:app`.
- Tests and local checks: `./gradlew :core:test :app:assembleDebug :app:lintDebug` (JDK 17). Emulator tests: `./gradlew :app:connectedDebugAndroidTest` with an emulator or device attached (needs KVM; CI's `emulator` job runs them; `:app:assembleDebugAndroidTest` only compiles them). Logic still goes in `:core` with a unit test; `androidTest` is for MediaStore, JobScheduler and the Compose screens. What needs the real phone, car, DashKit or comma is a numbered list in `HANDOFF.md` › *On-device tests (PocketPilot)*: run only when the owner says they're free, never while driving. Lint is `warningsAsErrors` / `abortOnError`, **no baseline**. Checks that only track Google/Maven version numbers are disabled.
- **Subagents and the test hook** (`.claude/`, owner's setup 2026-12-17): the main session plans and signs off; `explorer` searches, `fixer` patches, `checker` reviews a patch against its callers; each returns only a short summary. The main session delegates when the owner asks (or has said it's the default). The hook runs `:core:test` after any Edit/Write of `core/**/*.kt(s)` (skips docs and `:app`; `:app` is checked by CI) and feeds a failure back. It does not replace the review rule below.
- **Before every push that changes code** (owner's standing rule, 2026-12-10): run `/simplify`, then `/code-review` on the diff, and fix what they find or note why not; then push, still with the owner's OK, and mention the review results in the push summary. Docs-only pushes are exempt.
- Short commit messages and PR descriptions. Recent feature PRs (#23–#27) were **squash-merged** into `main`.
- Release builds without `RELEASE_KEYSTORE` fail unless `-PallowDebugSignedRelease=true`. CI on this repo has the release key; forks do not.
- Every push to `main` that passes build publishes [canlens.apk](https://github.com/ehoeve786/canlens/releases/download/latest/canlens.apk) on the `latest` release. Notes include the short SHA and `build N` (`github.run_number`).
- Do not commit secrets, API keys, or token files. Keys live in `SecretStore` on the phone.
- **Keep Actions artifact retention short** (owner's rule, 2026-12-23: the account's 0.5 GB of free Actions storage ran out): artifact retention ≤ 3 days; the repo's default (and cap) for artifacts and logs is 3 days, set by the owner on 2026-12-23. In workflows, `retention-days` 3 at most, 1 for APKs and other large files; upload debugging artifacts only on failure (`if: failure()`). Anything worth keeping goes on a release (release assets don't count).
- Suggestions are for review: 0.7+ start ticked; below 0.7 they sit with “unnamed fields” until that chip is on.

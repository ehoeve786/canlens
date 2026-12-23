# Handoff

Last updated: 2026-12-23 (UTC).

Status of this repo only, for any agent (Claude, Grok, Codex, …) or person who picks it up with no history. Written against `main` at `f1d02d0` (#81). Times are UTC: from GitHub (PR merge times), file mtimes on the comma and phone, or this session's log; "≈" marks approximate ones, and "(Dispatcher)" marks times relayed by the coordinating session and not checked here. `AGENTS.md` has the codebase map and conventions; read it too.

**Start here:** read *Current state*, then *TODO*, then *Open questions*. `AGENTS.md` is the code map; this file is the status. Update both after every piece of work, in the same commit.

## CANLens

### What was done (recent PRs, newest first)

| PR | Merged (UTC) | Commit | What and why |
|---|---|---|---|
| #81 | 2026-12-10 19:30 Z | `f1d02d0` | USB write drops: the dashkitd reader is not the cause (gaps ≤ 124 ms); two firmware writers collide on the USB driver's lock (*Decisions* › USB write drops). Docs only. |
| #80 | 2026-12-10 18:47 Z | `acb02dc` | dashkitd with the reader's timing log deployed (18:41 Z reboot). Docs only. |
| #79 | 2026-12-10 18:20 Z | `774a724` | #78 merged, phone on 0.1.493, owner's decisions (emulator required check, next on-device run). Docs only. |
| #78 | 2026-12-10 17:56 Z | `86904af` | **Suggestion filters, TODO 11** (owner's choices via the Dispatcher): shutdown/wake-up bursts capped at 0.4 with a note; multi-bit enums asked for a name per value and capped at 0.4 when named without them; messages that copy a lower bus hidden in Messages and Frames behind *Show copies (N)*. `:core` tests in `FillTest` and `AutoDecodeTest`, each checked to fail on the old behaviour. Not tried on the phone. |
| #76 | 2026-12-10 16:47 Z | `cc7eff0` | **A live recording that kept almost nothing** (reported by the DashPilot session for the owner, 2026-12-10): `can-log-comma-2026-12-10-091337` (09:13–09:26 MST, driving) has 15,179 frames in 12.5 min, steady 2 s gaps, can3 9–24 and can0 0–4 frames a minute, while the phone's own bus 9 was normal and dashkitd on the comma served ≈2,400 frames/s. Cause, from the code (the phone's state at the time was not read): the session restore at app start loads the last recording; a stream started during that load (a tap on Live, or a remote start) shared the store with it, the load's frames (another clock) cut the store off (`truncated`), and from then on the live sink returned the store's `false`: each comma and dashkitd connection kept one frame, ended, and was opened again 2 s later. Fix: a load writes only while it owns the store (`FrameStore.owner`, bumped by every `clear`: a stream's start, *Close*; `ifOwner` checks it under the store's lock; `StoreTest`) and shows nothing of itself; the session's merges are skipped then; `mergeLogs` refuses while live; the live sink no longer ends the connection when the store refuses a frame (the recording goes on; said once). Emulator test `streamStartedDuringALoadKeepsTheStore`. A refused remote start (stop without a clear) no longer cuts a restore short. |
| #77 | 2026-12-10 17:03 Z | `be94444` | On-device run 2: comma stream, remote start (step 18) passes. Docs only. Its CI run (488) failed at *publish* on both attempts (build, lint, emulator green), so no APK of it was published. |
| #75 | 2026-12-10 16:09 Z | `3cabe6e` | **Quieter install dialog** (owner's request via the Dispatcher, 2026-12-10, after installing 79567d3 on build 475 worked): each step shows its mark, title, one plain line and time; the DashKit's raw lines (esp_image, mcp251xfd, can_filter, boot) fold under *Details*, opened only on the failed step; the end is one line (`Installed 0.3.2 (79567d3) · confirmed valid`). Share log still has everything. |
| #74 | 2026-12-10 14:37 Z | `9249007` | **False rollback in the comma install check** (handed over by the DashPilot session, 2026-12-10): the 03b507c install worked, but the dialog said it went back. `V` now ends in the short commit and the boot line has new fields; `sameBuild` compares date and time (and commit when the image's version is one), and the boot line is read by field name. |
| #73 | 2026-12-10 03:39 Z | `b04e3e2` | **Remote start** (owner's request via the Dispatcher, 2026-12-10, for PocketPilot rules on Bluetooth connect/disconnect): broadcasts `com.ehoeve.canlens.action.LIVE_START` / `LIVE_STOP` / `LIVE_STATUS` with extra `token` (Settings › *Remote start*, off by default) start, stop and report a live recording, idempotently; the answer is the broadcast result (code + JSON). `AppModel` now lives for the process (`CanLensApp`), so a start works with no screen; leaving the screen no longer stops a stream. Interface in README › *Remote start*. Not yet tried on the phone (on-device step 18). |
| #72 | 2026-12-10 00:34 Z | `1456e3c` | **A session's log that the upload removed** (owner's screenshot, 2026-12-10, build 445): reopening the last session showed `82131: java.io.FileNotFoundException: No item at content://media/external/downloads/82131`, because the 09:58 recording it pointed at had been uploaded and deleted. The message now says the file is no longer on the phone and where to get it. The session is not changed otherwise. |
| #71 | 2026-12-10 00:13 Z | `5a477c3` | **Charging tool, 0x27D, upload findings** (owner's decisions via the Dispatcher, 2026-12-09): `tools/charge.py` committed and checked on the 2026-12-06 release (TODO 13); 0x27D is two messages, the vehicle-bus one is the car's and the party-bus one is sent by the comma (TODO 5); four upload-review findings fixed with tests and three declined with reasons (TODO 12). TODO 4 mapped from the full sessions of 2026-12-07 and 2026-12-09 (modes 13 → 6 or 1 → 7 → 4; user mode 3 from ≈80 %); dash text for 13, 1, 4 still to note. |
| #70 | 2026-12-09 23:47 Z | `a3783c7` | **Docs audit** (owner's request via the Dispatcher, 2026-12-09): merge times for #60 and #69, on-device step 17 passed, stale "not run yet" and "Not in this PR" wording. Docs only. |
| — | 2026-12-09 23:35–23:37 Z | `7d49741`, `58dd971` | Direct pushes to `main` (owner's OK): the DashKit runs the fixed firmware, the first comma install done, analysis tooling, related repos. Docs only. |
| #69 | 2026-12-09 23:13 Z | `2885494` | **On-device run 1, continued** (owner parked, 2026-12-09 ≈16:02–16:10 local): steps 3, 4 (DashKit USB stream and recording), 10, 11, 13 (cellular upload of 14 files, digests 14/14, phone copies deleted) pass. *Allow uploads over cellular* is now on (owner's call). Docs only. |
| #67 | 2026-12-09 21:17 Z | `96a29f5` | **Emulator tests in CI** (owner's request via the Dispatcher, 2026-12-09; smaller split in the test: owner's call). New `emulator` job: API 34 `aosp_atd` x86_64, KVM, AVD snapshot cached; runs `app/src/androidTest` (`AppScreensTest`, `RecorderTest`, `UploadQueueTest`). Defaults taken without an answer: *Read the screen* is checked as gone (no chip, no `CAMERA`); "report" is Decode everything › *Share a report*; the job runs on every push like build and lint, and does not gate publish. All 10 tests pass on GitHub (run 48404623318, `f5754d3`; the emulator job takes about 5 min). Fixes on the way: emulator action v2.9.0 had no `aosp_atd` (now v2.38.0); a fresh install opens on the start screen (*Open logs*, *Live stream*), not the Messages chips. |
| #66 | 2026-12-09 20:49 Z | `1df3bdd` | **On-device test list** (owner's request via the Dispatcher, 2026-12-09): *On-device tests (PocketPilot)*, steps 0–17 for what emulator CI can't reach. Docs only; not run yet. Emulator CI plan proposed, waiting on the owner's answers. |
| #65 | 2026-12-09 03:53 Z | `61b3b3e` | **Skipped cleanups, part 3: one plot-key lookup, one selector lookup.** Behaviour fixes: export reads a saved suggestion's saved layout (it used the plotted one); the Message tab's plots and the correlation search see plotted suggestions; an event's paged fields plot only their own page; a suggestion uses the DBC's multiplexor when the DBC has one. |
| #64 | 2026-12-09 ≈03:50 Z | — | **Skipped cleanups, part 2: speed** (no change in results): one pass for all plotted signals, series passes that stop once superseded (signal editor keystrokes), parallel community DBC downloads, session file read off the main thread at startup. A log opened in the first fraction of a second after start could be replaced by the restored session (it was blocked before). |
| #63 | 2026-12-09 03:46 Z | `c10602d` | **Skipped cleanups, part 1** (owner's go-ahead 2026-12-09; merge each when green): `Suggestion.copy` and `sameNameCapped` (named events now keep their DBC message name, the one behaviour change), `Message.sent` / `carBus`, `DbcMessage.changed`, `DbcState.owner`, one `Reconnecting` loop in `LiveState`. Next: part 2 speed (one-pass plot series, cancellable scans, parallel community downloads, session restore off the main thread), part 3 behaviour fixes (one plot-key lookup, one multiplexor lookup). |
| #62 | 2026-12-09 02:19 Z | `7b747e9` | **Repo-wide cleanup** (owner's `/simplify repo wide`, 2026-12-09), no behaviour change: dead `Naming.ask` removed; a naming error message built once instead of through a thrown exception; one lowercase-hex encoder in `:core` (`hex`, used by uploads, `EspImage.sha256` and API tokens); the rate-limit test and the rejected-file bookkeeping in `Upload.kt` written once; `FrameStore.frameAt` binary-searches the chunk instead of walking back from its end (the Message tab on every cursor move; tested); the comma-or-DashKit check on merged logs stops at the first bus-2 frame instead of reading 50,000; Settings uses `Uploads.mib`; an unused import and a stale KDoc line gone. Left for separate PRs (they change behaviour or are wide): one `resolve(key)` for plot keys, one place for a paged signal's multiplexor, `Suggestion.copy`, sent-frame bus helpers, one DBC lookup chain, a shared reconnect loop, one-pass plot series, cancellable scans, parallel community downloads, startup session restore off the main thread. |
| #61 | 2026-12-09 00:07 Z | `67736ae` | **`Signal.copy`** (owner's /simplify pass on #58, 2026-12-09): `renamed`, `withLayout` and the signal editor derive a signal through one `copy`, so a field added to `Signal` carries over by default. No behaviour change. Skipped: `Signal` as a data class (changes equality), a single range value, ranges on AutoDecode `COPY_` suggestions (behaviour), keeping `SG_` receivers on rewrite (older, separate). |
| #60 | 2026-12-08 19:39 Z | `dc98e85` | **Upload rescan loop.** One finished CAN log (`can-log-comma-2026-12-08-102045.log.zst`) stayed in Waiting and Settings said "left 1 for the next pass" on every pass, with no asset of that name on `recordings`. `DATE_MODIFIED` / `GENERATION_MODIFIED` move when MediaStore rescans (publish forces a scan; opening the file can too) while the bytes do not. The stamp check treated that as a change and deleted the asset just uploaded. The phone copy is deleted only when a fresh hash matches GitHub's digest and the size is still the listed one (not pending, not busy). The status names each file left and why. |
| #58 | 2026-12-08 19:01 Z | `a65517a` | **DBC ranges kept** (owner's call 2026-12-08, after reviewing `ccr-6b4f88f6-s32p8g`): a signal's `[min\|max]` is read, and written back when CANLens rewrites its message (rename, `/layout`, the signal editor, adding a signal). Before, every signal of a rewritten message got `[0\|0]`. Redone on `main`; the old branch is deleted. |
| #57 | 2026-12-08 ≈18:50 Z | `df5bfd9` | This file: the first in-app upload run, merge times for #53–#56. Docs only. |
| #56 | 2026-12-08 18:03 Z | `499da22` | **Allow uploads over cellular** (Settings › Recordings upload, off by default). Unmetered Wi-Fi stays the rule until it is on. Then the job may run on any validated network that is not roaming, and a pass binds to validated unmetered Wi-Fi when one is up, otherwise the job's own network. Toggling the switch reschedules the job. A job with no network does not upload. A VPN that is up is kept. |
| #55 | 2026-12-08 17:56 Z | `7ea650e` | **Keep a recording unless its digest and stat still match**: delete only when the asset's `sha256` digest matches the bytes sent and a fresh stat (size, date and generation modified) matches the listing; recordings are MediaStore `IS_PENDING` until closed; a non-`uploaded` asset is replaced only after 30 min; the repo must be private. |
| #54 | 2026-12-08 17:08 Z | `ec03787` | **Recordings upload in the app** (owner's request 2026-12-08): Settings › Recordings upload, a GitHub token kept encrypted, Wi-Fi only, checked delete, release roll-over, progress bar in Settings and a notification, file size as a setting. See *Recordings storage*. |
| #53 | 2026-12-08 16:27 Z | `4c3ce0f` | Where recordings are kept now (*Recordings storage*). Docs only. |
| #52 | 2026-12-08 14:07 Z | `2578d86` | **Three files per recording** (owner's request 2026-12-08 ≈14:00 Z): the CAN log (frames, markers), `comma-log-<time>.log` and `dashkit-log-<time>.log` beside it, plain text, every device line as it came after the phone's local time (`2026-12-08T13:45:01.234-07:00 …`), flushed each batch. Lines used to go into the CAN log as `diag` lines, and copying the DashKit's log view lost lines (it keeps only the newest). The local API's `/list` and `/open` skip the device logs. |
| #50 | 2026-12-08 03:40 Z | `08e236a` | Phone recorded on `0.1.368`; install-latest to-do closed. Docs only. |
| #49 | 2026-12-08 03:11 Z | `e7d2185` | **Read the screen removed** (owner's decision, 2026-12-07 ≈23:40 Z). Tapping it crashed the release app every time (builds ≤ 334; crashes 2026-12-06 20:01 and 2026-12-07 16:28 MST): `TextRecognition.getClient` in `CameraReader.kt:101` got a null ML Kit component (retraced with build 334's `mapping.txt`). Deleted `CameraReader.kt`, its chip, `readingName` (its preference is cleared on start), the CameraX and ML Kit dependencies and the `CAMERA` permission. Readings typed in the marker box (`range=312`) still work. |
| #48 | 2026-12-08 02:54 Z | `2477c1e` | CANLENS Bot repo log. 2026-12-07 17:32–17:41 Z recheck: no open PRs; `main` read as `aad5e5e` (#46), build and lint success, publish success (latest APK build 344); no repo change, branch delete, or device access. The owner then asked to record this bot's repo work and when. Fetch at this commit: `main` `51ebac0` (#47), no open PRs, build/lint/publish success, latest APK build 351. #31 and #30 merge times below. Docs only. |
| #47 | 2026-12-07 16:20 Z | `51ebac0` | Current state, to-do acceptance criteria, and open questions. Docs only. |
| #46 | 2026-12-07 15:33 Z | `aad5e5e` | This file trimmed to CANLens only (other projects' status removed). Docs only. |
| #45 | 2026-12-07 01:47 Z | `8085193` | The install steps read the new DashKit firmware's own log (`FirmwareLog`, `:core`): the `fw_update` lines (target slot, verified, where it stopped) fill in the upload and check steps; the boot line (reset reason, running slot, failed slot, build) decides restart and build, and fails the install on a crash or watchdog reset, the written slot marked invalid, or another slot running; `app confirmed valid` ends the last step. The app waits 200 s for dashkitd's answer, since dashkitd now waits 180 s. |
| #44 | 2026-12-07 01:31 Z | `3640e0e` | Diagnostics after the first real install failed (686 KiB taken, no `O,` line within 60 s, the DashKit came back on its old build). dashkitd waits 180 s, relays the DashKit's log (`L`) and says `O,restarted`; the app shows the log under each step, *Share log*, and freezes the upload rate at the end (it kept falling). |
| #43 | 2026-12-07 00:17 Z | `8d31e94` | Progress view for comma installs: steps with spinner, ✓ or ✗, detail and elapsed time; upload bytes, %, KiB/s from the DashKit's own `K`s; foreground `InstallService` with a progress notification; the screen stays on while it shows (`InstallSteps`, tested). |
| #42 | 2026-12-07 00:03 Z | `2e9fe08` | Comma install without a live stream (host from the address field, the last address, or a Wi-Fi search); a `DashKitWatch` (its own connection to 62401) checks the `V` / `M` lines after the restart. The token is saved as typed, because *Connect to comma* closed the sheet and dropped it. |
| #41 | 2026-12-06 23:50 Z | `307176e` | DashKit firmware through the comma: the `.bin` goes to dashkitd on port 62402 with the comma's install token. No Park or car-off check: the owner wants to install while driving, and the only driving function that reads the DashKit is openpilot's lane-change check. |
| #40 | 2026-12-06 21:54 Z | `a0f1586` | Performance review, no behaviour change (USB poll once a second when silent, no string per frame in recordings, faster hex helpers, bulk `FrameStore` writes). |
| #39 | 2026-12-04 17:24 Z | `72fa578` | Battery: live retries back off to 60 s, the comma network sweep runs at most once a minute, a stream with no frames for 10 min stops, phone sensors only while car frames come, `GuidedTest` text-to-speech only during a test (`Reconnect`, tested). |
| #38 | 2026-12-04 15:55 Z | `47f0a3e` | After the Bluetooth link closes because the app left the screen, its state says so. |
| #37 | 2026-12-04 15:29 Z | `45f3792` | Bluetooth link steps at logcat WARN (the owner's phone drops INFO lines) and in a 50-step `LinkLog`, shown in the Send sheet and by local API `/ble`. |
| #36 | 2026-12-04 14:52 Z | `8ce4333` | Bluetooth connect that hung on "Connecting to the DashKit": 15 s timeout naming the step with no answer, discovery after 3 s without an MTU answer, no cache refresh on every connect. Root cause on the phone not confirmed; connecting worked once DashPilot's GATT client was gone. |
| #35 | 2026-12-04 14:11 Z | `fd2b29a` | Battery drain with the app closed: the Bluetooth link closes when the app leaves the screen (unless a send is running); the live store drops old gaps; the session writer's thread ends. |
| #31 | 2026-12-02 19:04 Z | `6ab804c` | `/layout` `signed=-` is signed and `signed=+` is unsigned, matching DBC `@1-` / `@1+`. |
| #30 | 2026-12-02 18:56 Z | `ba60850` | Local API `/layout` to change a loaded signal's start bit, length, byte order, sign, factor, offset. |

The rest of #22–#33, and the earlier #6, #7 and #15 (2026-11-28/29: payloads off the heap, variable DLC, decode speed), are in `AGENTS.md`.

### Current state

**Repo and releases** (checked 2026-12-11 ≈03:45 Z; older checks below):
- 2026-12-11 ≈03:45 Z: `main` is `f1d02d0` (#81). No open PRs. The `latest` release has build 508 = `f1d02d0` (asset 2026-12-10 19:32 Z); builds after 493 (#78) changed only docs. CI on `main` green since run 483, except run 488 (#77), which failed only at *publish*.
- Remote branches: only `main`, plus a cloud session's working branch while its docs change is open. `ccr-7aab56b4-sitg54` (re-created 2026-12-09 for docs) was deleted 2026-12-11 ≈03:40 Z by the Dispatcher from the owner's phone (Termux `gh`), at the owner's request; it held nothing that is not on `main`.
- 2026-12-09 ≈23:35 Z: `main` was `2885494` (#69).
- 2026-12-07 recheck: no open PRs.
- Recheck: `main` at `aad5e5e` (#46). Build and lint success; publish success (latest APK then build 344, published 15:36 Z). No repo change, no branch delete, no device access. The owner then asked to record this bot's repo work and when.
- Fetch at this commit: `main` is `51ebac0` (#47, merged 16:20 Z). Build, lint, and publish success. Build 351 is on the `latest` release as [`canlens.apk`](https://github.com/ehoeve786/canlens/releases/download/latest/canlens.apk) (asset updated 16:23 Z). #46 and #47 changed only docs, so the app code is still build 334 (`8085193`, #45).
- Remote branches on 2026-12-08 ≈19:15 Z: only `main`. The owner deleted the other five that day: the merged `ccr-0918968a-xphauy`, `ccr-7aab56b4-sitg54` and `ccr-82b55d4b-k90n1k`; `ccr-6b4f88f6-s32p8g` (DBC `[min\|max]`, redone as #58); and `cursor/tesla-layout-corrections-0f22` (closed PR #29, not revived; its layouts are in *Charging-limit findings* › *Layouts from the closed PR #29*). A cloud session can't delete branches (HTTP 403 from the API and from `git push --delete`).

**Devices** (comma and DashKit last read over SSH from this repo's sessions 2026-12-09 22:31 Z; dashkitd changes of 2026-12-10 from the sessions that made them):
- **2026-12-10 ≈18:10 Z:** the phone runs `0.1.493` = `86904af` (#78), per the Dispatcher (not read from the package manager).
- **2026-12-10 ≈16:50 Z:** the phone runs build 483 = `cc7eff0` (#76), installed by the owner ("Installed"); not read from the package manager (`dumpsys package` needs the owner's approval). Remote start on, battery optimization off for CANLens.
- **2026-12-09 ≈21:25 Z:** the phone runs `versionCode` 445 = `96a29f5` (#67), installed by the owner; read through PocketPilot (`cmd package list packages --show-versioncode`).
- **2026-12-08 ≈18:45 Z:** the phone runs `versionCode` 405 = `499da22` (#56), read through PocketPilot (`cmd package list packages --show-versioncode`). Build 395 (#54) was installed at ≈17:15 Z before that.
- Before: the owner's phone had CANLens `0.1.368` (`versionName` = `0.1.<build>`), i.e. build 368 = `e7d2185` (#49), installed 2026-12-08 ≈03:2x Z. Read by the coordinating session through PocketPilot; not checked here. It no longer has *Read the screen*, which crashed builds ≤ 351.
- The comma runs dashkitd `4cd84e2f…` (hardened + reader timing) since the 2026-12-10 18:41 Z reboot; see *dashkitd.py on the comma*. Before: the hardened `942e53e5…` (17:39–18:41 Z), and the #44 protocol `524c4f4f…` until 2026-12-10 17:39 Z.
- The DashKit's firmware:
  - 2026-12-07 15:06 Z: it ran the fixed firmware, `V,Dec  7 2026 01:35:00` (dashkit-firmware #14, `c6e62a3`, from `36429f8`). The owner flashed it over Bluetooth from the DashPilot app (owner, via the Dispatcher).
  - 2026-12-10: the owner installed `03b507c` (`Dec 10 2026 03:46:55`) through the comma with CANLens: `fw_update: verified, next boot: ota_1`, a clean boot. The install dialog said ✗ "went back to its old firmware": a false rollback, fixed in #74 (the new `V` and boot-line formats). So the comma install path works (owner, via the DashPilot session).
  - 2026-12-09 22:31 Z: it runs `V,Dec  9 2026 15:42:58`. The owner installed that build **through the comma with CANLens** (owner, via the Dispatcher, 2026-12-09 23:33 Z), some time before 22:31 Z.
- The first comma install on the fixed firmware succeeded per the owner. Its details (step log, boot `G` line, reset reason, `running` / `last_invalid`) were not captured: dashkitd keeps no log on the comma, and the comma rebooted at ≈19:55 Z. A recording that spans the install would have them in its `dashkit-log-<time>.log` (uploaded to `canlens-logs`); not checked.

**How to check the devices** (needs SSH to the comma or the phone on its Wi-Fi):
- dashkitd version: on the comma, `sha256sum /data/tools/dashkitd.py`, and compare with the table in *dashkitd.py on the comma*.
- Install port up: a connection to `<comma>:62402` with a wrong token gets `R wrong install token`.
- DashKit build: the `diag dashkit V,<build>` lines on `<comma>:62401` (about one a second), or CANLens's live sheet › comma, which shows the DashKit's build while streaming.
- Car off before any reboot: `/data/params/d/IsOnroad` reads 0.

### Recordings storage (off the phone)

Relayed 2026-12-08 ≈16:20 Z by the DashKit firmware session, at the owner's request; not checked from this repo.

- **Where:** private repo `ehoeve786/canlens-logs`, release tag `recordings`. Each recording file is one asset under its own file name (flat, no folders).
- **Upload (Termux):** the owner runs `~/canlens_upload.sh` in Termux on the phone. It uploads every `*.zst`, `*.csv`, `*.log` and `*.zip` under `/sdcard/Download/CANLens/{comma,dashkit,merged}` that the release doesn't have yet. The device logs from #52 (`comma-log-*.log`, `dashkit-log-*.log`) match `*.log`, so they go too. A 0-byte file is refused by GitHub (HTTP 400) and stays on the phone. `comma-rlogs/` is not uploaded (owner's choice).
- **Phone copies:** `~/canlens_verify_delete.sh --delete` deletes each one whose name, size and sha256 match its asset; without `--delete` it is a dry run. So most recordings, including those in *Charging-limit findings*, are now only in the release.
- **Status (relayed, from the Termux script):** 207 files, about 6 GB, uploaded and verified; their phone copies deleted.
- **Reading them from a cloud session:** attach the repo first (`add_repo` `ehoeve786/canlens-logs`). `gh release download` fails there (it needs GraphQL); use REST: `gh api repos/ehoeve786/canlens-logs/releases/tags/recordings` lists the assets, `gh api -H 'Accept: application/octet-stream' repos/ehoeve786/canlens-logs/releases/assets/<id>` downloads one.
- **Privacy:** recordings can hold GPS positions and the VIN. Keep the repo private; don't quote those values in commits, PRs or notes.
- **In the app (built 2026-12-08, needs a build with it on the phone):** Settings › *Recordings upload*. Off until turned on; the GitHub token is entered once, kept encrypted (`SecretStore` `githubToken`), not in backups. Token: a fine-grained PAT for only `canlens-logs`, Contents: Read and write, short expiry. That permission also allows pushes, so the repo stays logs-only. The repo must be private: each pass checks `GET /repos/{repo}` and refuses a public repo, and a 404/403 is reported as the token's scope.
  - What goes: as the script (same folders and endings, not `comma-rlogs/`, not empty files), once the recorder has closed the file. A recording is MediaStore `IS_PENDING` until it is closed; pending files are skipped. Uploads wait for unmetered Wi-Fi (or, when *Allow uploads over cellular* is on, any validated network that is not roaming, still preferring unmetered Wi-Fi) and while a live stream runs; a failure is retried with backoff from 60 s; a refused token (401/403/404) waits for a change. The cellular switch is off by default. Roaming is excluded. A VPN that is up is kept. Recordings are up to 100 MiB each by default, so cellular can use a lot of mobile data. A 422 is a duplicate only when the body says `already_exists`. Any other 422 fails that file, the pass continues, and the file is tried at most 3 times (the count is kept on the phone). Failed files are named in the status.
  - Delete: only when a fresh read of the file hashes to the asset's sha256 and the file is still the listed size and not pending. Date modified and generation are not a change: MediaStore bumps them on a rescan while the bytes stay, and requiring them deleted a just-uploaded asset on every pass (the phone copy stayed, and GitHub had no asset of that name). A file that is busy, pending, or a different size is kept for the next pass, and an asset this pass created is removed so the next pass can send it whole. A name already on GitHub is deleted only when the local sha256 matches; a missing or different digest is left on the phone and named in Settings. An asset that is not `uploaded` is replaced only when its `updated_at` is older than 30 minutes; a newer one is left this pass. Whether a file is still being written is checked again just before the upload and just before the delete. Settings names each file left and why.
  - Releases: the last `recordings*` release is filled; at 990 assets the next is `recordings-<yyyy-mm>`, then `-b`, `-c`, …
  - The Termux scripts still work beside it (they skip names already uploaded).
  - **First run, 2026-12-08** (build 405; recordings started 10:20:45–11:05:11 MST, phone time UTC−7): eight files, all now `uploaded` in `recordings` with a `sha256` digest, and deleted from the phone. The release went from 207 to 215 assets.
    - 18:10:56–18:12:32 Z: `comma-log` and `dashkit-log` of 102045, all three files of 103035, and the CAN logs of 104818 and 110511 (104.9, 104.9 and 32.3 MB CAN logs; about 3 MB/s).
    - `can-log-comma-2026-12-08-102045.log.zst` (51,002,684 bytes), the pass's first upload at 18:10:43 Z: GitHub kept the full size but left the asset `starter` with no digest. The app kept the phone copy; Settings said "left 1 for the next pass; trying again later" and listed it as waiting. At 18:41:23 Z, once the asset was 30 min old, the app deleted it and sent the file again (`uploaded`, digest set). Why GitHub left it `starter` is not known: the pass's reply was not logged.
  - **Second `starter` asset, 2026-12-16/17** (owner's screenshot, Settings at 18:59 MST): `can-log-comma-2026-12-16-173146.log.zst` (104,880,556 bytes, full size) was created on `recordings` at 2026-12-17 01:44:06 Z but left `starter`, no digest; the rest of that drive went up normally by 01:47:24 Z, and no other asset is unfinished. Settings: "left 1 for the next pass: … (upload in progress on GitHub); trying again later", *Waiting* 1 file, 100.0 MiB. **Cleared by itself:** the app replaced the asset at 02:15:21 Z, just after it turned 30 min old (`STALE_ASSET_MS`), as on 2026-12-08; it is `uploaded` with a digest (checked 2026-12-23). Two in ≈400 uploads, both 100 MiB CAN logs: why GitHub leaves an asset `starter` is still unknown (the upload's reply is not logged).
  - **Release roll-over works** (checked 2026-12-23): `recordings` stopped at 990 assets and the app made `recordings-2026-12` by itself; its first asset is from 2026-12-17 15:28 Z. It has 356 assets; all 1,346 in both releases are `uploaded`. Recordings from 2026-12-17 on are in the new release, so look in both.
    - Deleting the `starter` asset from a cloud session failed: "Creating, editing, or deleting releases is not permitted for this session type" (HTTP 403). Such a session can read the release but not change it.
  - **Progress:** Settings shows the file being sent (bar, MiB sent of total) and this pass's done / waiting / failed; a notification with a progress bar shows the same while a pass runs (owner's request, relayed and confirmed 2026-12-08).
  - **File size is a setting** (Settings › Recordings: 25 MiB, 100 MiB, or as big as GitHub allows; default 100 MiB). 25 MiB was chosen in #28 so files fit AI-chat attachment limits (owner, relayed 2026-12-08); with the upload, AI sessions can fetch files from the release instead. The default of 100 MiB: about 16 min of a comma drive (12.2k frames/s, 9.2 B/frame measured on `can-log-comma-2026-12-08-061000`). The split at 3/4 of the frame store (what the phone can load) still applies; at the phone's ≈2.75 GiB free that is ≈40 min. Larger files were declined: slower to open, a failed upload restarts the whole file, and a background job gets about 10 min.

### DashKit firmware through the comma: design

The phone never talks to the DashKit's USB port. dashkitd on the comma owns that port (`/dev/serial/by-id/usb-Espressif_USB_JTAG_serial_debug_unit_…-if00`) and the app talks to dashkitd.

- **Ports on the comma:**
  - 62401: candump-style feed of the DashKit's chassis bus (CANLens bus 3) and its diag lines. These are `(<t>) diag dashkit G,<log>`, `M,<metrics>` and `V,<build>`; `V` comes about once a second.
  - 62402: the install port.
- **Install protocol (62402):**
  1. The app sends `OTA <size> <sha256> <token>\n`.
  2. dashkitd answers `R <why>` (wrong or missing token; size outside 1..0x200000) or `S`. `S` is the handshake: the app sends nothing large until it comes.
  3. The app sends the image. dashkitd checks the sha256 and the `0xE9` magic, pauses its own port writes (`/tmp/dashkit_ota`), and runs the firmware's USB install: `O,<size>`, then 512 bytes per chunk, each acked with `K`.
  4. While that runs it sends `B <bytes> <size>` (what the DashKit took, every 16 KiB and at the end), `P <percent>` (every 5 %), `W` (all written; the DashKit checks the image), and `L <line>` (the DashKit's `G` log lines).
  5. The final line is `O,ok`, `O,error …`, or `O,restarted` (the port went away after the image with no answer). dashkitd waits up to 180 s after the last chunk.
- **Token:** the comma's `/data/tools/dashkit-ota-token` (mode 600). The owner reads it over SSH and types it into the app, which keeps it in `SecretStore` as `commaInstallToken`. Never print it or commit it.
- **Checks after the restart** (`LiveState.verifyInstall`; steps in `InstallSteps`):
  1. Restart: any fresh line 1 s after the answer.
  2. Build: a `V` line that `EspImage.sameBuild` matches to the file's date and time (and its commit, when the image's version is one; since 2026-12-10 the line ends in the short commit); or, with newer firmware, the boot line running the written slot.
  3. Running: an `M` line after that.
  4. Stays: `app confirmed valid`, or with older firmware another `M` 10 s later and no other build. The firmware marks the slot valid at 10 s; before that, a reset rolls it back (`CONFIG_BOOTLOADER_APP_ROLLBACK_ENABLE`).
  - Time limits: 60 s from restart to running, 25 s for stays.
- **Integrity:** the firmware is unsigned. The sha256 check is the only integrity check.
- **Code:** `EspImage.kt`, `InstallSteps.kt`, `FirmwareLog.kt` (`:core`, tested); `LiveState.flashThroughComma` / `sendToComma` / `verifyInstall`, `InstallService.kt`, and `CommaFirmware` / `InstallProgress` in `MessageList.kt` (`:app`).

### dashkitd.py on the comma (NOT in git)

dashkitd lives at `/data/tools/dashkitd.py` on the C3X and is edited in place. The comma's manager restarts it only when the comma reboots. It is not in this repo or any other.

To reboot the comma, only with the car off (`/data/params/d/IsOnroad` = 0) and when the owner asks:

```sh
printf 1 > /data/params/.DoReboot.tmp && mv /data/params/.DoReboot.tmp /data/params/d/DoReboot
```

| File | sha256 | What it is |
|---|---|---|
| `dashkitd.py` (running since 2026-12-10 18:41 Z reboot) | `4cd84e2f2c0b6d3c6a5e887ab5a35fb36587c82005997a1182fc11460d53826b` | Hardened + reader timing: once a minute, the longest wait between two reads of the DashKit's port to `/tmp/dashkitd_gaps.log` (`<UTC> max_gap_ms=… reads=… clients=…`, rotated at 200 KB to `.1`); `gc.freeze()` in the reader; one write fd kept for the once-a-second `L,1`. For the DashKit's USB write drops (M field 10, ≈1.4/min with 16 KB of send buffer ≈ 0.2 s): a minute with `max_gap_ms` ≥ 200 points at the reader. First minute: 105 ms. |
| `dashkitd.py.pre-gaps` | `942e53e5bcabf847fe47836209d7dc660e246ae78aad868681741709468d6749` | Hardened (TODO 2): no HUPCL on the port; after `O,restarted`, relays the DashKit's boot line as `L …` (up to 20 s). Ran 17:39–18:41 Z. |
| `dashkitd.py.pre-harden` | `524c4f4f0c1de4613fb39aed3ac7369ff3fa6c69284bd80b75316e829efdd89e` | #44 protocol: `B`/`P`/`W`/`L`, 180 s wait, `O,restarted`. Written 2026-12-07 00:31 Z (mtime); loaded at the 2026-12-07 ≈02:05 Z reboot. |
| `dashkitd.py.ota-v4` | `f9853e3e57d3c1d19bfedd97c8927b97c779a8e027f62517df0127cb43598ab8` | #43 protocol (`B`/`P`/`W`, 60 s wait): the version before the running one. Backup taken 2026-12-07 00:31 Z. |
| `dashkitd.py.ota-v3` | `39fd8658dd0c76cfe88a86fc4868149fcd4826467f49a3d0c5a5290c4d12a68b` | First 62402 version (#41/#42), before the `B`/`W` lines. Backup taken 2026-12-07 00:11 Z. |
| `dashkitd.py.ota-parked` | `c6e49dba10d592afcb8f8fe9afc48300c2c5f21d9eba36ba364e235050420d7a` | An earlier install-port draft. Saved 2026-12-06 23:47 Z. |
| `dashkitd.py.pre-ota` | `7875ec05c1942c0dfd3b6e552713cfaf9916b8cafcfaea9af6eb236b30487135` | Before any install port. Same content as `.v11`. Dated 2026-11-27 19:26 Z. |
| `.v1` … `.v12-auto-exp`, `.pre-sent`, `.pre-space` | — | Older backups from other work, made before this line of work. |

**A "hold" version was declined.** A further version (sha256 `3ffbe322add160e1f42a7695d5cf04ab80b9e236ba38ffe0b4ff8a72e7caa298`) holds the port for 15 s after the restart. The owner declined to deploy it (2026-12-07, before #44 was opened at 01:31 Z; exact time not logged). It was a scratch copy in a session that has ended, so treat it as lost. Do not deploy anything like it without the owner's word.

### Charging-limit findings (Supercharger, 2026-12-06)

- **Source data:**
  - Recordings, made under `Download/CANLens/comma/` on the phone; probably now only in the `canlens-logs` release (*Recordings storage*):
    - `can-log-comma-2026-12-06-191317`: 2026-12-07 02:13–02:16 Z, 192 s, 29→34 %, cold-limited.
    - `can-log-comma-2026-12-06-192735`: 2026-12-07 02:27–02:32 Z, 292 s, 54→65 %, includes the moment the cold limit ends.
    - `can-log-comma-2026-12-06-194027`: 2026-12-07 02:40 Z, 9 s, 81 %, "Battery Almost Full".
  - The phone clock is MST (UTC−7). The vehicle bus is `can1` in comma recordings.
- **0x472 BMS_chargeInfo** (layout from the owner's `tesla_vehicle_bus1.dbc`):
  - `BMS_voltageRegCurrentTarget` (8|12 ×0.5 A) is the limit actually in force. Pack current followed it within about 1 A in all three recordings (133 A cold, 205 A at the release, 157 A in the taper).
  - `BMS_chargeCurrentLimitMode` (35|5): 6 while "Battery Temperature Low" showed; 6→7 at 19:32:15 MST (2026-12-07 02:32:15 Z), when the warning cleared; 7 also in the taper.
  - `BMS_userChargeCurrentLimitMode` (32|3): 2 while cold, 0 one second after the release, 3 in the "Battery Almost Full" taper. Only one 9 s sample of 3.
  - Neither DBC has a value table for these two enums.
  - `BMS_vehicleChargeDcCurrentLimit` stays at 452–453.5 A: not the limiter.
- **Not limiters:**
  - 0x212 `BMS_chgPowerAvailable` (39|12 ×0.125) is the dash's "259 kW" and stays constant. On 2026-12-10 it read 67.3–68.7 kW for the whole charge while pack power peaked at 61.7 kW (≈0.91×): it looks like the station's offered power, not a car limit (not confirmed). The joshwardell layout (40|11) reads half of that.
  - 0x292 `BMS_instantChargePowerCapability` (48|16 ×0.05) settles at about 168 kW.
- **0x312 BMS_thermalStatus** is multiplexed on this car (mux = bits 0|2). The flat layouts in both public DBCs decode it wrongly. Layout from DashPilot's `tesla_legacy_model_y_vehicle.dbc`:
  - Page 0:
    - `BMS_minPackTemperature` 32|10 ×0.2 −40.
    - `BMS_maxPackTemperature` 43|11 ×0.1 −40.
    - `BMS_inletActiveHeatTargetT` 20|9, inlet passive 11|9 and inlet active cool 2|9, all ×0.25 −25.
    - `activeHeatingWorthwhile` bit 30.
    - `flowRequest` 56|8 ×0.25.
  - Page 1:
    - `BMS_activeHeatCellTargetT` 41|9 ×0.25 −25.
    - `hotCellTempLimit` 20|9, `coldStagnationLimit` 2|9, `activeCoolCellReferenceT` 32|9.
    - `i2tDeratingEnabled` bit 29.
  - At the release: minPack 35.0 °C, heat target 39.25 °C (4.25 °C under).
  - At 19:13–19:16: minPack 19–21 °C, target 42.5–43 °C.
  - In the taper: minPack 41.2 °C, target 40.0 °C.
- **0x332 BMS_bmbMinMax, mux 0** (brick thermistors):
  - TMin and TMax at 24|8 and 16|8 ×0.5 −40. These gave the dash's 21–23 °C at 19:13, and 41.0 / 45.0 °C at the release.
  - Model TMin is −40 throughout: raw 0, probably "not available".
- **Heater:** 0x3A1 `VCFRONT_hpBattHeatingPowerTrgt` (mux bit 0 = 1, 41|7 ×100 W).
  - 6.2–6.4 kW while cold.
  - Ramping 3.0 → 2.0 kW across the release, without stopping at it.
  - 0 W in the taper.
- **0x27D is two different messages** (corrected 2026-12-10; the earlier note "identical on all four buses" was wrong). Survey of the three charging recordings, the 2026-12-09 07:34 drive and the 2026-12-09 16:02 DashKit-on-phone recording:
  - **Vehicle bus (`can1`): 8 bytes, 10 Hz, a car frame.** Not constant during a charge on 2026-12-10 (189 / 779 / 211 distinct payloads in the three charging files, 1 in the parked file after), so "one constant payload per session" below holds only for the 12-06 sessions. Earlier note: one constant payload per Supercharger session (`F20A0020B2CCCAAB` at 19:13 and 19:40, `EC0A0020B2CCB2AB` at 19:27), all zeros when not charging (2026-12-09 drive and parked). It is also on the DashKit's own bus 1 in the 16:02 recording, when the DashKit was on the phone and not on the comma, and the DashKit reported "Sent 0", so neither dashkitd nor the DashKit injects it. Likely the charge port's DC limits, set once per session; the "nonsense" decode was a wrong layout, not an injected frame. Layout still unknown.
  - **Party/chassis buses (`can0`, `can2`, DashKit `can3`): 3 bytes, 10 Hz, another message.** Byte 1 is a 4-bit counter and byte 2 = byte 0 + byte 1 + 0x7F. On 2026-12-09 the autopilot side (`can2`, `can3`) carried `00 cc …`, while the comma's panda **sent** `01 cc …` on bus 0 (bus 128 in the recording = sent by the comma: 3,059 frames, 10 Hz). So the comma rewrites or sends it toward the car. Which code on the comma does that (openpilot's Tesla port or the owner's changes) is not checked.
- **0x29D `CP_dcChargeStatus` (checked 2026-12-10, TODO 6):** the car sends 5 bytes; joshwardell's `Model3CAN.dbc` says 4, so CANLens's community check never offers it (it skips a message whose length differs).
  - `CP_evseOutputDcVoltage` (16|13 ×0.0732422 V) is right: within 0.02 % (p95 0.06 %) of pack voltage (0x132) in `can-log-comma-2026-12-06-192735` and `-2026-12-09-035811`.
  - `CP_evseOutputDcCurrent` (0|15 ×0.0732467 A) is **unreliable**: no constant scale fits pack current. In 192735 (pack 203–207 A) it reads 127–129 A, ratio 0.62–0.63; in 035811 it stays at 108–111 A while pack current goes from 162 A to 183 A. The best least-squares scale (×0.1189) still misses by 3.7 % (median) and 9.8 % (p95), and the supply would sometimes be below what the pack takes. It may be a value the charger reports for itself, not the current into the car. Don't use it for power or current; use 0x132.
- **Charge taper map (TODO 4, 2026-12-10)** from two full Supercharger sessions in `canlens-logs`, read with `tools/charge.py <log> 60`. Times MST.
  - `can-log-comma-2026-12-07-195454` … `-205353` (11 files): cold pack, 39 % → 98.6 %, 20:04–20:47.
  - `can-log-comma-2026-12-09-035811`, `-042632`, `-050258`: warm pack (min 40 °C at plug-in), 32 % → 100 %, 04:04–04:59.
  - `BMS_chargeCurrentLimitMode` (0x472 35|5):

    | Value | When | What the data shows | Dash |
    |---|---|---|---|
    | 0 | not charging | current 0 | — |
    | 13 | 10–30 s after each plug-in or restart | current ramping up from 0 | not recorded |
    | 6 | cold pack, from plug-in | regTarget rises with pack temperature (128 → 186 A); ends when minPack reaches ≈35 °C (12-06 19:32: 35.0 °C; 12-07 20:24: 35.4 °C) | "Battery Temperature Low" (12-06) |
    | 1 | warm pack, from plug-in (12-09) | near-constant 170–194 A while the car could take more (`instCap` 168 kW): probably the charger's limit | not recorded |
    | 7 | from ≈74 % (12-07: after the cold release at 73 %) to the end | the taper: regTarget falls about linearly with SoC, 190 A at 74 % → 25 A at 99 %, and pack current follows it within 1–2 A | — (see user mode 3) |
    | 4 | 99.4–100 % (12-09 04:52–04:56, 4.5 min) | current held at 20 A, `instCap` drops from 168 to ≈7 kW; back to 7 at 100 % as current falls to 0 | not recorded |

  - `BMS_userChargeCurrentLimitMode` (0x472 32|3): **2** while mode 6 (cold), **1** with mode 1 (warm, 12-09), **0** from the mode-7 switch, **3** from ≈80 % SoC to the end (12-07 20:28:13 at 80.4 %, 12-09 04:30:19 at 80.5 %, also 12-06 at 80.3 %): the "Battery Almost Full" message (12-06). Back to 0 when unplugged.
  - **Session of 2026-12-10** (`can-log-comma-2026-12-10-191206`, `-193044`, `-200407`, `-201916`; MST; read 2026-12-11 with `tools/charge.py`): plugged in 19:24:44, unplugged 20:12:12, 47.2 → 100 %, pack up to 61.7 kW (165.8 A). The heater ran 5.2–5.7 kW on the drive in (preconditioning).
    - Mode 1 at plug-in (19:24:44, user 0→1 at 19:25:14), **no 13**; mode 6 from 19:25:38 (user 2, then **user 1 with mode 6** 19:29:04–19:42:52, then 2); 6→7 at 19:43:13 with minPack 35.0–35.4 °C at 78 % (the same ≈35 °C release); user 2→0 at 19:43:22, 0→3 at 19:44:41 (80.3 %); mode 4 20:05:44–20:09:55 (99.4–100 %, 20 A, instCap 7.4 kW), then **back to 7** at 100 % until unplug.
    - **Station limit, 19:31:30–19:40:00:** `voltageRegCurrentTarget` 170–176.5 A but pack current 162.6–166 A (8–11 A short), pack 60.2–61.7 kW, while the mode still said 6 and user 1. 0x472 does not flag a station limit; current below the target by more than ≈5 A does. Elsewhere in the session current follows the target within 0.1 A.
    - DashPilot labels for it (mapping 13 Starting, 6 Battery Temperature Low, 1/7 Charging, 7 + user 3 Battery Almost Full, 4 Finishing; DashPilot's code not read from here): Charging 54 s → Battery Temperature Low 17.6 min (wrong during the station limit) → Charging 88 s → Battery Almost Full → Finishing 4.2 min → Battery Almost Full again. Suggested to DashPilot (owner's call): show a station limit when current < target − 5 A for ≥ 5 s, ahead of mode 6.
  - The 12-07 session restarted twice (20:35:32 and 20:41:27: mode 7 → 0 → 13 → 7 within 30 s, current dipping), probably the charger's.
  - Suggested value names for the owner's DBC (not in this repo; names for 13, 1 and 4 are guesses until the dash text is known):
    ```
    VAL_ 1138 BMS_chargeCurrentLimitMode 0 "NONE" 1 "BULK_LIMIT" 4 "TOP_OFF" 6 "COLD_PACK" 7 "TAPER" 13 "STARTUP" ;
    VAL_ 1138 BMS_userChargeCurrentLimitMode 0 "NONE" 1 "WARM_BULK" 2 "BATTERY_TEMPERATURE_LOW" 3 "BATTERY_ALMOST_FULL" ;
    ```
- **Layouts from the closed PR #29** (branch `cursor/tesla-layout-corrections-0f22`, commit `341d35d`, 2026-12-02; for a 2023 Model Y RWD with a heat pump). They were to be offered as ticked suggestions in the app; the owner closed the PR, and they are kept here to go into the owner's own DBC instead. Not rechecked since.
  - **Compressor:** the community DBCs have `CMPD_state` on `0x2A8`; on this car it is on **`0x2A7`** (679) with the same layout:
    ```
    BO_ 679 CMPD_state: 8 VehicleBus
     SG_ CMPD_speedRPM : 0|11@1+ (10,0) [0|0] "RPM" XXX
     SG_ CMPD_speedDuty : 11|10@1+ (0.1,0) [0|0] "%" XXX
     SG_ CMPD_inputHVPower : 21|11@1+ (10,0) [0|0] "W" XXX
     SG_ CMPD_inputHVCurrent : 32|9@1+ (0.1,0) [0|0] "A" XXX
     SG_ CMPD_inputHVVoltage : 41|11@1+ (0.5,0) [0|0] "V" XXX
     SG_ CMPD_powerLimitActive : 55|1@1+ (1,0) [0|0] "" XXX
     SG_ CMPD_state : 56|4@1+ (1,0) [0|0] "" XXX
     SG_ CMPD_wasteHeatState : 60|2@1+ (1,0) [0|0] "" XXX
     SG_ CMPD_powerLimitTooLowToStart : 62|1@1+ (1,0) [0|0] "" XXX
     SG_ CMPD_ready : 63|1@1+ (1,0) [0|0] "" XXX
    ```
    Bits 52–53 (`CMPD_25huntModeActive` in the community files) are not a signal: always 0.
  - **Rear motor power on `0x266`** (614): `SG_ RearPower266 : 41|11@1- (0.5,0) [0|0] "kW" XXX`. The community field at bits 0–10 reads garbage. Bit 40 is a live flag, not part of the power. The heat fields in bytes 2–4 were left alone: their meaning on this firmware is unconfirmed.

### Known bugs and gotchas

- **The first comma install failed** (history; fixed) (2026-12-07 ≈00:31 Z (Dispatcher)). The whole image was K-acked, no `O` line came, and the DashKit came back on its old build. DashPilot's diagnosis: the USB update runs in a task with a 3 KB stack that probably overflows in `esp_ota_end`. Reopening the port within 10 s of the restart can also reset the DashKit into a rollback.
  - The fixed firmware has the update in an 8 KB task, the boot line, and a flushed `O` line. It is on DashPilot's `dashkit-firmware` branch `fix/usb-ota-stack-and-boot-log` @ `36429f8` (≈2026-12-07 01:36 Z (Dispatcher)).
  - The fix was flashed over Bluetooth (running 2026-12-07 15:06 Z, `V,Dec  7 2026 01:35:00`), and the next build went on through the comma (2026-12-09). Firmware from before the fix must still go over Bluetooth first.
- **"A Bluetooth update is running" can stick** in the old firmware (fixed in the new one). An RTS reset clears it. On the comma, against the DashKit's serial port: TIOCMBIC DTR, TIOCMBIS RTS, 100 ms, TIOCMBIC RTS.
- **The phone drops the app's logcat lines**, at least for the Samsung on Android 17: INFO since 2026-12-04, and on 2026-12-09 (build 445) `CANLensBle` WARN lines did not show either. Read the Bluetooth link from `LinkLog` (Send sheet › *Show the Bluetooth link log*, or `/ble`).
- **Cloud sessions on the "Builds" environment** have the Android SDK (`/opt/android-sdk`) and build `:app` locally; no KVM, so no emulator. Other environments: CI is the only compile check.
- **A session can point at a recording the upload removed.** *Reopen at start* then finds no file (MediaStore id only, so the name shown is the id). Since #72 the status says so instead of a raw `FileNotFoundException`. The recording is in `canlens-logs`.
- **A stream started while a log loaded starved its recording** (fixed, #76). Signs: 2 s gaps, a few frames a minute on the car's buses, bus 9 normal. Stop and start the stream to recover on older builds.
- **The DBCs disagree.** The joshwardell and owner layouts conflict on 0x212, 0x292 and 0x27D. Check any decode against a physical quantity before trusting it.

### TODO (ordered; each with when it was raised and when it is done)

1. ~~**A comma install through CANLens on the fixed firmware**~~ **Done 2026-12-09, before 22:31 Z** (raised 2026-12-07 before 01:44 Z): `V,Dec  9 2026 15:42:58` installed through the comma with CANLens, succeeded per the owner. Details not captured (see *Current state* › Devices). The next comma install should keep *Share log* as the record.
2. **dashkitd hardening** (raised 2026-12-07 before 01:31 Z; needs the owner's yes before it is deployed). **Deployed 2026-12-10 ≈17:39 Z** (owner's yes; comma rebooted with the car off; old file kept as `dashkitd.py.pre-harden`; after the reboot 62401/62402 listen, the 62401 feed gave ≈2,400 can3 frames/s and the DashKit logged its boot line again when the reader connected). Still to prove: one install through the comma with the relayed boot line. Built as `/data/tools/dashkitd.py.hardened` (sha256 `942e53e5bcabf847fe47836209d7dc660e246ae78aad868681741709468d6749`, now `dashkitd.py.pre-gaps`; the running file is `4cd84e2f…`, the same plus reader timing; the old `524c4f4f…89e` is `dashkitd.py.pre-harden`). **Waiting on:** one install through the comma that relays the boot line before `O,restarted` (next on-device run). After the DashPilot session's firmware facts (79567d3/03b507c: the firmware ignores DTR/RTS, the ESP32-S3 USB-serial resets only on RTS without DTR, rollback is the firmware's own 10 s timer, the boot line is logged again whenever a host starts talking, `app confirmed valid` only once): no other writer exists (`sport_kd` is a firmware log tag), so nothing more to hold; no 15 s hold (it would lose `app confirmed valid`); the port is opened without HUPCL; after `O,restarted` it reopens the port, sends `L,1` once a second and relays the first `boot: reset=…` line as `L …` (waits up to 20 s), then answers `O,restarted`: so the relayed line is the last line before `O,restarted`. CANLens reads only that line as the new boot line (`sendToComma`); a boot line logged during the upload is the old firmware's. Original plan items below, superseded by the facts above (no other writer to hold, no 15 s hold).
   - hold the other writers (sport_kd etc.) during the transfer;
   - wait at least 15 s after the restart before reopening the port, and reopen without toggling DTR/RTS;
   - relay the boot line's reset reason.
   - Done when: the new file's sha256 is in the table, a backup of the old one sits next to it, and one install through the comma passes item 1's check.
3. **Put dashkitd under version control** (raised 2026-12-07 ≈14:46 Z). Where is an open question (below).
   - Done when: the running file's sha256 matches a committed file, and the repo says how to deploy it.
4. **Map the charge taper** (raised 2026-12-07 02:41 Z). **Mapped 2026-12-10** from the full sessions of 2026-12-07 and 2026-12-09 (*Charging-limit findings* › Charge taper map). **Waiting on the owner** for the last part of the done-when: what the dash says during modes 13, 1 and 4 and user mode 1 (next Supercharger visit), and adding the `VAL_` lines to the owner's DBC (not in this repo).
   - Done when: every `userChargeCurrentLimitMode` / `chargeCurrentLimitMode` value seen is listed with what the dash said at that moment, and added as value names to the DBC used.
5. ~~**Find what sends 0x27D**~~ **Answered 2026-12-10** from existing recordings (*Charging-limit findings* › 0x27D): the vehicle-bus frame is the car's (also on the DashKit's own bus with the DashKit off the comma; the DashKit sent nothing); the party-bus 3-byte frame is a different message that the comma sends on bus 0. Left open: the vehicle-bus layout (goes with TODO 4), and which comma code sends the party-bus one.
6. ~~**Fix or drop the 0x29D current scale**~~ **Done 2026-12-10: unreliable** (found 2026-12-07 02:20 Z). No constant scale fits pack current within 2 % (*Charging-limit findings* › 0x29D); the voltage field is right. The app never offers the joshwardell layout for it (length 4 vs the car's 5). The owner's own DBC, if it has the signal, should carry a comment saying so.
   - Done when: against a recording with a known charger output, `CP_evseOutputDcCurrent` matches pack current within 2 %, or the signal is marked unreliable in the DBC.
7. ~~**Fix the stale comment in `build.yml`**~~ **Done 2026-12-09** with the emulator tests (stale since #23).
8. ~~**Keep the phone on the latest build**~~ **Done 2026-12-08 ≈03:2x Z:** `0.1.368` (#49) installed, read through PocketPilot by the coordinating session. Raised 2026-12-07 ≈16:15 Z. Install the newest `canlens.apk` again before testing any later app change.
9. **Check the three recording files on a drive** (raised 2026-12-08 ≈14:00 Z, after the build with this change is installed). Owner only.
   - Done when: a recording through the comma has `can-log-comma-<time>.log.zst`, `comma-log-<time>.log` and `dashkit-log-<time>.log` in one folder; the DashKit log has one `mcp251xfd: busN health` line a minute per bus for the whole drive; the CAN log opens in CANLens as before.
10. ~~**Turn on the recordings upload**~~ **Done 2026-12-08 ≈18:45 Z:** token saved and upload on (time not logged); the first drive's eight files are in the release and gone from the phone (*Recordings storage* › First run). Raised 2026-12-08 ≈17:10 Z.
   - Done when: after a drive, at home on Wi-Fi, Settings says "uploaded N; deleted N from the phone", the files are assets of the release, and *Waiting* says nothing.
11. ~~**Suggestion-filter gaps**~~ **Done 2026-12-10** (shutdown cluster, enum awareness, cross-bus echoes in the lists). Each has a `:core` test that failed on the old behaviour and passes now.
   - Bursts: a field whose every change lies in one 1 s window with ≥4 other such fields is capped at 0.4, `changed only in a burst with N others at <t> s` (`Fill.bursts`; test `aBurstOfFieldsIsCapped`, `burstsAcrossMessagesInAStore`).
   - Enums: ≥2 bits, 3–16 values, moving by jumps (not a counter or ramp) is marked for *Name the events* to name each value; named without value names it is capped at 0.4 (`Fill.Steps` / `enumLike`; test `enumsJumpBetweenAFewValues`).
   - Copies: messages copying a lower bus of the same recording (over the same stretch of time, so a bus that wakes later counts; a merged log is never a copy of the open one) are hidden in Messages, Frames and *Save frames* behind *Show copies (N)* (`AutoDecode.isCopy` / `decideCopies`, `Filter.hiding`; tests `copiesOfALowerBusAreFound`, `aBusThatWakesLaterIsComparedOverTheSameTime`, `aMergedRecordingIsNoCopyOfTheOpenOne`).
12. ~~**Upload review low findings**~~ **Done 2026-12-10** (2026-12-08 review). Fixed: **leading-dot names** (GitHub renames a leading or trailing dot, so the check after the upload never matched; `SAFE_NAME` now starts and ends with a letter or digit); **busy leak** (a device log whose `create()` failed stayed in the busy set; `Recorder.openLog` now takes it off); **response size** (API replies read through `readCapped`, at most 8 MiB, else an IOException and a retry); **`owner/..`** (`validRepo` refuses `.` and `..` as the repository name). Declined: **dedup suffix** (MediaStore's `name (1).log.zst` is not uploaded; the recorder's names are unique per second and the emulator test checks that, so only a hand-made copy hits it, and it stays visible in Files); **`VALIDATED` on Wi-Fi only** (kept as before #56 on purpose: a captive portal costs one failed pass and backoff, while requiring it would hold uploads on home networks Android can't validate); **`MAX_PAGES`** (20 pages = 2,000 items; a release holds at most 1,000 assets and the logs repo has a handful of releases).
13. ~~**Commit the charging script as `tools/charge.py`**~~ **Done 2026-12-10:** rewritten from the layouts in *Charging-limit findings* (the scratchpad copy was gone). On `can-log-comma-2026-12-06-192735` it gives mode 6→7 at 19:32:15 MST and user mode 2→0 at 19:32:16, minPack 35.0 °C, maxPack 44.8 °C, heat-cell target 39.25 °C, regTarget 204.5 A against pack −204.9 A, SoC 54→65 %. Listed in `AGENTS.md`.
14. **Delete the #15 benchmark leftovers** (raised 2026-11-29 ≈17:05 Z; waiting on the owner's go-ahead). On the phone `/data/local/tmp/canlens-bench` (≈215 MB, not checked since 2026-11-29: PocketPilot's `adb.query` can't list it), and on the owner's PC `%TEMP%\canlens-decode` (374 MB on 2026-12-11: a recording copy and the benchmark tools).
   - Done when: both folders are gone.

### Decisions waiting on a date or a moment

- **USB write drops (DashKit M field 10)** (owner, via the DashPilot session, 2026-12-10): ≈1.4 drops/min at ≈2,500 can3 frames/s. Each comma reboot adds a jump of ≈2,000–3,600 (17:38 Z: 11 → 2,097; 18:41 Z: → 5,716), as the DashKit writes while nothing reads. The reader timing build is on the comma (above); the DashPilot session is doubling the DashKit's USB send buffer to 32 KB on a branch held for the owner. **Result (2026-12-10, 18:43–19:20 Z, 38 min, read by the Dispatcher):** `max_gap_ms` median 101, p90 112, max 124, never ≥ 200. With no client (no recording) ≈1,800–1,900 reads/min and gaps ≈100–112 ms. With CANLens recording (19:18 on) ≈37–55 k reads/min and gaps 28–50 ms. The reader does not stall long enough to fill the DashKit's 16 KB send buffer, and most drops came while nothing recorded. **Cause found in the firmware (DashPilot session, 2026-12-10 ≈19:23 Z):** `usb_link.c` (frame lines) and `usb_log.c` (log copy) both call `usb_serial_jtag_write_bytes(…, 0)`; the ESP-IDF driver returns 0 at once when the other writer holds its `tx_mux`, even with room in the buffer, so a collision drops a frame batch of up to 1 KB (counted in field 10), and a log line is mislabelled `buffer full`. These are real lost lines (≈30 per batch), not phantom ones; field 10 counts only writes the firmware attempts while the comma is up. No tty throttling on the C3X (cdc-acm keeps its read URBs queued). Fix (2 ms lock wait for frame lines, 1 ms for log lines) from DashPilot's `fix/usb-write-lock` (`1c857b0`). **Running since 2026-12-10:** on 2026-12-11 ≈17:40 Z the DashKit reported `V,Dec 10 2026 19:39:38 f097a3b` and M field 10 = 0 (thousands before), with no comma reboot since 18:41 Z on 2026-12-10; the gap log still read 108–120 ms. Keep watching that field 10 stays flat and no `buffer full` lines come. The comma side is cleared. The gap-logging dashkitd can stay (it costs nothing); going back to the hardened file (`dashkitd.py.pre-gaps`) needs a comma reboot, so it waits for a reboot the owner OKs anyway.

- **Emulator job as a required check** (owner via the Dispatcher, 2026-12-10 ≈18:10 Z): make `emulator` a required status check on `main` once it has been green for 7 days without a flaky failure. Count from **2026-12-10** (green on every run from #76 to #78; the 2026-12-09 failures were the job's own bring-up in #67). Earliest: **2026-12-17**. Checked 2026-12-11: no `emulator` failure on `main` since then (run 488 failed only at *publish*). Check the runs since then for any `emulator` failure that a re-run fixed (a flake resets the count), then ask the owner before changing the branch protection.
- **Next on-device run** (owner via the Dispatcher, 2026-12-10): steps 5–7 and 14, plus one firmware install through the comma to prove the hardened dashkitd (the boot line relayed before `O,restarted`, read as the new boot line). Run them only when the owner says they're free and parked.

### Open questions (waiting on the owner)

- ~~**dashkitd hardening (TODO 2):** deploy it?~~ **Answered 2026-12-10: harden it** (owner, dialog); deploying still needs the owner's yes on the final file. A stricter "hold the port 15 s" version was declined once (2026-12-07).
- **Where dashkitd's source should live (TODO 3):** this repo, DashPilot's, or a repo of its own.
- ~~**Pause *keep decoding* while the app is off screen?**~~ **Answered 2026-12-10: keep as is** (owner, dialog). Decoding keeps running in the background.

### On-device tests (PocketPilot)

Drafted 2026-12-09 (owner's request, relayed by the Dispatcher). They cover what the emulator tests in CI can't: real USB and Bluetooth links to the DashKit and the comma, real recordings, and uploads over the phone's own network. Run them with PocketPilot on the owner's phone: `screen.*`/`ui.*` for the app, `adb.query`/`adb.logs` for state and logcat, and `termux.run` for file and checksum checks. Run 1 was on 2026-12-09 (below).

**Rules:**
- Run only when the owner says they're free. Never while driving.
- Steps marked **[owner]** need the owner at the car, with the car in Park.
- No transmit (Send) and no firmware install unless the owner asks for that step by name.
- Don't quote GPS positions or the VIN from logs anywhere.
- Record the build (`versionName`), the time in UTC, and pass/fail with the evidence for each step in *What was done*.

Paths: `D` = `/sdcard/Download/CANLens`, package `com.ehoeve.canlens`.

| # | Step | Expected | Check |
|---|---|---|---|
| 0 | Install the newest `canlens.apk` from the `latest` release | Build matches the newest green `main` run | `adb.query` `cmd package list packages --show-versioncode com.ehoeve.canlens` → run number |
| 1 | Cold start: `app.stop`, then `app.launch` | Messages tab shows, no crash dialog | `adb.logs` since launch: no `FATAL EXCEPTION` / `AndroidRuntime` for the package |
| 2 | Open a known log: `/open` via the local API, or the file picker, on one older recording | Messages list fills; frame count equals the log's line count (candump) | `termux.run`: `zstdcat <file> \| grep -c '^('` = count shown in the app |
| 3 | **[owner]** DashKit on USB-C, car awake: live sheet › DashKit USB | Frames stream; a recording starts at the first frame (*Record when a stream starts* on) | `D/dashkit/<recording>/can-log-dashkit-*.log.zst` exists; `adb.query` `dumpsys activity services com.ehoeve.canlens` shows `LiveService` running |
| 4 | Let 3 run for 2 min, then Stop | File closed, no longer pending; `dashkit-log-*.log` beside it if the DashKit sent lines | `termux.run`: `zstd -t <file>` OK; `zstdcat \| tail -1` is a whole line; `ls -l` size > 0 |
| 5 | **[owner]** Phone on the comma's Wi-Fi: live sheet › comma | Frames on buses 0–2 (and 3 from dashkitd); `comma-log-*.log` and `dashkit-log-*.log` beside the CAN log | Files in `D/comma/<recording>/`; the DashKit log has `mcp251xfd: busN health` about once a minute per bus |
| 6 | Split: set Settings › Recordings to 25 MiB, keep 5 streaming until > 25 MiB (or replay a busy drive) | A second file starts in the same folder; the first is ≤ 25 MiB plus one batch | `ls -l`; both pass `zstd -t`; the last frame time of file 1 < the first of file 2 |
| 7 | Stream timeout: stop the source's traffic (DashKit unplugged or car asleep) without pressing Stop | Stream stops itself after 10 min with no frames; service and wake lock go | `dumpsys activity services` no `LiveService`; `dumpsys power` no CANLens wake lock |
| 8 | **[owner]** Bluetooth link (DashKit's USB on the comma): Send sheet, link only, no send | "Connected over Bluetooth" within 15 s | Local API `/ble` (read token): `linked: true`, steps end in connected; `adb.logs` tag `CANLensBle` at WARN |
| 9 | Background the app (Home) for 30 s, then return | Link closed while away and reopened on return; state says why | `/ble` steps show close (left the screen) and a reconnect |
| 10 | Upload on Wi-Fi: Settings › Recordings upload on, at home on unmetered Wi-Fi, no stream running | Within one job run: "uploaded N; deleted N from the phone"; *Waiting* empty | For each file: asset on `recordings*` in `canlens-logs` with the same size and `sha256` digest (cloud session: `gh api …/releases`); phone copy gone (`ls`) |
| 11 | Verified delete: before 10, note `sha256sum` of each file | Phone copy deleted only for files whose digest matched | `termux.run` sums before = asset `digest` after |
| 12 | Wi-Fi only: *Allow uploads over cellular* off, Wi-Fi off, a finished file present | Nothing uploads; the file stays in *Waiting* | `adb.query` `dumpsys jobscheduler com.ehoeve.canlens` shows the job's constraint UNMETERED, not satisfied |
| 13 | Cellular: switch on, Wi-Fi off, not roaming | The job runs on mobile data and uploads | Settings status; `dumpsys jobscheduler` constraint changed to any network |
| 14 | Busy/pending: start a recording, let the upload job run during it | Running recording isn't uploaded (uploads wait while a stream runs) | Settings *Waiting* names it; no asset of that name |
| 15 | Local API: Settings › Local API on, read token from `D/api-token.txt` | `/status`, `/list` answer on `[::1]:62403`; a write path without the full token is refused | `termux.run` `curl -sg "http://[::1]:62403/status?t=$(cat $D/api-token.txt)"` → 200; `/rename` with the read token → 403 |
| 16 | No *Read the screen* (removed in #49) | No chip; no `CAMERA` permission | `adb.query` `dumpsys package com.ehoeve.canlens \| grep CAMERA` → nothing |
| 17 | Battery after a session: app closed 30 min | No CANLens wake lock, no running service | `device.battery_usage`; `dumpsys power` |
| 18 | Remote start (needs build with it, *Remote start* on, CANLens battery use Unrestricted, phone on the comma's Wi-Fi): from Termux or a PocketPilot rule, `am broadcast -a com.ehoeve.canlens.action.LIVE_START -p com.ehoeve.canlens --es token <token>` with CANLens closed (swiped away) | result 200 `starting`; within ≈10 s a comma stream and its recording; a second START: `already recording`; LIVE_STOP: `stopping`, then LIVE_STATUS `source: null` | `am broadcast` output; `dumpsys power` `canlens:live` while running, none after stop; the recording folder under `D/comma/`; logcat `CANLensRemote` (may be dropped on this phone) |

Steps not to run here unless the owner asks for them by name: a firmware install through the comma (the next one proves TODO 2) and any Send.

**Run 1 — 2026-12-09 ≈15:45–15:56 local (≈22:45–22:56 Z), build 445 (`96a29f5`), owner parked, car awake:**

| # | Result | Evidence |
|---|---|---|
| 0 | ✅ | `versionCode` 445 (installed by the owner) |
| 1 | ✅ | cold start restored the session (`can-log-comma-2026-12-09-095852.log.zst`, 4,211,741 frames, 797 messages); no crash in `adb.logs` |
| 2 | ✅ | `zstdcat … \| grep -c '^('` = 4,211,741 = app count; `zstd -t` OK |
| 8 | ✅ | Send sheet (not armed, sends disabled) › *Connect over Bluetooth*: connectGatt → state 2 → MTU 512 → services (transmit, control) → "Connected over Bluetooth" in 0.6 s; status "DashKit NOT armed, sent 0". DashPilot force-stopped on this phone and closed on the iPhone. |
| 9 | ✅ | Termux in front closed the link ("Closed while CANLens is out of view"); back in CANLens after 9 s it reconnected in 0.4 s (link log, 15 steps) |
| 12 | ✅ | phone on mobile data: UploadJob waits, network request WIFI + NOT_METERED, connectivity unsatisfied |
| 15 | ✅ | `/status` 200 with the read token; `/rename` with it 403 |
| 16 | ✅ (indirect) | `appops` CAMERA at the default `ignore`; `dumpsys package` needs the owner's OK through `shell.exec`. The emulator test checks the same APK directly. |

Found: **no `CANLensBle` lines in logcat, not even at WARN** (`adb.logs`, level V, grep `CANLensBle` / `DashKit`); only the app's `W/libc` lines appear. The `LinkLog` (Send sheet, `/ble`) is what to read on this phone. Not run then: 5–7 (comma Wi-Fi, 25 MiB split, no-frames stop), 14 (needs a live source during an upload). 17 passed later (below). After run 2, still open: 5 (the `comma-log` / `dashkit-log` files beside the CAN log), 6, 7, 14.

**Run 1, continued — 16:02–16:10 local (23:02–23:10 Z):**

| # | Result | Evidence |
|---|---|---|
| 3 | ✅ | DashKit on the phone's USB-C › live sheet › *DashKit over USB*: 13,417 frames in 4 s, recording `dashkit/can-log-dashkit-2026-12-09-160203/` started at the first frame; `canlens:live` partial wake lock held while streaming |
| 4 | ✅ | after ≈2 min, Stop: "439518 frames kept"; file 3.6 MiB, `zstd -t` OK, 439,518 frames (= app), last line whole; `dashkit-log-…-160203.log` beside it (651 lines, `2026-12-09T16:02:04.037-07:00 S,0,98`); wake lock gone after Stop |
| 13 | ✅ | owner's call: *Allow uploads over cellular* switched on (left on). The job's request went from WIFI + NOT_METERED to INTERNET + VALIDATED + NOT_ROAMING and it started at once on mobile data; the help text changed to "Uses Wi-Fi when it is available, and cellular otherwise" |
| 10 | ✅ | 14 files, 126.4 MiB (the four comma drives of 07:34–09:58 and the 16:02 DashKit test) uploaded over cellular in ≈2 min; Settings: "Last: 16:09 uploaded 14; deleted 14 from the phone"; no recordings left under `comma/`, `dashkit/`, `merged/` |
| 11 | ✅ | sha256 of each file taken in Termux before the pass = the asset's `digest` on the `recordings*` release, 14/14, sizes equal |
| 17 | ✅ | Home at 16:11:05, app left in the background (not stopped) while the owner used other apps; at 16:41: no CANLens wake lock in `dumpsys power`, process idle (`top`: 0.0 % CPU, 108 MiB resident), no service work. `device.battery_usage` since the last full charge: CANLens 21.2 mAh (9 %), which includes today's streaming and the 126 MiB upload; Android's estimates sum to 8× the real drain on this phone, so compare apps, not mAh. |

**Run 2 — 2026-12-10 ≈09:52–09:58 local (≈16:52–16:58 Z), build 483 (`cc7eff0`), owner parked, car awake:**

| # | Result | Evidence |
|---|---|---|
| 5 (part) | ✅ | live sheet › *comma over Wi-Fi*: 19,653 frames in 4 s, 508,585 in ≈100 s (≈5,000/s), 508–516 messages, no "Retrying"; recording `comma/can-log-comma-2026-12-10-095255/` |
| #76 | ⚠️ partly | force-stop and reopen: the session restore loaded that recording whole (522,873 frames, 101.1 s) in under a second, so a Live tap right after launch came after the load: the stream was healthy (28,603 frames in its first seconds) but the race itself was not hit on the phone. It is covered by the emulator test `streamStartedDuringALoadKeepsTheStore` (passed in CI). A restore of a much bigger recording would be needed to hit it by hand. |
| 18 | ✅ | *Remote start* was already on; battery optimization turned off for CANLens (`app.set_battery_optimization`); the token copied in Settings and kept in Termux `~/.canlens-remote-token` (mode 600), sent by `~/canlens-remote.sh START\|STOP\|STATUS` (Termux's `am`, which does not wait for the result code, so codes and JSON were not read). CANLens swiped away, no process: LIVE_START at 09:57:23 → `canlens:live` wake lock 09:57:24, recording `can-log-comma-2026-12-10-095724/` (pending files growing). A second START: no new folder. LIVE_STOP at 09:58:04 → wake lock released 09:58:05, the three files published (pending cleared). The recording: 210,170 frames in 40.7 s (can1 91,869, can3 43,041, can0 36,803, can2 36,803, can9 1,654; ≈2,260/s on can1 and ≈1,060/s on can3, as healthy as 2026-12-10-092821). A START with a wrong token: no stream. |

### Analysis tooling

The charging analysis script is **`tools/charge.py`** (in git since 2026-12-10). The Termux `~/charge.py` on the phone decodes 0x312 with the flat (wrong) layout: don't trust its 0x312 columns. Needs Python 3 and `pip install zstandard` (or the `zstd` command) for `.zst`.
- **What it does:** `tools/charge.py <can-log-comma-*.log.zst> [bin_seconds] [--bus can1] [--utc-offset -7]` reads `can1` (the vehicle bus in comma recordings) and prints, per time bin:
  - 0x132 pack V / I and power;
  - 0x212 chgPowerAvailable;
  - 0x292 instChargePowerCapability and SoC;
  - 0x312 (page 0 min/max pack and inlet heat target, page 1 heat-cell target);
  - 0x332 brick TMin/TMax;
  - 0x3A1 heater target;
  - 0x472 mode, user mode, voltageRegCurrentTarget, vehicle DC limit.
  Then it lists every 0x472 mode change and the distinct raw 0x27D / 0x29D / 0x472 frames (those are not decoded: their layouts are unknown or suspect). Charging current is negative. Layouts are in *Charging-limit findings*.
- **Recordings:** most are no longer on the phone. Fetch them from `ehoeve786/canlens-logs` (*Recordings storage*).

### Build and test

- **Locally, with JDK 17:**

  ```sh
  ./gradlew :core:test :app:assembleDebug :app:lintDebug
  ```

  - Lint uses `warningsAsErrors` with no baseline.
  - Release builds need `RELEASE_KEYSTORE`, or `-PallowDebugSignedRelease=true`.
- **CI** (`.github/workflows/build.yml`):
  - On every push: `:core:test` plus the release APK, `:app:lintDebug`, and `emulator` (`:app:connectedDebugAndroidTest` on API 34; the `emulator-tests` artifact, with the report and logcat, is uploaded only when the job fails and kept 3 days; to see a passing run's tests, read the job log).
  - Artifact retention is short (Actions storage: 0.5 GB free, billed past it; full on 2026-12-23): `canlens-release` and `canlens-mapping` 1 day (the release job takes them minutes later).
  - On `main`: publishes `canlens.apk` and its R8 mapping `canlens-mapping.txt` to the `latest` release, with `versionCode` = run number. The mapping retraces a crash of that build only; an older build's mapping is gone once its artifact expires.
- **Claude Code config** (`.claude/`, 2026-12-17): subagents `explorer` (haiku), `fixer` and `checker` (sonnet), and a hook that runs `:core:test` after each edit to Kotlin under `core/` (≈1 s when nothing changed; a cold run took 92 s). Checked on a cloud session: docs edits skip it, a failing probe test returned exit 2 with the Gradle output. See `AGENTS.md` › Conventions.
- **Logic** that can be tested belongs in `:core`, with a test in `core/src/test/...`.
- **Docs:** keep `AGENTS.md` and `HANDOFF.md` current in the same commit as any change.
- **Merging:** squash-merge PRs. Merging and pushing to `main` need the owner's confirmation in the session doing it.
- **Cloud sessions:** on the "Builds" environment `:app` builds locally (see *Known bugs and gotchas*); elsewhere Google's Maven is blocked, so `:app` can't build there. `:core:test` runs in a copy of the project with only `:core` in its settings (the Kotlin JVM plugin and JUnit come from Maven Central, which can rate-limit: retry). CI is the check for `:app`.
- **Which build a phone runs:** `versionName` is `0.1.<build>` (`versionCode` = CI run number); the `latest` release notes name the build and commit.
- **Getting the APK:** after a green build of `main`, download the `canlens.apk` asset of the `latest` release (`gh api repos/ehoeve786/canlens/releases/tags/latest`). The release notes give the commit and build number.

### Related repos

- `dashkit-firmware` #14 (`c6e62a3`, from `36429f8`): the 8 KB OTA task and the `fw_update` / boot `G` lines that `FirmwareLog` and the install steps read.
- `dashkit-firmware` branch `fix/usb-write-lock` @ `1c857b0` (DashPilot session): the USB write-lock wait for the drops in *Decisions* › USB write drops; held for the owner, not flashed.
- DashPilot #34: the dash's "Limited by" uses the 0x472 / 0x312 / 0x332 findings above.
- dashkitd (`/data/tools/dashkitd.py` on the comma): the 62401 feed and the 62402 install port this app talks to. In no repo yet (TODO 3).
- `ehoeve786/canlens-logs` (private): where recordings are uploaded (*Recordings storage*).

### Working rules
- Pushes, PRs, merges, deletes and firmware flashing need the owner's confirmation in the owning session; relayed approvals don't count.
- Before every push that changes code: `/simplify`, then `/code-review` on the diff, fix or note each finding, and report the results with the push (owner's rule, 2026-12-10). Docs-only pushes are exempt.
- Never put personal details (email, location) in commits or external requests.

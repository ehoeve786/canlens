# Handoff

Last updated: 2026-12-07 14:55 Z.

Status of this repo and related work, for any agent or person who picks it up with no history. Written against `main` at `8085193` (#45). Times are UTC: from GitHub (PR merge times), file mtimes on the comma and phone, or this session's log; "≈" marks approximate ones, and "(Dispatcher)" marks times relayed by the coordinating session and not checked here. `AGENTS.md` has the codebase map and conventions; read it too.

## CANLens

### What was done (recent PRs, newest first)

| PR | Merged (UTC) | Commit | What and why |
|---|---|---|---|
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

Earlier history (#22–#33) is in `AGENTS.md`.

### Current state

- `main` builds green; build 334 (`8085193`, published 2026-12-07 01:51 Z) is on the `latest` release as `canlens.apk`.
- The comma runs dashkitd with the #44 protocol: rebooted 2026-12-07 ≈02:05 Z (check at 02:07 Z), port 62402 answers `R wrong install token` to a test with a fake token.
- The DashKit still runs its old build, `V,Dec  3 2026 22:46:48`. The fixed firmware has not been installed.
- No comma install has succeeded yet.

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
  2. Build: a `V` line that `EspImage.sameBuild` matches to the file's date, time and version; or, with newer firmware, the boot line running the written slot.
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
| `dashkitd.py` (running) | `524c4f4f0c1de4613fb39aed3ac7369ff3fa6c69284bd80b75316e829efdd89e` | #44 protocol: `B`/`P`/`W`/`L`, 180 s wait, `O,restarted`. Written 2026-12-07 00:31 Z (mtime); loaded at the 2026-12-07 ≈02:05 Z reboot. |
| `dashkitd.py.ota-v4` | `f9853e3e57d3c1d19bfedd97c8927b97c779a8e027f62517df0127cb43598ab8` | #43 protocol (`B`/`P`/`W`, 60 s wait): the version before the running one. Backup taken 2026-12-07 00:31 Z. |
| `dashkitd.py.ota-v3` | `39fd8658dd0c76cfe88a86fc4868149fcd4826467f49a3d0c5a5290c4d12a68b` | First 62402 version (#41/#42), before the `B`/`W` lines. Backup taken 2026-12-07 00:11 Z. |
| `dashkitd.py.ota-parked` | `c6e49dba10d592afcb8f8fe9afc48300c2c5f21d9eba36ba364e235050420d7a` | An earlier install-port draft. Saved 2026-12-06 23:47 Z. |
| `dashkitd.py.pre-ota` | `7875ec05c1942c0dfd3b6e552713cfaf9916b8cafcfaea9af6eb236b30487135` | Before any install port. Same content as `.v11`. Dated 2026-11-27 19:26 Z. |
| `.v1` … `.v12-auto-exp`, `.pre-sent`, `.pre-space` | — | Older backups from other work, made before this line of work. |

**A "hold" version was declined.** A further version (sha256 `3ffbe322add160e1f42a7695d5cf04ab80b9e236ba38ffe0b4ff8a72e7caa298`) holds the port for 15 s after the restart. The owner declined to deploy it (2026-12-07, before #44 was opened at 01:31 Z; exact time not logged). It was a scratch copy in a session that has ended, so treat it as lost. Do not deploy anything like it without the owner's word.

### Charging-limit findings (Supercharger, 2026-12-06)

- **Source data:**
  - Recordings, on the phone under `Download/CANLens/comma/`:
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
  - 0x212 `BMS_chgPowerAvailable` (39|12 ×0.125) is the dash's "259 kW" and stays constant. The joshwardell layout (40|11) reads half of that.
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
- **0x27D:** one constant frame for a whole recording, identical on all four buses (`F20A0020B2CCCAAB`, later `EC0A0020B2CCB2AB`). It decodes to nonsense, for example a maximum voltage below the minimum. It is probably not the real CP charge-limits frame; what sends it is unknown.
- **0x29D `CP_evseOutputDcCurrent`** (joshwardell layout) reads about 0.68× pack current. Its scale or field is probably wrong.
- **What DashPilot did:** it took these into its PR #34. The dash shows "Cold battery" on mode == 6; otherwise "Battery" when the current sits on the BMS target. Its no-mode fallback compares the 0x332 brick TMin, not the 0x312 minPack, against the heat target minus 3 °C. That matches both recordings, so no margin change is needed.

### Known bugs and gotchas

- **The first comma install failed** (2026-12-07 ≈00:31 Z (Dispatcher)). The whole image was K-acked, no `O` line came, and the DashKit came back on its old build. DashPilot's diagnosis: the USB update runs in a task with a 3 KB stack that probably overflows in `esp_ota_end`. Reopening the port within 10 s of the restart can also reset the DashKit into a rollback.
  - The fixed firmware has the update in an 8 KB task, the boot line, and a flushed `O` line. It is on DashPilot's `dashkit-firmware` branch `fix/usb-ota-stack-and-boot-log` @ `36429f8` (≈2026-12-07 01:36 Z (Dispatcher)).
  - Install that firmware the first time over Bluetooth from the DashPilot app. The old firmware's USB path is the one that fails.
- **"A Bluetooth update is running" can stick** in the old firmware (fixed in the new one). An RTS reset clears it. On the comma, against the DashKit's serial port: TIOCMBIC DTR, TIOCMBIS RTS, 100 ms, TIOCMBIC RTS.
- **The phone drops INFO logcat lines**, at least for the Samsung on Android 17. Log at WARN to see them, as `CANLensBle` does.
- **CI is the only compile check** in cloud sessions: there is no local Android SDK. Push and read the check runs.
- **The DBCs disagree.** The joshwardell and owner layouts conflict on 0x212, 0x292 and 0x27D. Check any decode against a physical quantity before trusting it.
- **`build.yml` has a stale comment:** it still mentions `app/lint-baseline.xml`, which was removed in #23.

### TODO (with context)

1. **First install of the fixed DashKit firmware** (raised 2026-12-07 before 01:44 Z, when #45 was opened; exact time not logged). Over Bluetooth from the DashPilot app, by the owner. Then try a comma install of a later build through CANLens: live sheet › comma › *Install firmware through the comma*. Check that the steps reach "Still up" with `app confirmed valid`. If it fails, *Share log* has the DashKit's own lines.
2. **Put dashkitd under version control** (raised 2026-12-07 ≈14:46 Z). Most likely in DashPilot's repo, which owns the bridge, with the comma copy as a deploy target. Include the hash table above.
3. **dashkitd hardening** (raised 2026-12-07 before 01:31 Z; owner approval needed before deploying):
   - hold the other writers (sport_kd etc.) during the transfer;
   - wait at least 15 s after the restart before reopening the port, and reopen without toggling DTR/RTS;
   - relay the boot line's reset reason.
4. **Map the charge taper** (raised 2026-12-07 02:41 Z). Record a full session from about 70 % to the end and list every `userChargeCurrentLimitMode` / `chargeCurrentLimitMode` change. Collect other values too, such as a station-limited session or a hot battery.
5. **Find what sends 0x27D** (found 2026-12-07 02:20 Z) on all four buses. Possibly the DashKit, dashkitd, or a panda echo: compare with a recording that has the DashKit unplugged.
6. **Fix or drop the 0x29D current scale** (found 2026-12-07 02:20 Z), using a recording with a known charger output.
7. **Fix the stale comment in `build.yml`** (stale since #23, merged 2026-11-30 17:08 Z).
8. **Suggestion-filter gaps** listed in `AGENTS.md` › Known issues (shutdown cluster, enum awareness, cross-bus echoes in the lists).

### Build and test

- **Locally, with JDK 17:**

  ```sh
  ./gradlew :core:test :app:assembleDebug :app:lintDebug
  ```

  - Lint uses `warningsAsErrors` with no baseline.
  - Release builds need `RELEASE_KEYSTORE`, or `-PallowDebugSignedRelease=true`.
- **CI** (`.github/workflows/build.yml`):
  - On every push: `:core:test` plus the release APK, and `:app:lintDebug`.
  - On `main`: publishes `canlens.apk` to the `latest` release, with `versionCode` = run number.
- **Logic** that can be tested belongs in `:core`, with a test in `core/src/test/...`.
- **Docs:** keep `AGENTS.md` current in the same commit as any change.
- **Merging:** squash-merge PRs. Merging and pushing to `main` need the owner's confirmation in the session doing it.

---- CROSS-PROJECT SUMMARY ----
## Cross-project status (Dispatcher summary, 2026-12-07)

Times marked (Dispatcher) were relayed and not checked in the CANLens session; CANLens times are from GitHub.

Projects: CANLens (Android CAN tool), DashPilot (dash apps + bridge; also owns dashkit-firmware), PocketPilot (Android phone MCP), SecureRemote (SSH MCP). Hardware: DashKit (ESP32) on the C3X (comma, IQ.Pilot) by USB; dashkitd at /data/tools/dashkitd.py.

### Done
- Battery and leak review:
  - CANLens #35–#39 (merged 2026-12-04 14:11–17:24 Z); PocketPilot #229 (Uber automation loop), #230; SecureRemote #92 (C3X keepalive 5 s).
  - DashPilot #21–#26, #28 (revert of LeakCanary #27, which crashed release builds), #29–#31.
- PocketPilot device.battery_usage:
  - #231: compares the estimates with the real drain (merged ≈2026-12-05 20:48 Z (Dispatcher)).
  - #232: flags impossible per-uid CPU (merged ≈2026-12-05 22:43 Z (Dispatcher)).
  - Finding: on the owner's S23 Ultra (Android 17) the per-uid CPU counters are broken: they survive full-charge resets and jump by thousands of hours. This is a platform bug, not an app bug.
- Phone configuration: Tesla app background location revoked (≈2026-12-05 02:30 Z (Dispatcher)) and its Bluetooth permissions revoked (≈2026-12-06 evening Z (Dispatcher)); Tessie handles the phone key; always-on display off (≈2026-12-06, time unknown (Dispatcher)).
- DashKit firmware install through the comma:
  - CANLens #41–#45 (corrected from #41–#43; merged 2026-12-06 23:50 Z – 2026-12-07 01:47 Z): TCP 62402 with token auth, the "S" handshake, progress view and foreground service; #44 the DashKit's log, 180 s wait and `O,restarted`; #45 reads the new firmware's update and boot lines.
  - dashkitd.py is edited in place on the C3X and is NOT in git. Backups (corrected): dashkitd.py.pre-ota, .ota-parked, .ota-v3, .ota-v4. The running file is the #44 version (written 2026-12-07 00:31 Z); it was loaded at the reboot on 2026-12-07 ≈02:05 Z. Hashes are in the CANLens section above.
  - The first install failed (≈2026-12-07 00:31 Z (Dispatcher)): all chunks K-acked, no O line, came back on the old build. Likely a 3 KB lanes_task stack overflow in esp_ota_end.
  - Firmware fix on dashkit-firmware fix/usb-ota-stack-and-boot-log @ 36429f8 (≈2026-12-07 01:36 Z (Dispatcher)): 8 KB update task, boot/partition G line, O-line flush, BLE-OTA owner plus 30 s timeout.
- Charging "Limited by" (DashPilot #34, opened ≈2026-12-07 02:33 Z (Dispatcher)):
  - BMS_chargeCurrentLimitMode (0x472) == 6 → Cold battery.
  - Otherwise, current within max(3 A, 2%) of BMS_voltageRegCurrentTarget (0x472) → Battery.
  - Uses the 0x312 heat target against the 0x332 brick thermistor minimum (corrected: not the 0x312 min pack temperature); removes the 20 °C cut-off and the misleading "Up to 259 kW" (BMS_chgPowerAvailable).
  - Recordings: can-log-comma-2026-12-06-191317 (02:13 Z), -192735 (02:27 Z) and -194027 (02:40 Z), all 2026-12-07, (Download/CANLens/comma on the phone).

### Open / to do
1. Dashboard lag (two phones on the DashKit), raised ≈2026-12-04 late evening Pacific / before 2026-12-05 02:18Z (Dispatcher) — awaiting owner approval:
   - Firmware: 1a per-device BLE drop counters; 1b STREAM_PKTS 3→8; 1c latest-value-per-ID; 1d 15–30 ms connection interval; 1e sticky primary plus round-robin.
   - Apps: 2a BlinkerHold 1000→500 ms, Ambient blinker on the lamp phase; 2b lightStatus in the background filter.
   - Then the drive test plan (baseline, iPhone alone, Android foreground, blinker off, wake test).
2. DashKit OTA:
   - Merge 36429f8 to daily.
   - First install via BLE OTA (the old firmware can't take the USB path safely), then verify the comma path.
   - dashkitd must hold all other writers (sport_kd etc.) during the transfer, wait ≥15 s after the restart, reopen without toggling DTR/RTS, and report the boot reset reason.
   - Optional: short sha in PROJECT_VER and the V line; a release job publishing dashkit-firmware.bin plus .sha256.
3. Put /data/tools/dashkitd.py under version control (raised 2026-12-07 ≈14:46 Z).
4. Charging limits:
   - Map the taper (raised 2026-12-07 02:41 Z). userChargeCurrentLimitMode looks like 2 = cold, 0 = normal, 3 = "Battery Almost Full" (seen once, at 81%); needs a full-session recording.
   - Follow-up PR for wording that matches the car.
   - (Corrected: no margin change is needed.) The no-mode fallback compares the 0x332 brick TMin, which was 41.0 °C at the release against a 39.25 °C target, so it already releases with the car. The 0x312 minPack was 4.25 °C under the target, but the dash doesn't use it.
   - Investigate 0x27D CP_dcChargeLimits (found 2026-12-07 02:20 Z): one constant frame on all 4 buses, so the station-limit flag is suspect.
5. hephaestusd bug: Panda.can_recv() got an unexpected keyword 'timeout_ms'. Not yet routed.
6. DashPilot: residual Activity leak (2 Activities after recreation); optional upstream PRs a–d; LeakCanary option (b).
7. PocketPilot: coordinated Kotlin bump or close dependabot #226; optional folding of isolated uids in battery_usage.
8. Battery follow-up:
   - Screen-off drain ~92 mAh/h vs ~65 baseline.
   - Confirm the Tesla BLE reconnects stay at 0.
   - Optional Samsung bug report on the batterystats counters.

### Working rules
- Pushes, PRs, merges, deletes and firmware flashing need the owner's confirmation in the owning session; relayed approvals don't count.
- Never put personal details (email, location) in commits or external requests.

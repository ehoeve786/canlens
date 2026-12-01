# CANLens — agent notes

Onboarding for people and agents working in [ehoeve786/canlens](https://github.com/ehoeve786/canlens). Claims below were checked against `main` at `a74b6db` (#27), the file tree, README, Gradle, and `.github/workflows/build.yml`. Do not treat this as a substitute for the code.

## Purpose

Kotlin/Jetpack Compose Android app for reverse-engineering CAN buses: open logs or a live stream, decode with DBC files, find and name new signals, and (when armed) transmit through a DashKit.

Two Gradle modules, JDK 17:

| Module | Role |
|---|---|
| `:core` | Pure Kotlin, no Android. Frame store, DBC, log formats, filters, analysis, AutoDecode, Fill, Naming, Tx rules, local-API path/token helpers. Covered by `./gradlew :core:test`. |
| `:app` | Android UI and device I/O. `AppModel` loads data and ties together state holders; one file per screen. |

**Live sources (current):** a comma device over Wi-Fi (openpilot `can` service on ZeroMQ; optional dashkitd chassis bus as candump on port 62401 → bus 3); a DashKit on the phone’s USB-C port. The DashKit’s Wi-Fi link was removed in #20. Bluetooth LE is for **transmit** when the DashKit’s USB port belongs to a comma 3X (`DashKitBle`), not a live frame source.

**Logs:** openpilot `rlog`, candump, DashPilot CSV, Vector ASC, SavvyCAN/Cabana CSV; plain or zstd/bzip2/gzip. Recordings go to `Download/CANLens/`.

**Decode / naming:** *Decode everything* lays out messages with no DBC entry. *Name the events* and *Fill in the bits* call an ordered chain of AI providers (Settings › Naming). *Check the community DBCs* downloads Tesla community files and offers signals the user’s DBCs lack, if they fit the frames seen (`AutoDecode.fromCommunity`).

**Local Termux API:** HTTP on loopback `[::1]:62403` only, **off until turned on** in Settings. Read token (`Download/CANLens/api-token.txt`): `/status`, `/messages`, `/signals`, `/values`, `/changed`, `/stats`, `/list`. Full token (`api-token-write.txt`, only while *Allow changes* is on): also `/rename`, `/name`, `/plot`, `/open`. Paths for `/open` stay under `Download/CANLens` (`ApiLogPath`). All-files access (`SDK_INT >= R`) is needed for logs Termux copied there; CANLens’s own recordings are visible through MediaStore on Android 10+.

## Layout

```
core/src/main/kotlin/com/ehoeve/canlens/core/   # pure logic
core/src/test/kotlin/com/ehoeve/canlens/core/   # unit tests
app/src/main/java/com/ehoeve/canlens/           # Android app
app/src/main/res/xml/                           # backup + data-extraction rules, USB filter
.github/workflows/build.yml                     # test, lint, release APK
```

### Key files

| Path | Role |
|---|---|
| `core/.../AutoDecode.kt` | Automatic layout + `fromCommunity` (length, mux pages, always-0 skip, misfit marking, lower-bus copies). |
| `core/.../Fill.kt` | Validates “Fill in the bits” proposals; few-frames/flips cap (0.3); thin/once/edge cap (0.4); `sharedStem`. |
| `core/.../Naming.kt` | Provider clients and fallback chain (Claude, Grok, Gemini, OpenRouter, Mistral, Custom). |
| `core/.../FrameStore.kt` | In-order frame buffer (off-heap chunks), one writer, many readers. |
| `core/.../Dbc.kt` | DBC parse/write, signals, mux, value names, statuses. |
| `core/.../Analysis.kt` | Value/correlation search and layout guesses. |
| `core/.../Tx.kt` | Transmit safety: Park, critical messages, send-once confirmation text. |
| `core/.../Live.kt` | comma discovery / ZeroMQ; dashkitd TCP candump (port 62401). |
| `core/.../LogReader.kt` | Log format readers. |
| `core/.../ApiAccess.kt` | Read vs full local-API tokens (constant-time compare). |
| `core/.../ApiLogPath.kt` | `/open` path confinement under `Download/CANLens`. |
| `core/.../CommaStatus.kt` | comma *device* health from cereal (`deviceState`, pandas, logs) — not CAN id `0x7F0`. |
| `app/.../AppModel.kt` | Loads logs, wires state, asks the naming chain, applies fill-in fits. |
| `app/.../SignalState.kt` | Decode list, community check, `nameField` / thin caps, rejected keys. |
| `app/.../Settings.kt` | Naming chain, car string, local API, tokens. |
| `app/.../LocalApi.kt` | Loopback HTTP server on port 62403. |
| `app/.../LiveState.kt` | Live stream + recording (writer thread, wake lock with timeout). |
| `app/.../Tx.kt` | Transmit UI (USB or BLE). |
| `app/.../DashKitBle.kt` | BLE GATT transmit client; per-step timeout; DashKit matched by address. |
| `app/.../Sources.kt` | USB DashKit I/O, log open, All-files vs MediaStore. |
| `app/.../SecretStore.kt` | API keys encrypted with Android Keystore; left out of backup/transfer. |
| `app/.../DbcState.kt` | Loaded DBC files, undo, export. |
| `core/src/test/.../` | `CoreTest`, `FillTest`, `NamingTest`, `StoreTest`, `AutoDecodeTest`, `ApiAccessTest`, `ApiLogPathTest`. |
| `.github/workflows/build.yml` | On push: `:core:test` + release APK; `:app:lintDebug`; on `main`, publish `canlens.apk` to the `latest` release (`versionCode` = run number). |

Community DBC URLs (in `SignalState.COMMUNITY`): opendbc `tesla_model3_party.dbc`, `tesla_model3_vehicle.dbc`, joshwardell `Model3CAN.dbc`.

## Change history (this line of work)

Recent `main` history, newest first. #22 is a merge commit; #23–#27 were squash-merged.

| PR | What landed |
|---|---|
| [#27](https://github.com/ehoeve786/canlens/pull/27) `a74b6db` | Community signals whose raw value is 0 on every applicable frame are skipped (mux: that page only); multiplexors and constant non-zero stay. AI names capped at **0.4** (below the 0.7 auto-tick) when the field changed only once, or every change is in the first/last **5%** of the log, capped at **30 s**; evidence e.g. `changed only once, only at end of log`. Same cap for sibling names that differ only by a trailing digit stem (`powerDownMode12`). Fill-in “few frames” (&lt;50) or “few flips” (&lt;6) still caps at **0.3**. |
| [#26](https://github.com/ehoeve786/canlens/pull/26) `1309cb5` | Ordered naming chain with automatic fallback: Gemini, OpenRouter, Mistral, Claude, Grok, or a custom OpenAI-compatible base URL. Several keys per provider. Rate (60 s) / credits+auth (until process restart) / transient (15 s) cooldowns, then the next entry. Defaults: `gemini-3.5-flash-lite`, `openrouter/free`, `mistral-small-latest`, `claude-opus-5-5`, `grok-4.7`. Existing Claude/Grok keys migrate in. |
| [#25](https://github.com/ehoeve786/canlens/pull/25) `8cf40cf` | Local API `/list` and `/open` for logs under `Download/CANLens`. `MANAGE_EXTERNAL_STORAGE` / `isExternalStorageManager()` only on **API 30+** (`SDK_INT >= R`); Android 10 uses MediaStore only. |
| [#24](https://github.com/ehoeve786/canlens/pull/24) `1b31a2e` | Grok (xAI chat completions) as a naming provider next to Claude; separate encrypted key and model. |
| [#23](https://github.com/ehoeve786/canlens/pull/23) `5d435f8` | Cleared and **deleted** the lint baseline. New warnings fail CI. Dependency/SDK-version lint checks are disabled so upstream releases do not fail a clean tree. |
| [#22](https://github.com/ehoeve786/canlens/pull/22) `3519ecb` | Review fixes: local API off by default with separate read/full tokens; keys encrypted and excluded from backup/transfer; recording and session save off the main thread; phone sensors off the main thread; send-once confirmation where Tx rules would block; BLE step timeouts and DashKit by address; wake lock timeout; release builds refuse the public debug key unless `-PallowDebugSignedRelease=true`; lint job starts failing on new issues. |

Also relevant, earlier: #20 removed the DashKit Wi-Fi link.

## Known issues and gaps

No `TODO`/`FIXME` markers in the Kotlin sources (`XXX` in DBC text is the standard unnamed node, not a task).

**Suggestion filters still do not:**

- **Shutdown-cluster heuristic** — many flags flipping together in a short window (&lt;1 s) near the end of the log are not grouped or down-ranked as one shutdown event. `Fill.thin` only looks at one field’s change times.
- **Non-binary enum awareness** — a multi-bit field is not treated differently from a flag beyond the existing once/edge/few-flips caps and always-0 / always-max misfit checks.
- **Cross-bus echoes in the UI** — `AutoDecode` already skips *suggestions* on a higher bus when ≥90% of its first 200 frames also appear on a lower bus (`copies()`, e.g. party bus on 0 and 2). The Messages/Frames lists still show both buses.

**Operational:**

- An X Premium / Grok *subscription* does not include xAI API credits. Grok naming needs a key from [console.x.ai](https://console.x.ai).
- Settings › **The car** is blank by default (`carName` in preferences) and is prepended to naming prompts when set. The owner’s working string has been `2023 Tesla Model Y RWD LFP`; it is not a repo default.
- `.github/workflows/build.yml` still comments that lint warnings live in `app/lint-baseline.xml`. That file was removed in #23; lint is zero-warning, no baseline.

**Not verified in this tree:** a Nov 30 session note that CAN id `0x7F0` (`COMMA_status`) was missing from a log. There is no `0x7F0` / `COMMA_status` message in the repo. `CommaStatus.kt` is comma *device* status over cereal, unrelated.

## Conventions

- **Keep `AGENTS.md` current: update it in the same commit as any change.** If the change is a bug fix, feature, or convention shift, adjust the relevant sections (history, files, gaps, commands) in that commit. Do not leave the notes stale.
- Logic that can be unit-tested belongs in `:core`. Android, UI, and device I/O stay in `:app`.
- Tests and local checks: `./gradlew :core:test :app:assembleDebug :app:lintDebug` (JDK 17). Lint is `warningsAsErrors` / `abortOnError`, **no baseline**. Checks that only track Google/Maven version numbers are disabled.
- Short commit messages and PR descriptions. Recent feature PRs (#23–#27) were **squash-merged** into `main`.
- Release builds without `RELEASE_KEYSTORE` fail unless `-PallowDebugSignedRelease=true`. CI on this repo has the release key; forks do not.
- Every push to `main` that passes build publishes [canlens.apk](https://github.com/ehoeve786/canlens/releases/download/latest/canlens.apk) on the `latest` release. Notes include the short SHA and `build N` (`github.run_number`).
- Do not commit secrets, API keys, or token files. Keys live in `SecretStore` on the phone.
- Suggestions are for review: 0.7+ start ticked; below 0.7 they sit with “unnamed fields” until that chip is on.

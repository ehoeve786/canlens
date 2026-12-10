# CANLens

An Android app for reverse engineering CAN buses: reads logs and live streams, decodes them with DBC files, and helps find and define new signals.

## What it does

- **One workspace**: four tabs share the time cursor and the selected message. *Messages* lists what is on the bus, *Frames* the frames themselves, *Message* the bits and signals of the selected one, *Plots* its and any other signals over time. The time bar with marks, markers and Record stays under all of them. The search button opens one box that goes to a time, a message, a signal to plot or a filter.
- **Logs**: openpilot `rlog`, candump logs and `ms,bus,id,data` CSV files (the two formats DashPilot records), Vector ASC, and CSV exports from SavvyCAN and Cabana; any of them plain or compressed with zstd, bzip2 or gzip. Open several route segments at once; they are loaded in order.
- **Live**: a comma device over Wi-Fi (its `can` service over ZeroMQ), or a DashKit on the phone's USB-C port. A live stream can be recorded to `Download/CANLens/<source>/<recording>/can-log-<source>-<time>.log.zst`, a zstd-compressed candump log of the frames (and your markers); what the devices say of themselves goes beside it as plain text, `comma-log-<time>.log` (the comma's log, device, pandas and processes lines) and `dashkit-log-<time>.log` (every line the DashKit sends: its firmware log, metrics, build), each line after the phone's time (`2026-12-08T13:45:01.234-07:00 …`). A recording continues in a new file of the same folder each time a file reaches the size chosen in Settings › Recordings (25 MiB, 100 MiB by default, or as big as the phone can open). It starts with the stream's first frame unless *Record when a stream starts* is off in the live sheet; the Record chip stops and starts it by hand. The stream and its recording keep going in the background and with the screen off; a notification shows the progress and has a Stop button. Allow CANLens unrestricted battery use (asked for once) or Samsung's battery saver may still stop it.
- **Upload**: Settings › *Recordings upload* sends each finished recording file to a GitHub release (default `ehoeve786/canlens-logs`, release `recordings`, then `recordings-<yyyy-mm>`, `-b`, … as releases fill) over unmetered Wi-Fi, and deletes the phone's copy once a fresh read matches GitHub's sha256 digest and the file is still that size. A file still being written is left, and Settings says which file and why. The repository must be private. *Allow uploads over cellular* (off by default) also uses cellular when Wi-Fi is not available; roaming is skipped, and a recording file is up to 100 MiB by default. Settings and a notification show the progress, including files that failed. Needs a fine-grained personal access token for only that logs repository, with Contents: Read and write and a short expiry. Contents: Read and write also allows pushes, so use that repository for logs only. The token is kept encrypted on the phone. `comma-rlogs/` is not uploaded.
- **DBC**: any number of DBC files, each for all buses or one bus. Message names, signal values at the cursor, value names. Edits are written back to the file outside the app the DBC was opened from (else a new one in `Download/CANLens/dbc/`), and each file's state before a run of edits is copied to `Download/CANLens/dbc/history/`; the last 30 edits can be undone.
- **Frames**: a table of the frames themselves. *Stream* lists every frame in order; *Fixed* keeps one row per message with what it last sent at the cursor. The bytes that changed since the message's previous frame are set off. Tap a row to move the cursor there and select its message; hold it to open the message. A filter narrows both, used filters stay as chips, and when nothing matches the table says which term is to blame:

  ```
  bus=1 id=249        terms side by side must all hold; or, not and brackets combine them
  id=100-1FF len>4    ids and data bytes are hexadecimal, a-b is a range
  d0=FF d2&0F!=3      byte 0 is FF, the low nibble of byte 2 is not 3
  t=73.5-75           seconds since the start
  DAS_lssState=FAULT  a DBC signal against a number or one of its value names
  changed             the payload differs from the message's previous frame
  stalk               part of an id, a message name or a signal name
  ```
- **Sessions**: the app comes back as it was left: the same logs, plots, marks, markers, cursor and filter. Named sessions (Open › Session) keep separate workspaces. DBC files are shared by all of them.
- **Two recordings of one drive** (Open › Add a log to this timeline): the second log is put on the first one's timeline. Its clock is matched to the first's by the frames both recorded, so the two line up to a few milliseconds even when the recorders' clocks were seconds apart. Its buses are numbered from 10 up (bus 1 becomes 11) and decoded like the bus they came from.
- **Saving**: from Frames, the listed frames (all, or those the filter lets through; optionally only between marks A and B) as a candump log or a `time,addr,bus,data` CSV. From Plots, the plotted signals' values as CSV.
- **Finding signals**:
  - A bit grid per message shaded by how often each bit flips, and a history strip of the payload over time.
  - Share (Message tab): the message as text for a chat or an issue: bus, id, name, rate, the frame at the cursor and its signals as DBC lines.
  - Marks A and B around the moment you did something in the car: *Changed only in A–B* lists the messages, and highlights the bits, that changed then and at no other time.
  - Markers: note what you did while recording; they are written into the recording and come back when it is opened.
  - *Find signal* by value (what the value was at moments you pick) or by a known signal it moves with.
  - *Compare with a log*: the bits that are constant in both logs but not the same, or that change in only one.
  - Suggested fields per message, guessed from how the bits flip, with counters and checksum-like bytes named.
  - *Guided test*: the app talks you through a test in the car hands-free (doors, lights, climate, seats, windows, wipers, passenger, charging), drops a marker at each step and runs it twice, so Decode can check that a bit changed at every repeat.
  - *Readings*: numbers you read off the car's screen (`range=312`), typed in the marker box. Decode looks for the field that carries them; it wants five readings of at least four values.
  - *Phone sensors*: the phone's motion, heading, GPS, light and air pressure can come in as bus 9 alongside a live stream (an option of the live source), so Decode can name the car's fields that follow them (speed, acceleration, yaw rate, heading). They run only while the car's frames come, and rest after 10 s without one.
  - A live stream that loses its source tries again after 2, 5, 15, 30, then every 60 s (the comma's Wi-Fi/hotspot search at most once a minute), and stops by itself after 10 minutes without a frame, so the phone can sleep.
- **Decode everything**: works out the layout of every message without a DBC entry (fields, counters, verified checksums, multiplexing) and names the fields that follow an already decoded signal, a reading or a phone sensor, or changed only at a marker. *Name the events* and *Fill in the bits* can ask an AI what those events and uncovered bits mean. In Settings › Naming, set the car and an ordered chain of cheap providers (Gemini, OpenRouter, Mistral, Claude, Grok, or a custom OpenAI-compatible base URL). Several keys per provider are fine; on rate limits, exhausted credits or a bad key the next entry is tried. Keys stay encrypted on the phone. Defaults: `gemini-3.5-flash-lite`, `openrouter/free`, `mistral-small-latest`. *Check the community DBCs* downloads them and offers the messages and signals they know that yours don't, if they fit the frames seen. Each suggestion comes with its evidence and a confidence, to review and add to the DBC.
- **Defining signals**: tap a bit, a suggestion or a search result to start a signal; the editor opens under the bit grid, which outlines the signal as you change it; adjust size, byte order, sign, factor and offset while a plot and a histogram of the whole log update; add value names and multiplexing; save it. Export the DBC when done.
- **Plots**: a view of its own for any signals from any messages, on one time axis. Add signals by name; states show as labelled coloured strips, measurements as lines, each with its value at the cursor. Below them, every state change in order, for the whole log or between marks A and B. Pinch to zoom, drag to pan, tap to move the cursor. *Overlay* draws all measurements on one chart, each filling the height or, with *One scale*, on one value axis: the way to lay the same signal from two merged recordings over each other.

## Live sources

- **comma**: the device must publish over ZeroMQ, which openpilot's `cereal/messaging/bridge` does. The app finds it on the phone's Wi-Fi or hotspot by its ZeroMQ greeting, and looks again whenever it stops answering at the address it was last found at (a hotspot hands out a new one now and then). An address can still be typed, with `:port` to override the port of the `can` service. When the comma's dashkitd serves the DashKit's chassis bus as candump lines on port 62401, it comes in as bus 3, on the comma's clock.
- **DashKit over USB**: the phone takes the place of the comma 3X on the DashKit's USB-C port. With the `canpilot-link` firmware the app gets every frame of both buses (`L,1` once a second) and the bus error counters. Older firmware only sends the few chassis-bus messages it always forwards. While it is the live source, a sheet shows its metrics, transmit counts and firmware log. Its setup page restarts it and installs new firmware over the same cable.
- **DashKit firmware through the comma** (live sheet › comma's setup; no live stream needed, the comma is reached at the address there, where it was found last, or by a search of the phone's Wi-Fi): the app-only `.bin` goes to dashkitd on the comma (TCP 62402, with the install token from the comma's `/data/tools/dashkit-ota-token`), which checks the token and the image's sha256, then runs the firmware's own USB install on the port it holds. It works while driving: until the DashKit is back (about a minute), openpilot's lane-change check has no DAS_lanes from it and holds lane changes back; nothing else openpilot drives with comes from the DashKit. CANLens shows the file's project, version and build time first, then each step as it goes (finding the comma, its answer, the upload as the DashKit writes it with bytes, % and KiB/s, its image check, the restart, the new build, its metrics, and still up 10 s later, when the firmware keeps the new slot), each with its time and the DashKit's own log lines (*Share log* sends the whole install as text); it goes on with the screen off or the app in the background, with its progress in a notification. After the restart watches dashkitd's DashKit lines (port 62401, its own connection) and waits up to a minute for the DashKit's build line to name the new build and for a fresh metrics line, and says which didn't come. Firmware that logs its update and boot shows more: the slot it writes and its verify result, the reset reason and slot it booted (a crash, watchdog or failed slot is named as the reason it went back), and its own "confirmed valid" line as the end. The DashKit falls back to its old slot if the new firmware doesn't start.
- **Sending through the DashKit** (Message tab › Send; over USB while the DashKit is the live source, else over Bluetooth, which leaves the DashKit's USB port to the comma 3X and uses the pairing DashPilot made; the Bluetooth link closes while CANLens is out of view, unless something is being sent over it, and opens again on return): one frame, the same frame repeated, a message's frames between marks A and B again, or each bit flipped in turn. Transmitting has to be armed. The firmware sends an id the car's own modules also send only right after the car's frame of that id, and drops the frame if no such moment comes: two senders of one id that start together can knock a module off the bus. Repeating, replaying and flipping bits are offered only while a decoded gear signal says Park, and never for messages that steer, brake, drive, restrain or carry the stalks. Sending one frame asks a second time when it is such a message, one no DBC names, or the car isn't reported in Park. Frames go out as written: counters and checksums are not updated.

## Remote start (PocketPilot and similar)

Another app can start and stop a live recording, for example a rule that starts it when the phone connects to the car's or the DashKit's Bluetooth and stops it a couple of minutes after it disconnects. Off until *Remote start* is turned on in Settings, which makes a token (*Copy token*; *Make a new token* locks out the old one). Each request is an explicit broadcast to `com.ehoeve.canlens` with extra `token`:

| Action | Extras | Does |
|---|---|---|
| `com.ehoeve.canlens.action.LIVE_START` | `source` = `comma` (default) or `dashkit`; `address` (comma, optional) | starts the stream, which records from its first frame; a stream of that source already running is left as it is (recording turned on if it was off) |
| `com.ehoeve.canlens.action.LIVE_STOP` | — | stops the stream and closes its recording; nothing running: nothing done |
| `com.ehoeve.canlens.action.LIVE_STATUS` | — | changes nothing |

The answer is the broadcast's result: a code (200, 400 bad action or source, 403 off or wrong token, 409 the other source is running, 503 Android refused the start) and JSON `{"result","source","recording","frames","flowing"}` (or `{"error"}`), with the state before the action. `am broadcast` prints both:

```
am broadcast -a com.ehoeve.canlens.action.LIVE_START -p com.ehoeve.canlens --es token <token> --es source comma
```

The local API's `/live` (read token) gives the same status. Starting with no screen open needs CANLens's battery use set to **Unrestricted** (Android 12+ lets only exempt apps start a foreground service from the background); without it the answer is 503. Started that way, the stream runs without the location service type, so the phone's GPS (bus 9) stays quiet until CANLens is opened. Leaving CANLens's screen no longer stops a stream: its notification's *Stop* does.

## Assistant API (Termux)

For an assistant working in the phone's own Termux, CANLens can answer HTTP on the loopback address `[::1]:62403` (not reachable from the network). It is off until turned on in Settings (the gear at the top). Every request needs a token as `t=`:

- the **read token**, in `Download/CANLens/api-token.txt` while the API is on, only looks: `/status`, `/messages?q=`, `/signals?q=` (or `key=`), `/values?keys=&from=&to=`, `/changed?from=&to=`, `/stats`, `/list?q=`, `/ble` (the DashKit Bluetooth link's last 50 steps with times, also under *Show the Bluetooth link log* in the Send sheet), `/live` (the live stream: source, recording file, frames, flowing);
- the **full token** may also change things: `/rename` and `/layout` (both write the DBC the app has loaded), `/name`, `/plot` and `/open` (loads a log under `Download/CANLens`). It works only while *Allow changes* is on in Settings, and only then is it in `Download/CANLens/api-token-write.txt`.

```
curl -s "http://[::1]:62403/status?t=$(cat /sdcard/Download/CANLens/api-token.txt)"
curl -s "http://[::1]:62403/list?t=$(cat /sdcard/Download/CANLens/api-token.txt)"
curl -s --max-time 600 "http://[::1]:62403/open?path=comma/can-log-comma-2026-11-30-173000/can-log-comma-2026-11-30-173000.log.zst&t=$(cat /sdcard/Download/CANLens/api-token-write.txt)"
curl -s "http://[::1]:62403/rename?key=0:3F5:F1&name=VCFRONT_driverOut&t=$(cat /sdcard/Download/CANLens/api-token-write.txt)"
curl -s "http://[::1]:62403/layout?key=0:118:DI_vehicleSpeed&length=12&order=motorola&factor=0.1&t=$(cat /sdcard/Download/CANLens/api-token-write.txt)"
curl -s "http://[::1]:62403/signals?key=0:118:DI_vehicleSpeed&t=$(cat /sdcard/Download/CANLens/api-token.txt)"
```

`/list` returns log files under `Download/CANLens` (not `dbc/`). `/open?path=` opens one file, or every log under a folder; `paths=a,b` opens several. Paths stay under `Download/CANLens` (`..` is refused). CANLens's own recordings are always visible through MediaStore. Logs Termux (or another app) copied there need **All files access** for CANLens (Android Settings › Apps › CANLens), or open them once in the app so a session holds their URI. `/open` waits until the load finishes (use a long `--max-time` for big rlogs).

`/layout?key=bus:id:signal` changes that signal in the DBC the app has loaded (the same files a rename writes, with a history backup). Give any of `start` (DBC start bit), `length` or `size` (bits), `order` (`intel` for little-endian or `motorola` for big-endian; `endian` and `byteOrder` are the same), `signed` (`1` or `0`), `factor` and `offset`. Omitted ones stay. A layout that is not a real signal, or that does not fit the message, comes back as `{"error":"..."}` and changes nothing. `/signals` includes `start`, `length`, `order`, `signed`, `factor` and `offset`; `key=` reads one signal so the write can be checked.

Any app allowed to read all of Downloads can read those token files too, so leave changes off unless you use them. *Make new tokens* in Settings locks out whoever had the old ones. The tokens and the API keys (Anthropic and xAI, kept encrypted with a key in the Android Keystore) are left out of backups and of transfers to a new phone.

## Building

`./gradlew assembleDebug` (JDK 17); debug builds are signed with the key in `app/debug.keystore`, so they install over each other. Every push builds the release APK in GitHub Actions, signed with the release key from the repository's secrets (`RELEASE_KEYSTORE_B64`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`). A release build without that key fails, as the debug key is public: `-PallowDebugSignedRelease=true` asks for one signed with the debug key anyway (CI does that for a fork, which has no secrets).

The code is in two modules. `core/` is plain Kotlin with no Android in it: the frame store, DBC, log formats, the filter and the analysis, covered by `./gradlew :core:test`. `app/` is the Android app: `AppModel` loads data and ties together the parts that keep their own state (`DbcState`, `TraceState`, `PlotState`, `LiveState`, `SignalState`, `SessionState`, `TxState`), and there is one file per screen.

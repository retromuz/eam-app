# E46 Nav (Android)

Sends Google Maps' turn-by-turn directions from an Android phone to the E46 Ashtray
Monitor's NAV page over Bluetooth LE, updates the dashboard's firmware and reads the car's
fault memory through it. The dashboard firmware is in the sibling repository
**[eam-firmware](https://github.com/retromuz/eam-firmware)**; the protocol between the two is
[`docs/nav_ble_protocol.md`](docs/nav_ble_protocol.md) (keep both copies identical).
The hardware itself is sold by CNEST: [cnest.io](https://cnest.io).

```
Google Maps (navigating)
   | ongoing navigation notification
   v
NavNotificationListener -> MapsNotificationParser   distance, instruction, trip, arrow
   |
   v
NavRepository  ->  LinkService (foreground) -> BleLink   GATT writes
                                                  |
                                                  v
                                       dashboard NAV page (ESP32-P4 via the C6)
```

On Android 16 and later, Google Maps' notification also carries the route bar (the trip
with traffic colours and how far along it you are); the app sends that too and the
dashboard draws it under the trip summary. Older Android versions don't have it.

Google offers no API for Maps' directions, so the app reads its navigation notification,
like other dashboard and smartwatch projects do. That is best-effort: if a Maps update
changes the notification, the parser (`MapsNotificationParser.kt`) needs adjusting
(`make logcat` shows what it reads).

## Build and install

With Android Studio installed (it brings the JDK and the Android SDK the build uses):

```
make licenses   # once: accept the Android SDK licences
make build      # debug APK: app/build/outputs/apk/debug/app-debug.apk
make run        # install on the phone (USB debugging on) and open the app
make test       # protocol unit tests (NavProtocolTest)
make diag-tables # copy in the fault-code tables, if you have them (see "Fault names")
make logcat     # the app's log from the phone
make doctor     # what JDK / SDK / Gradle / adb it found
make            # all targets (also make help)
```

The first build creates `./gradlew` (with an installed `gradle`, or by downloading
Gradle 8.11.1 once); commit `gradlew`, `gradlew.bat` and
`gradle/wrapper/gradle-wrapper.jar` afterwards. The Makefile looks for the JDK in Android
Studio first, then `JAVA_HOME`, and for the SDK in `ANDROID_HOME` / `~/Library/Android/sdk`
/ `~/Android/Sdk`; set `JDK=...` or `ANDROID_SDK=...` to point elsewhere. With several
phones connected, pass `DEVICE=<serial>` (from `make devices`).

Opening the folder in Android Studio and running the `app` configuration works too.

Minimum Android 8.0 (API 26). No libraries besides the Android platform and Kotlin.

## Versions and releases (Google Play)

The version is in `version.properties`: `VERSION_NAME` (what users see, e.g. 1.2.0) and
`VERSION_CODE` (a number Google Play uses to order builds; every upload needs a higher one).

```
make version        # current version
make keystore       # once: the upload key (upload-keystore.jks + keystore.properties)
make release        # signed release/E46Nav-<version>-<code>.aab (for Play) and .apk
make install-release # put the signed APK on the phone (replaces the debug build)
make bump           # after a release: 1.0.0 -> 1.0.1, code +1 (also bump-minor, bump-major)
```

- `make release` refuses to build a version that is already in `release/`, so the next
  upload can't reuse a version code by mistake.
- Back up `upload-keystore.jks` and `keystore.properties` (both git-ignored). Google Play
  signs the app for users with its own key (Play App Signing); the upload key only
  proves uploads are yours, and Play support can reset it if lost.
- The release build targets API 36 (Google Play's requirement for new apps and updates).
- The debug build shows "-debug" after the version; debug and release builds are signed
  with different keys, so switching between them on a phone means uninstalling first
  (`make install-release` does that).

## Set up on the phone

1. Open **E46 Nav**.
2. **Notification access** -> turn on *E46 Nav*. On Android 13+ a sideloaded app may show
   "Restricted setting": open App info for E46 Nav, tap the three-dot menu, choose **Allow
   restricted settings**, then try again.
3. **Allow Bluetooth** (and notifications, for the link's status notification).
4. The link to the dashboard starts by itself once Bluetooth is allowed. The first time,
   the app scans for the dashboard (`E46 Ashtray`, powered) and remembers it; after that
   it reconnects by itself whenever the dashboard comes on.
5. **Pair** (once): on the dashboard, long-press the button and choose **Phone > Pair
   phone**. The phone shows Android's pairing dialog (or tap **Pair** in the app); type in
   the 6-digit passkey the dashboard shows. The dashboard says PAIRED, and from then on
   the phone connects securely without asking. The dashboard only accepts directions from
   paired phones (up to 3).
   **Forget & find again** unpairs the phone and scans again, e.g. after **Forget phones**
   on the dashboard or for a different board.
6. **Fault memory** reads and clears the car's fault memory over the dashboard's K-Line,
   like INPA (dashboard firmware with `diag=1`): **Scan the car**, tap a control unit,
   then **Clear faults** if wanted (ignition on, engine off).

### Fault names

The fault names and conditions come from tables made from BMW's INPA/EDIABAS control-unit
files. Those are BMW's, so the tables are not in this repository: the Play Store build has
them, and `make diag-tables` copies them into `app/src/main/assets/diag/` (git-ignored)
from `DIAG_SRC` when you have them. Without them the app works the same, but shows each
fault as its code (e.g. `0x2A`) with the raw bytes, instead of its name.

The link always runs: it starts when the app opens, at boot, after an app update and
whenever Google Maps' notification listener is bound or posts an update, and Android
restarts it if it is killed. Android 12+ sometimes refuses to start a foreground service
from the background; opening the app starts it.

## Updating the dashboard's firmware

**Dashboard firmware** shows the version the connected dashboard runs and the latest on
cnest.io (checked when the app opens, or with **Check for update**). With a newer one and
the dashboard connected, **Update dashboard** downloads it from cnest.io and sends it over
Bluetooth: only the signed header and the image for this dashboard (its board and
display), about 2 MB, which takes a few minutes. The dashboard keeps showing its pages with a progress ring in the top bar,
checks the signature and the image itself, and restarts into the new version; if anything
fails (or **Cancel update**), it keeps the firmware it has. Park and keep the ignition on
meanwhile.

A dashboard running a custom build (firmware someone built themselves, `build=custom` in
INFO) shows "custom firmware" and isn't offered updates; `make restore` in eam-firmware,
or the microSD card, puts CNEST's firmware back.

Dashboards on firmware older than 2.0.6 can't take updates over Bluetooth: install the
latest once from the microSD card (cnest.io/firmware). The protocol is in
docs/nav_ble_protocol.md, "Firmware update".

Battery: the link idles between updates (one small write every few seconds while
navigating). Exclude the app from battery optimisation if the phone's maker kills
background apps aggressively.

## Files

| File | What |
|---|---|
| `NavProtocol.kt` | GATT UUIDs, message encoding, ASCII clean-up (unit-tested) |
| `MapsNotificationParser.kt` | Google Maps notification -> distance / instruction / trip / arrow |
| `IconConverter.kt` | arrow picture -> 96x96 4-bit alpha mask; preview; test arrow |
| `NavNotificationListener.kt` | notification listener service |
| `NavRepository.kt` | shared state between listener, link and screen |
| `BleLink.kt` | scan, connect, MTU, write queue, reconnect, keep-alive, firmware transfer |
| `FirmwarePackage.kt` | .eamfw parsing, firmware-update messages (unit-tested) |
| `FirmwareDownloader.kt` | latest.json and the release file from cnest.io |
| `FirmwareRepository.kt` | dashboard / latest firmware and update progress, for the screen |
| `LinkService.kt` | foreground service holding the link |
| `MainActivity.kt` | setup, status, firmware updates |
| `DiagActivity.kt`, `DiagClient.kt`, `DiagProtocol.kt` | fault memory over the K-Line |
| `DiagTables.kt` | loads a control unit's fault names from assets/diag (see "Fault names"), if present |
| `BootReceiver.kt` | starts the link at boot |

## Credits

The idea of reading Maps' custom notification layout by resource name (`nav_title`,
`nav_description`, `nav_time`, `nav_notification_icon`) comes from
[3v1n0/GMapsParser](https://github.com/3v1n0/GMapsParser); this app has its own
implementation.

## Licence

MIT (see [LICENSE](LICENSE)). The name CNEST and the E46 Ashtray Monitor hardware design are not covered.

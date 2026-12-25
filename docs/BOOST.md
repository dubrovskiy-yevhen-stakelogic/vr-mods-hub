# CPU/GPU levels and local debugging in VR Mods Hub

The Hub changes the CPU/GPU levels through an authorized **ADB shell on the Quest itself**. A normal APK install does not grant these rights. Version checks and APK updates work without this access.

| Profile | CPU | GPU |
| --- | --- | --- |
| Balanced | 4 | 3 |
| Performance | 5 | 5 |
| RDR, on the game's request | Original / 8 | 6 / 7 |
| GTA IV, by power source and temperature | Original / 5 / 8 | 6 / 7 |
| Restore | Value before the Hub | Value before the Hub |

Balanced and Performance are available on Quest 2, Pro, 3 and 3S; the RDR and GTA IV modes on Quest 3/3S. When the Android thermal status is MODERATE or higher, a new profile is not applied, and the game helper temporarily restores the original values. Higher levels increase heat and battery drain. The values are system settings, **not measured clock speeds or an FPS guarantee**. [Meta documentation on CPU/GPU levels](https://developers.meta.com/vr/documentation/unity/os-cpu-gpu-levels/).

## Setup without a PC

The Hub implements Android Wireless debugging: SPAKE2 pairing with a six-digit code, TLS 1.3 and local port discovery over mDNS. The pairing code is never stored or logged. The RSA key lives in the app's private directory; clearing the Hub's data requires pairing again.

1. Enable developer mode on the Quest and open the Android developer settings from the Hub.
2. **If the firmware shows Wireless debugging**, turn it on and choose Pair device with pairing code.
3. Without closing the system dialog, enter its code and **pairing port** in the Hub.
4. After pairing, connect to the separate **connection port** shown on the main Wireless debugging screen. The ports differ. Local mDNS discovery is available.
5. After a network change or a restart the port may change. The Hub tries the saved port, then mDNS; manual entry remains available.

This is **not a guaranteed Horizon OS workaround**. On Quest 3 / Android 14 the standard Wireless debugging intent is missing. An exported developer activity exists and is enabled, but that does not prove the required toggle is available. The Hub never turns it on by itself. If Meta hides the page, the first setup needs an external ADB client.

The difference between the TLS port, the pairing port and the legacy 5555: [AOSP ADB Wi-Fi architecture](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/docs/dev/adb_wifi.md). The Hub opens only loopback sockets to 127.0.0.1; services of other devices are ignored. Pairing verifies the shared secret through SPAKE2 and the TLS exporter, and adbd verifies the Hub's stored RSA key.

## An Android phone instead of a PC

If Wireless debugging is unavailable, an Android phone with USB Host/OTG and a data cable can be used:

1. Connect the Quest to an ADB client on the phone, for example Bugjaeger. Allow USB access on the phone and USB debugging in the headset.
2. Use **Commands → Connect through WiFi**. This is an ADB client action equivalent to `adb tcpip 5555`, not an Android shell command. [Bugjaeger developer guide](https://sisik.eu/blog/android/bugjaeger/connect-wifi).
3. Connect from the Hub and allow **its own key**: allowing the phone does not allow the Hub.
4. The phone can be disconnected after setup. After a Quest restart, network ADB may need to be enabled again.

A PC can run `adb tcpip 5555`; `adb usb` returns to USB mode. The Hub never runs these commands automatically. Specific phone, cable and firmware combinations are not tested. [Android USB Host](https://developer.android.com/develop/connectivity/usb), [ADB guide](https://developer.android.com/tools/adb).

On the first legacy connection the Hub waits up to 120 seconds for the usual key confirmation in the headset; if it times out, press connect again after allowing the key. The TLS connection keeps its own 30-second limit.

## Game profiles and RDR

Before a game starts, the Hub starts its own shell helper, which waits up to 45 seconds for the game process. A normal game profile stays active while Android lists the game among the resumed activities and the headset is Awake. On pause, sleep and exit the previous values are restored. After 10 minutes of pause the helper exits. If the activity or the power state cannot be determined, the profile stays paused.

The helper does not need the Hub window to stay open; it does not start automatically after the headset boots. A global manual profile stays until it is restored or the headset reboots. A game profile returns to the original state, including a global profile that was on before.

The RDR mode reads `/sdcard/Android/data/<package>/files/rdrvr/boost.req` of the selected Rockstar/Netflix package: 0 = no request, 6 = GPU 6, 7 = CPU 8 / GPU 7. The `debug.rdrvr.boostd` heartbeat is supported; the game itself clears the request when it loses XR focus. Actual performance and heat depend on the game.

The GTA IV mode acts only while the game process `io.github.gta4.quest:game` runs, so choosing the disc and unpacking it stay on the normal levels. On a charger it uses GPU 7 / CPU 5, on battery GPU 7 / CPU 8. It steps down at 88 °C and returns to the original levels at 90 °C. The optional file `/sdcard/Android/data/io.github.gta4.quest/files/boost.txt` fixes the request: `0`, `6` or `7`.

While the old `/data/local/tmp/rdrvr_boost.sh` is running, no parallel profile is started. An explicit migration checks the PID and command line of the known helper and calls its own `stop`. The old file is not deleted; after that, choose a profile and start the game separately.

## Restore

The global journal lives in the app's private settings. The game helper uses `/data/local/tmp/vrmods-hub/` with mode 700 and writes its journal **before** changing any property. On a partial failure it rolls back. If ADB is lost or the Hub is closed, the journal stays for the next connection. It is bound to the boot ID and is never applied after the next boot.

A restore changes only values that still match what the Hub wrote. Settings written by another tool are kept. Equal numbers do not tell which tool wrote last, so running several boosters at once is not supported.

The Hub uses `debug.oculus.cpuLevel`, `debug.oculus.gpuLevel` and the RDR heartbeat. Clock speeds are never written directly, and thermal protection is never turned off. [Meta system properties](https://developers.meta.com/vr/documentation/native/android/ts-systemproperties/).

## Tests

Host tests: `powershell -File tests/run-boost-tests.ps1`. If port 5555 is busy, the test stops before connecting to a foreign process. Native build: `powershell -File tools/build-adb-native.ps1`. [Dependencies and licenses](../third_party/adb/NOTICE.md).

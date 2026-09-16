# HRBroadcaster

A Bluetooth Low Energy (BLE) heart-rate broadcaster for Samsung Galaxy Watch 4/7.

The app reads heart rate (BPM) and R-R intervals (IBI) from the watch's optical heart-rate sensor via the Samsung Health Sensor SDK, then re-broadcasts that data over BLE as a standard **Heart Rate Service (0x180D)** GATT peripheral. Any BLE heart-rate client — fitness apps, bike computers, etc. — can receive the watch's heart rate and RR intervals as if it were a chest-strap monitor.

## Features

- Continuous heart rate and inter-beat interval capture via Samsung Health Sensor SDK
- BLE GATT peripheral advertising the standard Heart Rate Service (0x180D)
- Spec-compliant Heart Rate Measurement characteristic (0x2A37) encoding (BPM + RR intervals in 1/1024-second units)
- Read and notify support with CCCD (Client Characteristic Configuration Descriptor)
- Multi-client BLE subscription tracking
- Foreground service with wake lock for sustained broadcasting
- Single-screen UI showing live BPM, RR intervals, and connected client count

## Prerequisites

- **Hardware:** Samsung Galaxy Watch 4 or newer
- **Software:** Samsung Health Sensor Service must be installed on the watch
- **Developer Mode:** "Health Sensor Service Developer Mode" must be enabled, or the app must be registered for the appropriate partner scope. Without this, the SDK will throw `SDK_POLICY_ERROR`.
- **Android SDK:** compileSdk 35, minSdk 30, targetSdk 35
- **JDK:** 1.8 (Kotlin/JVM target)

## Building

The project uses Gradle with Kotlin DSL. The Gradle wrapper (`gradlew`) is included.

### Obtaining the Samsung Health Sensor SDK

The app depends on Samsung's proprietary `samsung-health-sensor-api` AAR, which is **not** distributed with this repo. You must obtain it yourself and place it in `app/libs/` before building.

1. Go to the [Samsung Health Sensor SDK](https://developer.samsung.com/health/sensor) page on Samsung Developer.
2. Download the latest `samsung-health-sensor-api.aar`. Downloading requires accepting the *Samsung Health Partner Service & SDK License Agreement*.
3. Place the file at `app/libs/samsung-health-sensor-api-<version>.aar` (e.g. `samsung-health-sensor-api-1.4.1.aar`).

The file is intentionally git-ignored (proprietary, not redistributable). The build picks up any `*.aar` in `app/libs/`.

### Debug build

```sh
./gradlew assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk`

### Release build

Release builds require signing credentials. Pass them via Gradle properties or command-line flags:

```sh
./gradlew assembleRelease \
  -Phrb.storePassword=<password> \
  -Phrb.keyPassword=<password>
```

Or set them in `~/.gradle/gradle.properties`:

```properties
hrb.storePassword=<password>
hrb.keyAlias=hrbroadcaster
hrb.keyPassword=<password>
```

Output: `app/build/outputs/apk/release/app-release.apk`

## Installing

Sideload the APK to the watch over ADB:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

For release builds, use the release APK path instead.

Make sure the watch is connected via ADB (wireless or USB).

## Permissions

The app requests the following runtime permissions:

| Permission | Purpose |
|---|---|
| `BODY_SENSORS` | Access the heart-rate sensor |
| `BLUETOOTH_ADVERTISE` | Advertise as a BLE GATT peripheral |
| `BLUETOOTH_CONNECT` | Handle BLE connections |
| `BLUETOOTH_SCAN` | Scan for BLE (if needed) |
| `POST_NOTIFICATIONS` | Show the foreground service notification |

Additional manifest permissions: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_HEALTH`, `WAKE_LOCK`, `READ_ADDITIONAL_HEALTH_DATA`.

## Project Structure

```
app/
  src/main/java/com/hrbroadcaster/
    MainActivity.kt              — UI, permissions, start/stop toggle
    HrBroadcastService.kt        — Foreground service: sensor + BLE GATT server
    HeartRateSample.kt           — Data model and HRM byte encoder
  src/main/res/layout/
    activity_main.xml            — Single-activity layout
  libs/
    samsung-health-sensor-api-1.4.1.aar  — Samsung Health Sensor SDK (download; see Building)
```

## How It Works

1. **MainActivity** starts `HrBroadcastService` as a foreground service.
2. The service connects to the Samsung Health Sensor SDK and begins tracking `HEART_RATE_CONTINUOUS`.
3. A BLE GATT server is created with the Heart Rate Service (0x180D) and Heart Rate Measurement characteristic (0x2A37).
4. The app begins advertising the GATT service, making itself discoverable to BLE heart-rate clients.
5. Each sensor sample is encoded into the standard Bluetooth Heart Rate Measurement format and sent to all subscribed BLE clients via notification.
6. BPM and RR interval data are also broadcast to the UI for live display.

## License

No license specified.

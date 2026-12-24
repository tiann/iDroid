# iDroid PhoneKit Phase 2 — Android Default Dialer & CallKit Integration

This package completes the Android default dialer integration and CallKit compatibility for cellular calls, while keeping WhatsApp VoIP separate.

## What's Fixed

| Component | Phase 1 Status | Phase 2 Fix |
|-----------|----------------|-------------|
| Android default dialer | `isDefaultDialer: false` | Manifest intent filters + `RoleManager` request |
| InCallService registration | Not in manifest | Proper `<service>` with `BIND_INCALL_SERVICE` |
| ConnectionService | Missing | Added for full Telecom integration |
| Bridge service | Not registered | Foreground service with `FOREGROUND_SERVICE_PHONE_CALL` |
| SIM/SMS receivers | Missing | `SimStateReceiver`, `SmsReceiver` |
| CallKit outgoing calls | Not handled | `CXStartCallAction` → bridge → Android Telecom |
| CallKit audio routing | Missing | `CXSetAudioRouteCallAction` → bridge |
| WhatsApp VoIP separation | Not addressed | Separate `CXProvider` factory method |
| Kernel character device | C++20 patch untested | `idroid_cellular.c` with proper locking |

## Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│ iOS (Native Phone App)                                          │
│  ┌──────────────────┐    ┌──────────────────┐                  │
│  │ CallKitManager   │◄───│ BridgeClient     │                  │
│  │ (CXProvider)     │    │ (NWConnection)   │                  │
│  └────────┬─────────┘    └────────┬─────────┘                  │
│           │                       │                             │
│           ▼                       ▼                             │
│  ┌──────────────────────────────────────────┐                  │
│  │ idroid-cellular daemon (TCP 27055)       │                  │
│  │ /dev/idroid-cellular ◄──────► cellular.sock              │
│  └──────────────────────────────────────────┘                  │
└─────────────────────────────────────────────────────────────────┘
                              │
                    Kernel character device
                              │
┌─────────────────────────────────────────────────────────────────┐
│ Android                                                         │
│  ┌──────────────────┐    ┌──────────────────┐                  │
│  │ CellularBridge   │◄───│ CellularInCallSv │                  │
│  │ (Foreground Svc) │    │ (InCallService)  │                  │
│  └────────┬─────────┘    └────────┬─────────┘                  │
│           │                       │                             │
│           ▼                       ▼                             │
│  ┌──────────────────────────────────────────┐                  │
│  │ Android Telecom / TelephonyManager       │                  │
│  │ Redmi SIM (Slot 1/2)                     │                  │
│  └──────────────────────────────────────────┘                  │
└─────────────────────────────────────────────────────────────────┘
```

## Files

| File | Purpose |
|------|---------|
| `AndroidManifest.xml` | Complete manifest with all services, receivers, permissions |
| `CellularBridge.java` | Foreground service, SIM monitoring, socket bridge, default dialer role request |
| `CellularInCallService.java` | InCallService implementation with full call control |
| `CellularConnectionService.java` | ConnectionService for Telecom framework |
| `SmsReceiver.java` | BroadcastReceiver for incoming SMS |
| `SimStateReceiver.java` | BroadcastReceiver for SIM state changes |
| `IdroidApplication.java` | Application class starting bridge service |
| `MainActivity.java` | Handles `tel:` intents, default dialer role callback |
| `BridgeClient.swift` | iOS Swift client with call state tracking |
| `CallKitManager.swift` | Full CallKit integration (incoming + outgoing + audio) |
| `idroid-cellular.m` | iOS daemon bridging TCP ↔ kernel device |
| `idroid_cellular.c` | Kernel character device driver (`/dev/idroid-cellular`) |
| `build_kernel_module.sh` | Build script for kernel module |
| `Check2.cmd` | Phase 2 verification script |

## Build & Deploy

### 1. Kernel Module (run on Linux/build machine)

```bash
# Set your Android kernel source path
./build_kernel_module.sh ~/android/kernel/xiaomi/sm8450

# Copy to device
adb push idroid_cellular.ko /data/local/tmp/
adb shell "su -c 'insmod /data/local/tmp/idroid_cellular.ko'"
adb shell "ls -la /dev/idroid-cellular"
```

### 2. Android APK

Update your `dev.idroid.panel` module with the new Java sources and `AndroidManifest.xml`, then build:

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 3. iOS Components

Copy `BridgeClient.swift`, `CallKitManager.swift`, `idroid-cellular.m` to your iDroid iOS project.
Build `idroid-cellular` daemon and install to `/usr/local/bin/` or equivalent.

### 4. Grant Permissions

On device:
```
Settings > Apps > iDroid Panel > Permissions > Allow all
Settings > Apps > Default apps > Phone app > iDroid Panel
Settings > Apps > Special app access > Display over other apps > iDroid Panel > Allow
```

### 5. Run Verification

```cmd
Check2.cmd
```

## Call Flow

### Incoming Cellular Call (Android → iOS)
1. Android `TelephonyManager` detects incoming call
2. `InCallService.onCallAdded()` → `CellularBridge.notifyCallState("ringing")`
3. Bridge sends JSON via `cellular.sock` → kernel device → `idroid-cellular` daemon
4. Daemon forwards to `BridgeClient` (TCP 27055)
5. `CallKitManager.handleCallUpdate()` → `provider.reportNewIncomingCall()`
6. iOS shows native CallKit UI
7. User taps Answer → `CXAnswerCallAction` → `bridge.sendCallAction("answer")`
8. Bridge → Android `TelecomManager.acceptRingingCall()` → call active

### Outgoing Cellular Call (iOS → Android)
1. User dials in native iOS Phone app
2. `CXStartCallAction` → `CallKitManager.provider(_:perform:)`
3. `bridge.dial(number)` → JSON `call_dial` via TCP → kernel device → Android socket
4. `CellularBridge.handleGuestCommand()` → `TelecomManager.placeCall()`
5. Android Telecom → `InCallService.onCallAdded()` → state updates back to iOS
6. `CallKitManager` reports `connecting` → `connected` → native UI shows active call

### WhatsApp VoIP Call (Separate Path)
1. WhatsApp receives VoIP push
2. WhatsApp uses its own `CXProvider` (created via `CallKitManager.createWhatsAppProvider()`)
3. No bridge involvement — pure internet call
4. Does not consume cellular minutes

## Testing Checklist

- [ ] Kernel module loads: `/dev/idroid-cellular` exists
- [ ] Bridge service runs: `dumpsys activity services` shows `CellularBridge`
- [ ] InCallService registered: `dumpsys telecom` shows `CellularInCallService`
- [ ] Default dialer role held: `cmd role query-role` shows `dev.idroid.panel`
- [ ] Socket connects: `cellular.sock` created, daemon logs show connection
- [ ] Incoming call: iOS Phone app shows CallKit UI, can answer/reject
- [ ] Outgoing call: iOS Phone app dials, Android connects, audio works
- [ ] Mute/Speaker: Controls work from both iOS and Android
- [ ] SMS: Receive SMS → iOS notification banner
- [ ] SIM status: Carrier, signal bars, 5G/LTE shown in iOS status bar
- [ ] WhatsApp: VoIP calls work independently, no cellular bridge involvement

## Troubleshooting

| Issue | Check |
|-------|-------|
| `/dev/idroid-cellular` missing | `insmod idroid_cellular.ko`, check `dmesg` |
| Bridge service not starting | `logcat -s CellularBridge`, check permissions |
| InCallService not receiving calls | Manifest `BIND_INCALL_SERVICE`, `dumpsys telecom` |
| Default dialer not granted | `Settings > Apps > Default apps > Phone app` |
| CallKit UI not showing | `CallKitManager` delegate, `provider.reportNewIncomingCall` error |
| No audio | `AVAudioSession` category `.playAndRecord`, Bluetooth permissions |
| WhatsApp calls broken | Separate `CXProvider`, check WhatsApp CallKit integration |

## License

GPL-3.0-or-later — see source headers.
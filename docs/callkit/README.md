# CallKit bridge target

Primary validation devices

- Redmi Note 13 5G, 6 GB / 128 GB (Android 15, HyperOS 3.0.5.0)
- OnePlus Nord CE5 (`CPH2717` / `OP613BL1`, MediaTek `MT6897`, ~7.3 GiB RAM, Android 16 SDK 36, `CPH2717_16.0.5.1301(EX01)`)
- iOS guest 27.2.1 (`24B156`)
- Base revision `648bf35b`

The beta already has a read-only SIM-status transport. It uses `kernel/cellular.*`, `app/.../CellularLink.java` and `guest/cellular/idroid-cellular.m`. This transport must remain intact. Calling will use a separate authenticated command channel so SIM-status records cannot initiate calls.

The first functional milestone is native Phone outgoing call control with Android Telecom state returned to the iOS UI. WhatsApp and other VoIP providers remain separate and must never be converted to carrier calls.

Current source work is intentionally split into Android bridge, host link, guest adapter and CallKit client layers.

The first guest adapter is now `guest/callservices/idroid-callservices.m`. It registers the
CallKit and `callservicesd` Mach-service names observed in the iOS 27.2.1 (`24B156`)
`com.apple.telephonyutilities.callservicesd.plist`, writes flushed plain-text records of each
accepted peer and XPC request to `/private/var/logs/idroid-callservices.log` (capped at 512
messages, 4096 bytes each), and replies with an explicit `unsupported-private-protocol`
result. This is deliberate because the private reply schema has to be decoded from the target
build before any action can be forwarded to Android Telecom. `tools/fwprep/launchd.go` installs
the listener job (with `StandardOutPath`/`StandardErrorPath` beside it) when the binary is
present, and `scripts/build-apk.sh` packages it under `assets/daemons`.

Initial OnePlus Nord CE5 (`24B156`) audit findings from dialing `5550100`:

- `MobilePhone` failed lookup for `com.apple.telephonyutilities.callservicesdaemon.callcapabilities` (`err 3: No such process`), which was missing from the initial 7-service list; `com.apple.telephonyutilities.callservicesdaemon.callcontroller` is absent from `24B156`'s `callservicesd.plist` and has been replaced with the real service names (`callcapabilities`, `callhistorycontroller`, `callhistorymanager`, `conversationmanager`, `conversationprovidermanager`, and `com.apple.conversation.dialing`).
- Capturing `/private/var/logs/idroid-callservices.log` on the device recorded 43 `NSXPC` (`bplist17`) requests:
  - `com.apple.telephonyutilities.callservicesdaemon.callprovidermanager`: 9× `has_reply=1` (`root` 67 B, prefix `prov…`, `replysig = v32@?0@"NSDictionary"8@"NSDictionary"16@"NSDictionary"24`).
  - `com.apple.telephonyutilities.callservicesdaemon.callstatecontroller`: 14× one-way `setC…` (337 B), 12× `fetc…` (71 B, `v24@?0@"NSXPCListenerEndpoint"8@"NSError"16`), 1× one-way `regi…` (120 B, `ool: [<endpoint>]`), 1× `loca…` (75 B, `v16@?0@"NSDictionary"8`), 1× `requ…` (65 B, `v16@?0@"NSArray"8`), 2× `cont…` (322 B, `v12@?0B8`), and 3× one-way `shou…` (74 B).
- `xpc_copy_description` truncated the `bplist17` `root` payloads to ~24 bytes, so `idroid-callservices.m` now also dumps the full `root` payload (up to 4096 bytes) as `root_hex`.
- `MobilePhone` also attempted `com.apple.commcenter.coretelephony.xpc` (`NSCocoaErrorDomain Code=4101`), owned by `com.apple.CommCenter`, which remains disabled by `fwprep` and is intentionally not claimed by `idroid-callservices`.

This milestone is a protocol-audit build. It does not yet place a carrier call or report an
action as fulfilled. The next implementation step is to capture the full `root_hex` `bplist17`
payloads on the OnePlus Nord CE5 after dialing `5550100`, decode every exact selector and
argument type, and then build an `NSXPCListener` server linked to an authenticated Android
Telecom call channel.

Official beta asset: https://github.com/tiann/iDroid/releases/download/beta/iDroid-beta.apk

If a Mac is unavailable, `.github/workflows/build-callservices.yml` can build the daemon on a
GitHub macOS runner. Push this branch to a fork, run the workflow manually, and download the
`idroid-callservices-arm64e` artifact into `build/guest-callservices/` before running the Linux
APK build.

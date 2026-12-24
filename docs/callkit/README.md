# CallKit bridge target

Primary validation device

- Redmi Note 13 5G, 6 GB / 128 GB
- Android 15, HyperOS 3.0.5.0
- iOS guest 27.2.1
- Base revision `648bf35b`

The beta already has a read-only SIM-status transport. It uses `kernel/cellular.*`, `app/.../CellularLink.java` and `guest/cellular/idroid-cellular.m`. This transport must remain intact. Calling will use a separate authenticated command channel so SIM-status records cannot initiate calls.

The first functional milestone is native Phone outgoing call control with Android Telecom state returned to the iOS UI. WhatsApp and other VoIP providers remain separate and must never be converted to carrier calls.

Current source work is intentionally split into Android bridge, host link, guest adapter and CallKit client layers.

The first guest adapter is now `guest/callservices/idroid-callservices.m`. It registers the
CallKit Mach-service names observed in the Redmi iOS 27.2.1 trace and records each XPC request.
Its reply is an explicit `unsupported-private-protocol` result. This is deliberate because the
private reply schema has to be decoded from the target build before any action can be forwarded
to Android Telecom. `tools/fwprep/launchd.go` installs the listener job when the binary is
present, and `scripts/build-apk.sh` packages it under `assets/daemons`.

This milestone is a protocol-audit build. It does not yet place a carrier call or report an
action as fulfilled. The next implementation step is to build this daemon with Apple's iOS SDK,
capture its request descriptions on the Redmi, then add a validated Android call channel.

Official beta asset: https://github.com/tiann/iDroid/releases/download/beta/iDroid-beta.apk

If a Mac is unavailable, `.github/workflows/build-callservices.yml` can build the daemon on a
GitHub macOS runner. Push this branch to a fork, run the workflow manually, and download the
`idroid-callservices-arm64e` artifact into `build/guest-callservices/` before running the Linux
APK build.

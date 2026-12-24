# Phase 2 bridge audit

The recovered `iDroid-PhoneKit-Phase2` package is retained under `experimental/callbridge` for reference only.

## Excluded design

The package's `build_kernel_module.sh` and README require a Linux kernel module, `/dev/idroid-cellular`, `insmod`, and root access. That conflicts with iDroid's ordinary-app architecture and is not suitable for the Redmi Note 13 5G target. It must not be installed.

The package also starts a separate TCP relay at port 27055. It has no authenticated peer protocol and must not be exposed as a call-control endpoint until the peer is bound to the iDroid app's private directory and the guest identity is checked.

## Reuseable code

The Android Telecom state mapping and the CallKit action mapping are useful reference code. They will be rewritten around an iDroid host-link call channel.

## Required architecture

1. Android app creates a private call socket beside the existing panel/battery sockets.
2. `ikernel` serves that socket and validates a fixed binary protocol.
3. A guest daemon uses a private iDroid call device or Mach service implemented by `ikernel`, without a Linux kernel module.
4. Android commands are accepted only from the active guest session and carry a call identifier plus monotonic sequence.
5. SIM-status `IDCL` records remain read-only and separate from call control.

No call-control code is enabled in the normal APK by this audit.

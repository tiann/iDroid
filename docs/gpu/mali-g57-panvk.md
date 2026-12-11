# Mali-G57 through Mesa PanVK

This fork can bundle a PanVK Android HAL alongside iDroid's existing GPU host. It does not replace
OPPO's system Vulkan driver: `gpu-host` loads the alternate HAL inside its own process through
`libidroid_vulkan.so` and libadrenotools. The app first tries the system driver, then any bundled
Turnip/PanVK driver. The working driver is remembered for subsequent boots.

## Why PanVK

The stock Mali-G57 driver reported by the OPPO A79 5G does not meet iDroid's Vulkan floor. The
reported blockers include `VK_EXT_robustness2::nullDescriptor`, `shaderOutputLayer`, 1024-wide
compute limits, and timestamp support. iDroid's existing small floor already permits 512-thread
compute workgroups and omits `shaderOutputLayer`; the fork now attempts that mode on phones too.

PanVK's Android `mali_kbase` build lists Mali-G57 (Valhall v9 / Job Manager) support, exposes
`VK_EXT_robustness2` with null descriptors, and provides timestamp queries. Its maintainers list
G57 devices among their tested hardware. This makes it a better driver candidate than trying to
pretend the stock driver supports extensions it does not expose. It is still an experimental
community Vulkan driver, and another G57 device/vendor kernel combination is not guaranteed.

Project and release:

- <https://github.com/zenithblue-oss/panvk-kbase-android>
- <https://github.com/zenithblue-oss/panvk-kbase-android/releases>
- [PanVK v26.3.1 AdrenoTools package](https://github.com/zenithblue-oss/panvk-kbase-android/releases/download/panvk-kbase-v26.3.1/Mesa-PanVK-Android-v26.3.1-795ca7ff-adrenotools.zip)

The release page currently lists `Mesa-PanVK-Android-v26.3.1-795ca7ff-adrenotools.zip`
(SHA-256 `7e2e9987bbebefb06f52b2570e61e6208503d4d3a10a395b97aea9b6e1fad9e4`). Use the Android
**AdrenoTools** package for the release, not the glibc/emulator build. Extract
`libvulkan_panfrost.so` and the matching `NOTICE.txt` from that package. The release README names
this file as the Android driver library and documents AdrenoTools-compatible packages.

## Build

Run from the repository root after the normal GPU sources have been fetched. The path values may
be absolute paths:

```sh
# Only these sources are needed for PanVK; this skips the large Mesa/Turnip checkout.
scripts/gpu-sources.sh reims-vgpu metal2vulkan libadrenotools
scripts/build-gpu.sh lib bundle host

PANVK=/absolute/path/to/libvulkan_panfrost.so \
PANVK_NOTICES=/absolute/path/to/NOTICE.txt \
scripts/build-gpu.sh driver

scripts/build.sh
scripts/build-apk.sh
```

`PANVK` is copied to `build/gpu/driver/libvulkan_panfrost.so`. `PANVK_NOTICES` is included in the
APK's notices. When `PANVK` is set without `TURNIP`, the driver build does not waste time building
Mesa Turnip. The existing AdrenoTools shim is reused; it sets the driver library name to
`libvulkan_panfrost.so` before Vulkan is loaded.

## Runtime behavior

At startup iDroid tries, in order, the system HAL and the bundled alternate HALs. If none opens at
the normal floor, it retries each under `M2V_SMALL_FLOOR=1`. A successful small-floor run is
reported as `APPS`: iOS apps render through the GPU, while `backboardd` (the window compositor) is
left on the CPU. This is a fallback only; the full GPU path is always attempted first.

The PanVK startup diagnostic is enabled (`PANVK_DEBUG=startup`). Inspect
`files/gpu-host.log` or the setup probe log. A successful PanVK load should include a line from
`libidroid_vulkan` naming `libvulkan_panfrost.so`, followed by the host listening on its socket.
The runtime must then proceed far enough to create its Vulkan device; a socket/listen line alone
is not the final rendering test.

Before testing iDroid, use PanProbe from the same PanVK project to confirm the driver works on the
phone. Record its reported `driverInfo`, the `Run all` result, and any device/kernel diagnostics.
A G57 test on another device is encouraging evidence, not proof for this OPPO firmware's kbase and
gralloc behavior.

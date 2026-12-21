#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Builds the open-source LiveExec32 runtime (Apache-2.0 / 0BSD / MIT / LGPL-2.1)
# from work/src/liveexec32 (or IDROID_LIVEEXEC32_SRC) using Theos + iPhoneOS16.5.sdk
# and stages ONLY the open-source binaries into build/liveexec32/ for bundling in
# idroid.apk under assets/liveexec32/. Apple's iOS 10.3.3 restore ramdisk is NEVER
# downloaded, copied, or packaged here; the Android app fetches and extracts it on
# device when the user enables 32-bit app support.
# Compatible with macOS's bash 3.2.
set -eu
REPO="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${IDROID_LIVEEXEC32_SRC:-$REPO/work/src/liveexec32}"
OUT="$REPO/build/liveexec32"

if [ ! -d "$SRC/GuestMakefile" ]; then
    echo "build-liveexec32.sh: missing $SRC (run scripts/liveexec32-sources.sh)" >&2
    exit 1
fi
if [ -z "${THEOS:-}" ] || [ ! -d "$THEOS/sdks/iPhoneOS16.5.sdk" ]; then
    echo "build-liveexec32.sh: set THEOS with iPhoneOS16.5.sdk installed" >&2
    exit 1
fi
MAKE_BIN="$(command -v gmake || command -v make)"
if [ -z "$MAKE_BIN" ]; then
    echo "build-liveexec32.sh: missing gmake/make" >&2
    exit 1
fi

echo "build-liveexec32.sh: generating guest shims"
"$MAKE_BIN" -C "$SRC/GuestMakefile" generate-shims

echo "build-liveexec32.sh: building armv7s guest frameworks and libiconv"
"$MAKE_BIN" -C "$SRC/GuestMakefile"

echo "build-liveexec32.sh: building arm64 LiveExec32 launcher and host frameworks"
"$MAKE_BIN" -C "$SRC" all

APP_DIR="$SRC/.theos/obj/LiveExec32.app"
BUILD_ROOT="$SRC/GuestMakefile/.theos/obj/armv7s"
FRAMEWORK_INFO_ROOT="$SRC/GuestMakefile/FrameworkInfoPlists"

if [ ! -f "$APP_DIR/LiveExec32" ]; then
    echo "build-liveexec32.sh: missing built launcher at $APP_DIR/LiveExec32" >&2
    exit 1
fi

rm -rf "$OUT"
mkdir -p "$OUT/Frameworks" "$OUT/RootFS/System/Library/Frameworks" \
    "$OUT/RootFS/System/Library/PrivateFrameworks" \
    "$OUT/RootFS/usr/lib" "$OUT/RootFS/usr/local/OpenSourceLicenses"

install -m 0755 "$APP_DIR/LiveExec32" "$OUT/LiveExec32"
install -m 0644 "$APP_DIR/Info.plist" "$OUT/Info.plist"
cp -R "$APP_DIR/Frameworks/LiveExec32Shared.framework" "$OUT/Frameworks/"
cp -R "$APP_DIR/Frameworks/LC32HelpUI.framework" "$OUT/Frameworks/"

framework_names=""
for source_dir in \
    "$SRC"/GuestFrameworks/* \
    "$SRC"/GuestFrameworks/.generated/*; do
    [ -d "$source_dir" ] || continue
    fw="${source_dir##*/}"
    case " $framework_names " in
        *" $fw "*) continue ;;
    esac
    framework_names="$framework_names $fw"
done

for fw in $framework_names; do
    source_binary="$BUILD_ROOT/$fw.framework/$fw"
    case "$fw" in
        FileProvider)
            rel="System/Library/PrivateFrameworks/FileProvider.framework"
            bin_rel="$rel/$fw"
            ;;
        IOKit)
            rel="System/Library/Frameworks/IOKit.framework"
            bin_rel="$rel/Versions/A/$fw"
            ;;
        LC32)
            rel="System/Library/Frameworks/LC32.framework"
            bin_rel="$rel/$fw"
            ;;
        *)
            rel="System/Library/Frameworks/$fw.framework"
            bin_rel="$rel/$fw"
            ;;
    esac
    if [ "$fw" = "LC32" ]; then
        source_plist="$SRC/GuestFrameworks/LC32/Info.plist"
    else
        source_plist="$FRAMEWORK_INFO_ROOT/$fw.plist"
    fi
    if [ ! -f "$source_binary" ]; then
        echo "build-liveexec32.sh: missing built framework: $source_binary" >&2
        exit 1
    fi
    if [ ! -f "$source_plist" ]; then
        echo "build-liveexec32.sh: missing framework Info.plist: $source_plist" >&2
        exit 1
    fi
    if ! file "$source_binary" | grep -q 'arm_v7s'; then
        echo "build-liveexec32.sh: framework is not armv7s: $source_binary" >&2
        exit 1
    fi
    actual_id="$(otool -D "$source_binary" | tail -n 1)"
    expected_id="/$bin_rel"
    if [ "$actual_id" != "$expected_id" ]; then
        echo "build-liveexec32.sh: unexpected install name for $fw: $actual_id (expected $expected_id)" >&2
        exit 1
    fi
    mkdir -p "$OUT/RootFS/$(dirname "$bin_rel")" "$OUT/RootFS/$rel"
    install -m 0755 "$source_binary" "$OUT/RootFS/$bin_rel"
    install -m 0644 "$source_plist" "$OUT/RootFS/$rel/Info.plist"
done

# AVFoundation compatibility copy matching GuestMakefile/pack-ramdisk.sh.
avfaudio_compat="$OUT/RootFS/System/Library/Frameworks/AVFoundation.framework/Frameworks/AVFAudio.framework"
mkdir -p "$avfaudio_compat"
install -m 0755 "$BUILD_ROOT/AVFAudio.framework/AVFAudio" "$avfaudio_compat/AVFAudio"

# Guest libiconv (LGPL-2.1).
install -m 0755 "$BUILD_ROOT/libiconv.2.dylib" "$OUT/RootFS/usr/lib/libiconv.2.dylib"
install -m 0644 "$BUILD_ROOT/charset.alias" "$OUT/RootFS/usr/lib/charset.alias"
install -m 0644 "$BUILD_ROOT/libiconv.LICENSE" "$OUT/RootFS/usr/local/OpenSourceLicenses/libiconv.txt"

# Collect third-party notices for assets/NOTICES.txt (excluded from assets/liveexec32/).
{
    for pair in \
        "LiveExec32 (Apache-2.0):$SRC/LICENSE" \
        "Dynarmic (0BSD):$SRC/External/dynarmic/LICENSE.txt" \
        "Oaknut (MIT):$SRC/External/dynarmic/externals/oaknut/LICENSE" \
        "mini-gdbstub (MIT):$SRC/External/mini-gdbstub/LICENSE" \
        "libiconv (LGPL-2.1):$BUILD_ROOT/libiconv.LICENSE"; do
        label="${pair%%:*}"
        path="${pair#*:}"
        if [ -f "$path" ]; then
            echo "== $label"
            cat "$path"
            echo
        fi
    done
} > "$OUT/LICENSES.txt"

# Write file mode manifest because APK assets do not preserve Unix execute bits.
(
    cd "$OUT"
    find . -type f ! -name 'manifest.txt' ! -name 'LICENSES.txt' | sed 's|^\./||' | LC_ALL=C sort | \
        while IFS= read -r f; do
            if [ -x "$f" ]; then
                printf '0755 %s\n' "$f"
            else
                printf '0644 %s\n' "$f"
            fi
        done
) > "$OUT/manifest.txt"

echo "build-liveexec32.sh: staged open-source LiveExec32 runtime at $OUT"

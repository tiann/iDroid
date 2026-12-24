#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the diagnostic CallKit Mach-service responder for iOS 27.2.1.  The private
# callservicesd message schema is audited on-device before this responder is allowed to
# acknowledge a carrier action.
set -eu
cd "$(dirname "$0")/.."
O=build/guest-callservices
mkdir -p "$O"
T="$O/idroid-callservices.new"
rm -f "$T"
trap 'rm -f "$T"' EXIT
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -O1 -Wall -fobjc-arc \
  -framework Foundation -lxpc guest/callservices/idroid-callservices.m -o "$T"
codesign -f -s - --entitlements guest/callservices/entitlements.plist "$T"
mv "$T" "$O/idroid-callservices"
ls -l "$O/idroid-callservices"

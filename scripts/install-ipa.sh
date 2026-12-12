#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later

# Install an unencrypted .ipa from the host PC into iDroid's inbox on a connected Android device.
# Usage: scripts/install-ipa.sh [--serial SERIAL] <path/to/app.ipa>
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: scripts/install-ipa.sh [--serial SERIAL] <path/to/app.ipa>

Unpacks Payload/ from an unencrypted .ipa on the PC and installs it into
iDroid's inbox on the connected Android device (requires root `su` or debuggable `run-as`).
The app icon appears on the iOS Home Screen automatically once idroid-installd processes it.

Environment:
  ANDROID_SERIAL   Target adb device serial (default: auto-detect USB device)
EOF
}

SERIAL="${ANDROID_SERIAL:-}"
IPA=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    -h|--help)
      usage
      exit 0
      ;;
    -s|--serial)
      [ "$#" -ge 2 ] || { echo "error: --serial requires an argument" >&2; exit 2; }
      SERIAL="$2"
      shift 2
      ;;
    -*)
      echo "error: unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
    *)
      [ -z "$IPA" ] || { echo "error: unexpected extra argument: $1" >&2; exit 2; }
      IPA="$1"
      shift
      ;;
  esac
done

[ -n "$IPA" ] || { usage >&2; exit 2; }
[ -f "$IPA" ] || { echo "error: file not found: $IPA" >&2; exit 1; }

if [ -z "$SERIAL" ]; then
  # Prefer USB-connected device, falling back to first ready device.
  SERIAL="$(adb devices -l | awk 'NR>1 && $2=="device" && /usb:/ {print $1; exit}')"
  if [ -z "$SERIAL" ]; then
    SERIAL="$(adb devices -l | awk 'NR>1 && $2=="device" {print $1; exit}')"
  fi
fi
[ -n "$SERIAL" ] || { echo "error: no connected adb device found" >&2; exit 1; }

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

APP_NAME="$(python3 - "$IPA" "$TMP" <<'PY'
import os, sys, zipfile

ipa_path, out_dir = sys.argv[1], sys.argv[2]
if not zipfile.is_zipfile(ipa_path):
    sys.stderr.write(f"error: not a valid ZIP/IPA archive: {ipa_path}\n")
    sys.exit(1)

found_payload = False
app_bundle = ""
out_real = os.path.realpath(out_dir)

with zipfile.ZipFile(ipa_path) as zf:
    for info in zf.infolist():
        name = info.filename
        if not name.startswith("Payload/"):
            continue
        found_payload = True
        parts = name.split("/")
        if len(parts) >= 2 and parts[1].endswith(".app") and not app_bundle:
            app_bundle = parts[1]
        dest = os.path.realpath(os.path.join(out_dir, name))
        if dest != out_real and not dest.startswith(out_real + os.sep):
            continue
        if info.is_dir():
            os.makedirs(dest, exist_ok=True)
            continue
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        # Preserve symlinks if stored as Unix symlink (0120000 in upper 16 bits)
        mode = (info.external_attr >> 16) & 0o170000
        if mode == 0o120000:
            target = zf.read(info).decode("utf-8", errors="surrogateescape")
            if os.path.lexists(dest):
                os.unlink(dest)
            os.symlink(target, dest)
        else:
            with zf.open(info) as src, open(dest, "wb") as dst:
                while True:
                    chunk = src.read(65536)
                    if not chunk:
                        break
                    dst.write(chunk)
            perm = (info.external_attr >> 16) & 0o777
            if perm:
                os.chmod(dest, perm)

if not found_payload:
    sys.stderr.write(f"error: no Payload/ directory in {ipa_path}\n")
    sys.exit(1)

print(app_bundle or "unknown.app")
PY
)"

ENTRY="$(date +%Y%m%d-%H%M%S)-$$"

echo "Installing $APP_NAME to $SERIAL (inbox entry $ENTRY)..."

# Stream Payload/ directly into <entry>.part, fix ownership if root,
# atomically rename, and nudge .wake FIFO if present.
if adb -s "$SERIAL" shell "su -c true" >/dev/null 2>&1; then
  REMOTE_SCRIPT="set -e; FILES=/data/data/dev.idroid.panel/files; INBOX=\"\$FILES/root/private/var/mobile/Media/iDroidInbox\"; [ -d \"\$FILES/root\" ] || { echo error: iDroid root is not initialized yet >&2; exit 1; }; OWNER=\$(stat -c %u:%g \"\$FILES\"); mkdir -p \"\$INBOX/$ENTRY.part\"; tar -C \"\$INBOX/$ENTRY.part\" -xf -; chown -R \"\$OWNER\" \"\$INBOX/$ENTRY.part\"; mv \"\$INBOX/$ENTRY.part\" \"\$INBOX/$ENTRY\"; if [ -p \"\$INBOX/.wake\" ]; then timeout 1 sh -c \"printf x > \$INBOX/.wake\" 2>/dev/null || true; fi"
  REMOTE_B64="$(printf '%s' "$REMOTE_SCRIPT" | base64 -w0)"
  tar -C "$TMP" -cf - Payload | adb -s "$SERIAL" shell "su -c \"eval \\\"\\\$(echo $REMOTE_B64 | base64 -d)\\\"\""
elif adb -s "$SERIAL" shell "run-as dev.idroid.panel true" >/dev/null 2>&1; then
  REMOTE_SCRIPT="set -e; FILES=files; INBOX=\"\$FILES/root/private/var/mobile/Media/iDroidInbox\"; [ -d \"\$FILES/root\" ] || { echo error: iDroid root is not initialized yet >&2; exit 1; }; mkdir -p \"\$INBOX/$ENTRY.part\"; tar -C \"\$INBOX/$ENTRY.part\" -xf -; mv \"\$INBOX/$ENTRY.part\" \"\$INBOX/$ENTRY\"; if [ -p \"\$INBOX/.wake\" ]; then timeout 1 sh -c \"printf x > \$INBOX/.wake\" 2>/dev/null || true; fi"
  REMOTE_B64="$(printf '%s' "$REMOTE_SCRIPT" | base64 -w0)"
  tar -C "$TMP" -cf - Payload | adb -s "$SERIAL" shell "run-as dev.idroid.panel sh -c 'eval \"\$(echo $REMOTE_B64 | base64 -d)\"'"
else
  echo "error: neither root (su) nor debuggable app (run-as dev.idroid.panel) is available on $SERIAL" >&2
  exit 1
fi

echo "Done! $APP_NAME queued in iDroidInbox ($ENTRY)."
echo "If iOS is running, it will appear on the Home Screen shortly; otherwise on next boot."

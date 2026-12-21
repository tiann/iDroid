#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Prepares the LiveExec32 working copy in work/src/liveexec32 (or at
# IDROID_LIVEEXEC32_SRC) at the commit pinned in liveexec32/sources.lock, then
# applies the ordered patch series in liveexec32/patches/series.
# Compatible with macOS's bash 3.2.
set -eu
REPO="$(cd "$(dirname "$0")/.." && pwd)"
LOCK="$REPO/liveexec32/sources.lock"
PATCH_DIR="$REPO/liveexec32/patches"
SERIES="$PATCH_DIR/series"
SRC_OVERRIDE="${IDROID_LIVEEXEC32_SRC:-}"
DEST="${SRC_OVERRIDE:-$REPO/work/src/liveexec32}"

line=$(grep -v -e '^#' -e '^$' "$LOCK" | head -1)
read -r name url commit <<EOF
$line
EOF
if [ "$name" != "liveexec32" ] || [ -z "$url" ] || [ -z "$commit" ]; then
    echo "liveexec32-sources.sh: invalid entry in $LOCK" >&2
    exit 1
fi

plain() {
    GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 \
        GIT_COMMITTER_NAME=iDroid GIT_COMMITTER_EMAIL=idroid@localhost git "$@"
}

if [ -n "$SRC_OVERRIDE" ]; then
    if [ ! -d "$DEST/.git" ]; then
        echo "liveexec32-sources.sh: IDROID_LIVEEXEC32_SRC is not a git repo: $DEST" >&2
        exit 1
    fi
    echo "liveexec32-sources.sh: using local working copy at $DEST"
    exit 0
fi

mkdir -p "$(dirname "$DEST")"
if [ ! -d "$DEST/.git" ]; then
    git init "$DEST"
    git -C "$DEST" remote add origin "$url"
fi
if [ "$(git -C "$DEST" remote get-url origin 2>/dev/null || true)" != "$url" ]; then
    git -C "$DEST" remote set-url origin "$url"
fi

if ! git -C "$DEST" cat-file -e "$commit^{commit}" 2>/dev/null; then
    git -C "$DEST" fetch --depth 1 origin "$commit"
fi

plain -C "$DEST" am --abort >/dev/null 2>&1 || true
plain -C "$DEST" checkout -B idroid "$commit"
git -C "$DEST" submodule update --init --recursive --depth 1

if [ -f "$SERIES" ]; then
    while IFS= read -r entry || [ -n "$entry" ]; do
        case "$entry" in
            ""|\#*) continue ;;
        esac
        patch_file="$PATCH_DIR/$entry"
        if [ ! -f "$patch_file" ]; then
            echo "liveexec32-sources.sh: missing patch $patch_file" >&2
            exit 1
        fi
        plain -C "$DEST" am --3way --whitespace=nowarn "$patch_file"
    done < "$SERIES"
fi
echo "liveexec32-sources.sh: ready at $DEST (base $commit)"

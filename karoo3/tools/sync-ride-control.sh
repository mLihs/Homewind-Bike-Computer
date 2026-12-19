#!/usr/bin/env bash
# Copies the Kotlin sources of mLihs/homewind-ride-controler-lib into karoo3/libs/ride-control.
# The app compiles them as extra source folders (app/build.gradle.kts); nothing in that folder is
# edited here. Bugs are fixed in the library, then synced (RIDE_CONTROL_LIB_SPEC.md section 7).
#
# Usage: karoo3/tools/sync-ride-control.sh /path/to/homewind-ride-controler-lib
# The library checkout must be clean; its commit is written to libs/ride-control/UPSTREAM.
set -euo pipefail

src="${1:?path to a homewind-ride-controler-lib checkout}"
here="$(cd "$(dirname "$0")/.." && pwd)"
dst="$here/libs/ride-control"
modules="core obc android"   # add zwift for phase 2

for m in $modules; do
    test -d "$src/kotlin/$m/src/main/kotlin" || { echo "$src is not a homewind-ride-controler-lib checkout (no kotlin/$m)" >&2; exit 1; }
done
paths=""; for m in $modules; do paths="$paths kotlin/$m/src/main"; done
# Only the copied folders count (also ignored files there); build output elsewhere does not.
test -z "$(git -C "$src" status --porcelain --ignored -- $paths)" || { echo "library checkout has local changes in$paths" >&2; exit 1; }
rev="$(git -C "$src" rev-parse HEAD)"

rm -rf "$dst/kotlin"
for m in $modules; do
    mkdir -p "$dst/kotlin/$m/src/main"
    cp -R "$src/kotlin/$m/src/main/kotlin" "$dst/kotlin/$m/src/main/"
done
printf '%s\n' "$rev" > "$dst/UPSTREAM"
echo "ride-control synced to $rev ($modules)"

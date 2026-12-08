#!/usr/bin/env bash
# SPDX-License-Identifier: Unlicense
#
# build-android-install.test.sh — the device choice of scripts/build.sh
# --install for the Android target. The run installs the debug APK on the one
# ready device or emulator; with several attached it names them and asks for
# ANDROID_SERIAL, and an ANDROID_SERIAL that is not ready is refused with the
# current listing.
#
# The fixture copies scripts/build.sh into a throwaway checkout with a stub
# Gradle wrapper, a stub java, a stub uname (a Linux host, so a default
# --install run never reaches for /Applications on a Mac) and a fake adb that
# prints $FAKE_DEVICES under the usual header and records every call. No build
# output and no real device are involved.
#
# Run: bash scripts/ci/tests/build-android-install.test.sh
# Exit 0 = all cases behave; 1 = at least one regression.

set -uo pipefail

HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" >/dev/null 2>&1 && pwd -P)"
REPO_ROOT="$(cd -- "$HERE/../../.." >/dev/null 2>&1 && pwd -P)"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

FAILED=0
t_fail() { echo "not ok: $1" >&2; FAILED=$((FAILED + 1)); }
t_ok() { echo "ok: $1"; }

# --- fixture plumbing -----------------------------------------------------------

FIX_ROOT="$WORK/repo"
STUBBIN="$WORK/bin"
ADB_LOG="$WORK/adb.log"
mkdir -p "$FIX_ROOT/scripts" "$STUBBIN" "$WORK/sdk/platform-tools" "$WORK/sdk/platforms"
cp "${SCRIPT_UNDER_TEST:-$REPO_ROOT/scripts/build.sh}" "$FIX_ROOT/scripts/build.sh"
chmod +x "$FIX_ROOT/scripts/build.sh"
printf 'neutrodyne.versionName=1.2.3\n' > "$FIX_ROOT/gradle.properties"

cat > "$FIX_ROOT/gradlew" <<'GRADLEW'
#!/usr/bin/env bash
set -euo pipefail
mkdir -p app/build/outputs/apk/debug desktopApp/build/compose/binaries/main/app/Neutrodyne
: > app/build/outputs/apk/debug/app-debug.apk
GRADLEW

cat > "$STUBBIN/java" <<'JAVA'
#!/usr/bin/env bash
exit 0
JAVA

cat > "$STUBBIN/uname" <<'UNAME'
#!/usr/bin/env bash
printf 'Linux\n'
UNAME

cat > "$WORK/sdk/platform-tools/adb" <<'ADB'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >> "$FAKE_ADB_LOG"
case "${1:-}" in
  devices)
    printf 'List of devices attached\n%s\n' "$FAKE_DEVICES"
    ;;
esac
ADB
chmod +x "$FIX_ROOT/gradlew" "$STUBBIN/java" "$STUBBIN/uname" "$WORK/sdk/platform-tools/adb"

ONE_DEVICE='emulator-5554          device product:sdk_gphone64_arm64 model:Pixel_7_API_33 device:emu64xa transport_id:1'
TWO_DEVICES="$ONE_DEVICE
RFCN30ZXXXX           device product:o1sxeea model:SM_G991B device:o1s transport_id:2"
UNAUTHORIZED='RFCN30ZXXXX           unauthorized product:o1sxeea model:SM_G991B device:o1s transport_id:2'

status=0
output=""
adb_calls=""

# Run the copied build.sh against a fake device list and an optional serial.
run_install() {
  local devices="$1" serial="$2"
  shift 2
  : > "$ADB_LOG"
  status=0
  output=$(cd "$FIX_ROOT" && env PATH="$STUBBIN:$PATH" ANDROID_SDK_ROOT="$WORK/sdk" \
    ANDROID_HOME= ANDROID_SERIAL="$serial" FAKE_DEVICES="$devices" FAKE_ADB_LOG="$ADB_LOG" \
    scripts/build.sh "$@" 2>&1) || status=$?
  adb_calls="$(cat "$ADB_LOG")"
}

# Check the last run's exit status and, when given, a snippet of its report.
check() {
  local name="$1" want="$2" text="${3:-}"
  if [[ "$status" -ne "$want" ]]; then
    t_fail "$name (exit $status, wanted $want)"
    return
  fi
  if [[ -n "$text" && "$output" != *"$text"* ]]; then
    t_fail "$name (no \"$text\" in what it reported)"
    return
  fi
  t_ok "$name"
}

# --- cases ----------------------------------------------------------------------

run_install "$TWO_DEVICES" '' android --install
check "several devices fail" 1 'more than one device or emulator is attached:'
check "several devices are listed" 1 'RFCN30ZXXXX           device product:o1sxeea model:SM_G991B'
check "a command is suggested" 1 'ANDROID_SERIAL=emulator-5554 scripts/build.sh --install'
if [[ "$adb_calls" == *'install -r'* ]]; then
  t_fail "several devices fail (installed without a chosen device)"
else
  t_ok "several devices fail (nothing was installed)"
fi

run_install "$TWO_DEVICES" RFCN30ZXXXX android --install
check "ANDROID_SERIAL picks a device" 0 'android: installed on RFCN30ZXXXX'
if [[ "$adb_calls" == *'-s RFCN30ZXXXX install -r'* ]]; then
  t_ok "ANDROID_SERIAL picks a device (installed to the chosen serial)"
else
  t_fail "ANDROID_SERIAL picks a device (did not install to the chosen serial)"
fi

run_install "$TWO_DEVICES" missing-serial android --install
check "an unknown ANDROID_SERIAL fails" 1 \
  'ANDROID_SERIAL=missing-serial is not an attached, authorized device or emulator'
check "an unknown ANDROID_SERIAL lists devices" 1 'emulator-5554'
if [[ "$adb_calls" == *'install -r'* ]]; then
  t_fail "an unknown ANDROID_SERIAL fails (installed to an unknown serial)"
else
  t_ok "an unknown ANDROID_SERIAL fails (nothing was installed)"
fi

run_install "$ONE_DEVICE" '' android --install
check "one ready device is used" 0 'android: installed on emulator-5554'
if [[ "$adb_calls" == *'-s emulator-5554 install -r'* ]]; then
  t_ok "one ready device is used (installed to the only device)"
else
  t_fail "one ready device is used (did not install to the only device)"
fi

run_install "$UNAUTHORIZED" '' android --install
check "an unauthorized device fails when named" 1 'no device online — nothing to install to'
check "an unauthorized device is listed" 1 'RFCN30ZXXXX           unauthorized'

# A default run soft-skips the install instead of failing it.
run_install "$UNAUTHORIZED" '' --install
check "an unauthorized device skips a default run" 0 'android: install skipped'
check "a skipped install still lists the device" 0 'RFCN30ZXXXX           unauthorized'

run_install '' '' android --install
check "no devices fails when named" 1 'no device online — nothing to install to'
if [[ "$output" == *'Attached but not ready'* ]]; then
  t_fail "no devices fails (claimed a device is attached)"
else
  t_ok "no devices fails (claimed no device)"
fi

# --- summary --------------------------------------------------------------------

if [ "$FAILED" -eq 0 ]; then
    echo "all build-android-install cases pass"
else
    echo "$FAILED build-android-install case(s) failed" >&2
fi
exit "$([ "$FAILED" -eq 0 ] && echo 0 || echo 1)"

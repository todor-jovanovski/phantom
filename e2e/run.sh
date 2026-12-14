#!/usr/bin/env bash
# Runs the Android end-to-end suite against a booted emulator with Bluetooth, then prints the rows it
# observed for COMPATIBILITY.md. Set ANDROID_SERIAL when more than one device is attached.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build

# How netsim was started decides whether linkLoss can work, so record it with the results.
netsimd=$(pgrep -x netsimd | head -1 || true)
echo "netsimd: ${netsimd:+$(ps -o args= -p "$netsimd")}"
for ini in "${XDG_RUNTIME_DIR:-/nonexistent}/netsim.ini" "${TMPDIR:-/tmp}/netsim.ini"; do
  [ -f "$ini" ] && echo "$ini: $(tr '\n' ' ' < "$ini")"
done

# Scan results reach an app that may derive location only while location is on.
adb shell cmd location set-location-enabled true

uv run phantom run e2e/android/profiles/e2e.json fixtures/misbehaving/small-mtu.json fixtures/vendor/ibeacon.json \
  > build/phantom-e2e.log 2>&1 &
phantom=$!
trap 'kill $phantom 2>/dev/null || true' EXIT
for _ in $(seq 60); do
  grep -q "control listening" build/phantom-e2e.log && break
  sleep 1
done
grep "^phantom:" build/phantom-e2e.log

adb logcat -c
status=0
./gradlew -p e2e/android connectedDebugAndroidTest --console=plain || status=$?
adb logcat -d -s PhantomCompat:I | sed -n 's/.*PhantomCompat: //p'

# A fault can pass its test while the peripheral logs an error behind it, so the log is part of the result.
if grep -q " ERROR " build/phantom-e2e.log; then
  echo "phantom logged errors during the suite; see build/phantom-e2e.log" >&2
  status=1
fi
exit $status

# End-to-end suite

An instrumented test suite that plays the app under test: it scans, connects and reads through the emulator's Bluetooth stack, arms faults through `dev.phantom:client`, and checks what Android reported.
It is also the example of using Phantom from an Android project, since it takes the client as a composite build.

## Running it

Boot an emulator with an API 33+ image, then:

```bash
e2e/run.sh
```

The script serves [profiles/e2e.json](android/profiles/e2e.json) with two fixtures, runs `connectedDebugAndroidTest`, and prints the rows for [COMPATIBILITY.md](../COMPATIBILITY.md).
It needs `uv`, `adb` on the `PATH`, and `ANDROID_HOME` or an `e2e/android/local.properties` pointing at the SDK.
With a phone attached as well, set `ANDROID_SERIAL` to the emulator's serial, or Gradle installs the suite on every device.

The suite takes about two minutes, most of it waiting out Android's 30 s ATT timeout in the `noResponse` test.
CI runs it on API 33, 34, 35, 36, 36.1 and 37.0 on every push.
Where Android's answer differs between levels, the test expects each level's own, so a new image that changes it fails rather than drifting from [COMPATIBILITY.md](../COMPATIBILITY.md).

## What the app declares

The test app asks for fine, coarse and background location rather than `BLUETOOTH_SCAN` with `neverForLocation`, because Android filters beacons out of the scan results of an app that promises not to derive location, and this suite scans for one.
It has no activity, so it scans from the background, which needs the background grant.

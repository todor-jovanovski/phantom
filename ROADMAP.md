# Roadmap

What runs today, what comes next, and in what order.
[README.md](README.md) describes Phantom as designed; this file records how much of it exists.

## Current state

None of the usage described in the README is implemented.
There is no profile parser, fault layer, control surface, client library or fixture set.

What exists is an Android app that hard-codes one service, one notify characteristic and a uint32 counter.
It answers a single question: can an Android phone advertise a custom 128-bit service that a second phone
discovers, connects to, and receives notifications from?

The app compiles and produces a debug APK, and `./gradlew lintDebug` reports no errors.
It has never been run on a phone.
Its handling of `addService` serialisation, CCCD creation and MTU clamping follows the documented behaviour
but has never been observed on a real link.

## Milestone 0: peripheral mode

Everything else depends on this, so nothing else is built until it is answered.

```bash
./gradlew :app:installDebug     # phone A, the peripheral
```

On phone A, grant the Bluetooth permissions, tap **Start advertising**, and watch the event log.

On phone B, open nRF Connect for Mobile or another central, scan for the phone's Bluetooth name, connect,
find service `6e400001-b5a3-f393-e0a9-e50e24dcca9e`, and enable notifications on characteristic
`6e400003-b5a3-f393-e0a9-e50e24dcca9e`.
A counter should tick every 500 ms.

The milestone is met when the bytes arrive on phone B.
Phone A's counter only reports that the local stack accepted a payload for transmission, which is not the
same thing, so the app does not report success on its own.

Advertising and connection-parameter behaviour differ enough between vendor stacks that a pass on one phone
does not predict the next, so this is worth running on a Samsung and a Pixel before treating it as answered.

If it does not work, the result gets written up rather than debugged indefinitely.
A negative result on peripheral-mode support across real devices is a useful outcome in itself.

## Then, in order

1. `profile/`: JSON to an in-memory peripheral spec, with the advertising budget calculator that rejects an
   over-budget profile with a field-by-field breakdown.
   Mostly pure JVM logic, and the first slice where `./gradlew test` covers anything.
   Blocked on the device name question below, which decides part of the schema.
2. `behaviour/`: the five value sources `static`, `sequence`, `generator`, `echo` and `replay`.
3. `fault/`: decorators over a value source plus connection lifecycle hooks, covering the ten faults listed
   in the README.
4. Foreground service: advertising stops unreliably once the process is backgrounded, so the GATT server and
   advertiser have to move into one.
   Needed before anything drives Phantom from CI with the screen off.
5. `control/`: the broadcast receiver and the embedded HTTP surface, including the event stream.
   Commands and routes are addressed per device (`/device/{id}/…`) from the start, even though a single
   device is supported, because retrofitting addressing changes the command type, the routes, the event
   stream and every client signature at once.
6. `client/`: the Kotlin/JVM client library, talking to the device over `adb forward`.
   It must not acquire an Android dependency, which is worth enforcing in the build rather than by
   convention.
7. `fixtures/`: around thirty committed profiles, including the misbehaving set.
8. `selftest`: the device probe that emits a [COMPATIBILITY.md](COMPATIBILITY.md) row.
9. Record mode: central-side capture that writes a `replay` profile, with a drift report.

## Open questions

- **Advertised device name.**
  Android has no per-advertisement local name.
  `AdvertiseData.setIncludeDeviceName(true)` emits `BluetoothAdapter.getName()`, and the only way to change
  that is `BluetoothAdapter.setName()`, which renames the phone's Bluetooth identity system-wide and
  persistently.
  A profile cannot set the advertised name without mutating the device, so the schema has to choose between
  an opt-in rename with restore on stop, carrying the name in manufacturer data, or not offering it.
  This blocks the profile parser.
- **Toolchain currency.**
  The build pins AGP 8.7.3, Kotlin 2.0.21, Gradle 8.9 and compileSdk 35, chosen as a known-good combination
  rather than a current one.
  AGP 9 has breaking changes, so this is worth doing between slices rather than during one, and before the
  repository takes outside contributions.
- **License.**
  Not chosen.

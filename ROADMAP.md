# Roadmap

What runs today, what comes next, and in what order.
[README.md](README.md) describes Phantom as designed; this file records how much of it exists.

## Current state

Milestone 0 is met.
On one pair of phones, a custom 128-bit service advertised from phone A was discovered and connected to
from phone B, and a counter notifying every 500 ms arrived there.
`addService` serialisation, CCCD creation and MTU clamping have been observed working on a real link rather
than only implemented to the documented behaviour.
One device pair is not a compatibility claim: [COMPATIBILITY.md](COMPATIBILITY.md) is still empty, and the
Samsung-versus-Pixel question below is still open.

`profile/` parses a committed JSON profile into an advertising spec, a `PeripheralSpec` and one behaviour
per characteristic, rejecting a bad profile with every fault reported at once against a JSON path.
The advertising budget calculator measures both payloads byte by byte, including the base-UUID compression
the stack applies before transmitting.
`./gradlew test` covers it.

Nothing in `profile/` is wired to the radio yet.
The app still advertises the hard-coded counter, and the parsed behaviours are data that no engine executes.
There is no fault layer, control surface or client library.
`fixtures/` holds three profiles against an eventual thirty.

## Milestone 0: peripheral mode - met

Everything else depended on this, so nothing else was built until it was answered.
The procedure below is kept so the result can be reproduced on another pair of devices.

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
does not predict the next, so this is still worth running on a Samsung and a Pixel.

## Then, in order

1. `behaviour/`: the five value sources `static`, `sequence`, `generator`, `echo` and `replay`.
   `profile/` already parses all five into typed specs; nothing executes them yet.
   Needs a value-source seam in `gatt/`, which currently holds values in a map written only by
   `notifySubscribers`.
2. Wire `profile/` to the radio: a loaded profile drives the advertiser and the GATT server, the opt-in
   `localName` rename with its restore-on-launch, and the mode picker that overrides `intervalMs`.
   Follows `behaviour/` because a profile whose behaviours do nothing is not worth loading.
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
   Three exist. Every file in `fixtures/` is parsed and budget-checked by `./gradlew test`.
8. `selftest`: the device probe that emits a [COMPATIBILITY.md](COMPATIBILITY.md) row.
   Its measured maximum advertising payload feeds the budget calculator, which already takes the limit as a
   parameter rather than assuming 31.
9. Record mode: central-side capture that writes a `replay` profile, with a drift report.

## Answered

- **Advertised device name**, which blocked the profile schema.
  Android has no per-advertisement local name, so the profile's top-level `name` became an identifier that
  never reaches the radio, and an opt-in `advertise.localName` renames the adapter instead.
  The original name is persisted before the change and restored on stop or on next launch, so a crash
  mid-run leaves the phone renamed only until Phantom is opened again.
  Carrying the name in manufacturer data was rejected: a central renders the Complete Local Name AD type,
  not manufacturer bytes, so it would not have solved the scan-by-name case at all.

## Open questions

- **Toolchain currency.**
  The build pins AGP 8.7.3, Kotlin 2.0.21, Gradle 8.9 and compileSdk 35, chosen as a known-good combination
  rather than a current one.
  AGP 9 has breaking changes, so this is worth doing between slices rather than during one, and before the
  repository takes outside contributions.
- **License.**
  Not chosen.

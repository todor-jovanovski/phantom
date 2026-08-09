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
the stack applies before transmitting, and refuses an over-budget profile before the stack can answer with
error code `1`.

`behaviour/` runs all five value sources.
A behaviour starts when a central subscribes and resets when the last one drops, and every wake-up is
computed from a fixed origin rather than by chaining relative delays, so a replay keeps the timing it was
captured with.
The whole path is wired: the app picks a profile bundled from `fixtures/`, drives the advertiser and the
GATT server from it, serves writes, and optionally borrows the adapter's name for the run.

`./gradlew test` covers `profile/` and `behaviour/` at 95 tests, including the behaviour timing under
virtual time.

There is no fault layer, control surface or client library.
Long writes are refused rather than assembled.
`fixtures/` holds four profiles against an eventual thirty.

## Milestone 0: peripheral mode - met

Everything else depended on this, so nothing else was built until it was answered.
The procedure below is kept so the result can be reproduced on another pair of devices.

```bash
./gradlew :app:installDebug     # phone A, the peripheral
```

On phone A, grant the Bluetooth permissions, pick the **kill-criterion** profile, tap **Start advertising**,
and watch the event log.
That profile is what the hard-coded milestone-0 code became: the same service, the same characteristic, and a
`counter` generator at `int32le` every 500 ms, which is the same four bytes on the wire.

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

1. `fault/`: decorators over a value source plus connection lifecycle hooks, covering the ten faults listed
   in the README.
   A value source is a `Flow<Bytes>`, so five of the ten are a single operator over it and the other five
   are lifecycle hooks, which is the split DECISIONS #1 predicts.
2. Long writes: the prepare/execute fragment queue.
   They are refused explicitly today, which is honest but is a peripheral behaviour an app under test may
   legitimately expect.
3. Foreground service: advertising stops unreliably once the process is backgrounded, so the GATT server and
   advertiser have to move into one.
   `ui/PhantomSession.kt` already owns them, so this moves where it is constructed rather than restructuring
   it.
   Needed before anything drives Phantom from CI with the screen off.
4. `control/`: the broadcast receiver and the embedded HTTP surface, including the event stream.
   Commands and routes are addressed per device (`/device/{id}/…`) from the start, even though a single
   device is supported, because retrofitting addressing changes the command type, the routes, the event
   stream and every client signature at once.
5. `client/`: the Kotlin/JVM client library, talking to the device over `adb forward`.
   It must not acquire an Android dependency, which is worth enforcing in the build rather than by
   convention.
6. `fixtures/`: around thirty committed profiles, including the misbehaving set.
   Four exist, and every one is parsed and budget-checked by `./gradlew test`.
7. `selftest`: the device probe that emits a [COMPATIBILITY.md](COMPATIBILITY.md) row.
   Its measured maximum advertising payload feeds the budget calculator, which already takes the limit as a
   parameter rather than assuming 31.
8. Record mode: central-side capture that writes a `replay` profile, with a drift report.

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

# Phantom

Turn an Android phone into a scriptable BLE peripheral, defined by a JSON file you commit next to your app.

Phantom runs a GATT server on the phone's own radio.
An app under test connects to it the same way it connects to real hardware, except that the peripheral is
described in a file, can be started from a test, and can be told to fail in specific ways.

> Phantom is in early development and the interfaces described here are not stable.
> See [ROADMAP.md](ROADMAP.md) for what currently runs.

## Why

Testing an app against a BLE peripheral is constrained by the peripheral being physical hardware.

- Prototype boards are scarce, so app work queues behind hardware availability.
- The GATT profile is normally agreed in a spec document before firmware implements it.
- CI has no radio, so BLE gets mocked at the app's own abstraction boundary.
  That leaves the Android BLE stack untested, which is where most of the defects are.
- Failure modes are hard to produce on demand.
  Real peripherals drop the link mid-write, stop notifying, respond slowly, renegotiate MTU and return ATT
  errors, but reproducing any of that with hardware means walking out of range or pulling power.

A phone running Phantom is a peripheral on a real link, so the app under test needs no changes, while the
peripheral itself becomes a file that can be committed, diffed and re-run.

## Requirements

- An Android phone on 8.0 (API 26) or newer with working BLE peripheral mode.
  Support varies by chipset, so check [COMPATIBILITY.md](COMPATIBILITY.md) before assuming a device will work.
- JDK 17 and the Android SDK to build from source.
- A second BLE central to test against.
  nRF Connect for Mobile on another phone is enough.

## Install

```bash
./gradlew :app:installDebug
```

Grant the Bluetooth permissions on first launch.
Phantom does not scan while acting as a peripheral, so it does not request location.

## Usage

Load a profile, start advertising, arm a fault, stop.

```bash
adb shell am broadcast -a dev.phantom.LOAD  --es profile /sdcard/acme.json
adb shell am broadcast -a dev.phantom.START
adb shell am broadcast -a dev.phantom.FAULT --es name disconnectAfterWrite --ei arg 3
adb shell am broadcast -a dev.phantom.SET   --es char battery --es hex 05
adb shell am broadcast -a dev.phantom.STOP
```

The same operations are available to a JVM test over `adb forward`, along with assertions on what the
peripheral observed.

```kotlin
val phantom = Phantom.connect()
phantom.load("fixtures/nordic-uart.json")
phantom.start()

phantom.arm(Fault.DisconnectAfterWrite(3))
appUnderTest.sendConfigSequence()

phantom.expectWrite(char = "rx", within = 200.milliseconds)
```

The app has a small UI for manual use: pick a profile, start and stop, a live event log, and buttons to fire
armed faults.

## Profiles

A profile describes the advertisement and the GATT tree.

```jsonc
{
  "name": "acme-sensor",           // identifies the profile; never advertised
  "advertise": {
    "serviceUuids": ["6e400001-b5a3-f393-e0a9-e50e24dcca9e"],
    "localName": "AcmeSensor",     // opt-in: renames the adapter, restored on stop
    "includeName": false,          // a 128-bit UUID costs 18 of the 31 advertising bytes
    "includeTxPower": false,
    "intervalMs": 100,             // mapped to the nearest of Android's three advertise modes
    "connectable": true,
    "manufacturerData": { "id": 65535, "hex": "0102ff" },
    "scanResponse": { "includeName": true }   // its own 31-byte budget
  },
  "services": [
    {
      "uuid": "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
      "primary": true,
      "characteristics": [
        {
          "uuid": "6e400003-b5a3-f393-e0a9-e50e24dcca9e",
          "name": "tx",
          "properties": ["notify"],
          "behaviour": {
            "type": "generator",
            "shape": "sine",
            "encoding": "int16le",
            "stepMs": 50,        // emit twenty times a second
            "periodMs": 1000,    // one full sine cycle per second
            "amplitude": 2048,
            "offset": 0
          }
        },
        {
          "uuid": "6e400002-b5a3-f393-e0a9-e50e24dcca9e",
          "name": "rx",
          "properties": ["write", "writeNoResponse"],
          "permissions": ["write"],
          "behaviour": { "type": "echo", "toCharacteristic": "tx", "delayMs": 20 }
        },
        {
          "uuid": "00002a19-0000-1000-8000-00805f9b34fb",
          "name": "battery",
          "properties": ["read", "notify"],
          "permissions": ["read"],
          "behaviour": {
            "type": "sequence",
            "values": ["64", "3f", "3e", "02"],
            "stepMs": 30000,
            "loop": false
          }
        }
      ]
    }
  ]
}
```

Each characteristic takes its value from one of five behaviours.

| Behaviour | What it does |
|---|---|
| `static` | fixed bytes |
| `sequence` | walks a list on a timer, optionally looping |
| `generator` | `sine`, `sawtooth`, `random` or `counter`, encoded as `uint8`, `int16le`, `int32le` or `float32le` |
| `echo` | writes to this characteristic reappear on another one after an optional delay |
| `replay` | plays back a recorded capture with its original timing |

A behaviour starts when a central subscribes to the characteristic and resets when the last one drops, so a
test sees the same first value however long connection setup took.
A characteristic that is only ever read returns the value its behaviour starts from.

`stepMs` says how often to emit and means the same thing on `sequence` and `generator`.
A `sine` or `sawtooth` additionally takes `periodMs`, the length of one waveform cycle; a `counter` and a
`random` have no cycle and reject it.
A `counter` wraps at `amplitude`, and a generator whose reachable range does not fit its encoding is rejected
at load rather than saturating on the wire.
`random` takes an optional `seed` and defaults to a fixed one, because a fixture that produces different
bytes on every run cannot be asserted against.

A `replay` carries its frames inline as `{ "atMs": 0, "hex": "01ff" }`, ordered by time.
Out-of-order frames are rejected rather than sorted: silently reordering a capture would make the fixture
claim a timing it never observed.

Android has no per-advertisement local name, so `localName` renames the phone's Bluetooth identity for the
run.
It is opt-in for that reason, and the previous name is written to disk before the change and restored when
Phantom stops, including after a crash.
Leave it out and the advertisement carries whatever the phone is already called.

Profiles are validated before advertising starts, including against the 31-byte advertising budget.
An over-budget profile is rejected with a field-by-field breakdown instead of an
`ADVERTISE_FAILED_DATA_TOO_LARGE` from the stack later on.
The budget depends on the phone: `includeName` costs two bytes plus the length of the device's name, so a
profile that fits on a `Pixel` can overflow on a `Galaxy S21 Ultra 5G`, and the rejection says which device
it measured.

## Fault injection

Faults are armed by name and fire immediately, on a trigger, or after N occurrences of an event.

| Fault | What it simulates |
|---|---|
| `disconnect` | link loss |
| `disconnectAfterWrite: n` | drops the link after the nth write and before the response, which shows whether the app's write queue recovers or deadlocks |
| `stopNotifying` | firmware that stops streaming without disconnecting |
| `slowResponse: ms` | a peripheral under load, which surfaces missing timeouts |
| `errorResponse: {char, status}` | an ATT error such as `0x0E` unlikely-error or `0x05` insufficient authentication |
| `truncateNotification` | fewer bytes than the parser expects |
| `garbageValue` | a correct-length payload of invalid data, which exercises the parser rather than the transport |
| `refuseConnection` | advertises but rejects connection attempts |
| `renegotiateMtu: n` | an MTU change mid-session |
| `duplicateNotification` | the same notification sent twice, which catches non-idempotent handlers |

## Fixtures

`fixtures/` contains ready-to-run profiles.

- SIG services: Heart Rate, Battery, Device Information, Health Thermometer, Blood Pressure, Weight Scale,
  CGM, Environmental Sensing, Cycling and Running Speed and Cadence, Current Time.
- Vendor pseudo-standards: Nordic UART, Nordic buttonless DFU, u-blox SPS, TI SimpleLink, Microchip
  transparent UART.
- `fixtures/misbehaving/`: profiles that reproduce a specific failure, such as MTU renegotiation on connect,
  notifications arriving faster than a parser drains them, a 512-byte characteristic that forces a long read,
  notifications that stop at 30 seconds, and an ATT error on every third write.

## Record and replay

In central mode, Phantom connects to a real device and records every notification with a monotonic timestamp,
along with the negotiated MTU, the connection interval, subscribe and unsubscribe events, and
write-to-response latency.
The recording is written out as a profile using the `replay` behaviour.

Replay takes a timing policy of `asRecorded`, `scaled` or `quantized`, and reports the drift between the
recorded and replayed timing.

## Compatibility

Peripheral mode support varies between vendor stacks.
`phantom selftest` probes the device it runs on: whether an advertiser exists, the largest advertising payload
the stack accepts, whether `addService` silently drops a second service, the MTU ceiling it negotiates, and
whether the requested advertising interval is honoured.

It prints a markdown row for [COMPATIBILITY.md](COMPATIBILITY.md).

## Non-goals

- Not a BLE sniffer. Use an nRF52840 dongle and Wireshark.
- Not a bonding or pairing simulator. Security manager behaviour is platform-controlled.
- Not a mesh, ANT+ or Bluetooth Classic tool.
- Not a general scripting environment. Behaviours are declarative and do not grow control flow.
- Not a GUI profile editor. Profiles are files in a repository.
- Not an iOS peripheral. `CBPeripheralManager` differs enough to belong in a separate project.

## Contributing

Rows for [COMPATIBILITY.md](COMPATIBILITY.md) are welcome; the procedure is in that file.

For code, `./gradlew test` runs the JVM tests and `./gradlew connectedAndroidTest` runs the tests that need a
radio.
Changes touching the BLE stack should be run on a real device, and the pull request should say which one.

## License

Not chosen yet.
Until a license is added, no rights to use, modify or distribute this code are granted.

# Phantom

Misbehaving Bluetooth LE peripherals, defined in JSON, for testing how an Android app handles the failures real devices produce.

Phantom serves a GATT peripheral described by a profile you commit next to your app.
It runs on [Bumble](https://github.com/google/bumble), Google's Python Bluetooth stack, and reaches the Android emulator through its simulated radio, netsim.
Your app connects to it through Android's real Bluetooth stack, exactly as it would to hardware.
A test then tells the peripheral to fail: drop the link, answer with an ATT error, never answer, stall or garble notifications, start its own MTU exchange.
It also asserts on what the peripheral saw the app do.

> Phantom is alpha.
> Everything described here runs and is tested; [ROADMAP.md](ROADMAP.md) lists what is not done.

## Why

Most BLE bugs live in how an app reacts to a device misbehaving, and those are the hardest paths to test.

- Real devices fail rarely and on their own schedule: a link that drops mid-write, notifications that stop, a response that never comes.
  Reproducing one usually means walking out of range or pulling a battery.
- Mocking BLE at the app's own abstraction leaves Android's Bluetooth stack untested, and it is the stack that turns a device's behaviour into the callbacks and status codes the app sees.
- Hardware is scarce, so app work queues behind prototype boards.

The Android emulator has had a simulated Bluetooth radio since emulator 33.1, and Bumble can act as a device on it.
Phantom adds the parts a test needs on top: committed profiles, faults that fire deterministically, a control surface, a JVM client, a library of fixtures, and record mode.

## How it fits together

```
 test (JVM or instrumented) ──JSON lines over TCP──▶ phantom run ──HCI──▶ netsim ◀── emulator's Bluetooth stack ◀── app under test
```

`phantom run` serves one or more profiles, each as its own device on netsim.
Tests drive it over a TCP port, from the host or from an instrumented test inside the emulator, where the host is `10.0.2.2`.

## Requirements

- Python 3.11 or newer, and [uv](https://docs.astral.sh/uv/) or pip.
- The Android emulator 33.1.4 or newer with an API 33+ system image.
  Bluetooth is on by default; netsim starts with the emulator.
- JDK 17 for the Kotlin client.

## Quick start

```bash
uv tool install git+https://github.com/todor-jovanovski/phantom
emulator -avd <your-avd> &
phantom run fixtures/sig/heart-rate.json
```

Open your app, or any BLE scanner, on the emulator and connect to `HRM`.
To make it misbehave from a shell:

```bash
printf '{"op": "arm", "fault": {"type": "disconnectAfterWrite", "count": 3}}\n' | nc 127.0.0.1 8800
printf '{"op": "disconnect"}\n' | nc 127.0.0.1 8800
```

`phantom check <profile>...` validates profiles without serving them, which is worth running in CI on your own.

## In a test

The Kotlin client, `dev.phantom:client`, is a plain JVM library with no Android dependency, so it works from a JVM unit test and from an instrumented test alike.
It is not published to a Maven repository yet; consume it as a composite build:

```kotlin
// settings.gradle.kts
includeBuild("path/to/phantom")

// app/build.gradle.kts
androidTestImplementation("dev.phantom:client")
```

An instrumented test runs inside the app under test, so the app's manifest needs `android.permission.INTERNET` to reach the control port, at least in debug builds.

```kotlin
class ConfigurationTest {
    private val phantom = Phantom.connectFromEmulator()
    private val sensor = phantom.device("nordic-uart")

    @After
    fun tearDown() = phantom.reset()

    @Test
    fun aWriteLostToADisconnectIsSentAgainAfterReconnecting() {
        sensor.arm(Fault.DisconnectAfterWrite(count = 3, characteristic = "rx"))
        val mark = phantom.cursor()

        app.sendConfiguration(chunks)

        val dropped = sensor.awaitDisconnected(since = mark)
        val reconnected = sensor.awaitConnected(since = dropped.seq, timeout = 15.seconds)
        assertArrayEquals(chunks[2], sensor.awaitWrite("rx", since = reconnected.seq))
    }
}
```

[e2e/](e2e) is a complete example: a suite that runs every fault against the emulator's Bluetooth stack.

## Profiles

A profile describes the advertisement, the GATT tree, what each characteristic does, and optionally faults that are always armed.

```jsonc
{
  "name": "acme-sensor",                  // identifies the device to the control surface
  "description": "What this fixture is for",
  "advertise": {
    "serviceUuids": ["6e400001-b5a3-f393-e0a9-e50e24dcca9e"],
    "localName": "Acme",                  // also the GAP device name
    "includeName": false,                 // a 128-bit UUID costs 18 of the 31 advertising bytes
    "includeTxPower": false,
    "manufacturerData": { "id": 65535, "hex": "0102ff" },
    "intervalMs": 100,                    // 20..10240
    "connectable": true,                  // false for a beacon, which then needs no services
    "scanResponse": { "includeName": true } // its own 31-byte budget
  },
  "maxMtu": 517,                          // the most this device agrees to; 23..517
  "services": [
    {
      "uuid": "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
      "characteristics": [
        {
          "uuid": "6e400003-b5a3-f393-e0a9-e50e24dcca9e",
          "name": "tx",
          "properties": ["notify"],
          "behaviour": { "type": "generator", "shape": "sine", "encoding": "int16le",
                         "stepMs": 50, "periodMs": 1000, "amplitude": 2048 }
        },
        {
          "uuid": "6e400002-b5a3-f393-e0a9-e50e24dcca9e",
          "name": "rx",
          "properties": ["write", "writeNoResponse"],
          "behaviour": { "type": "echo", "toCharacteristic": "tx", "delayMs": 20 }
        }
      ]
    }
  ],
  "faults": [
    { "type": "dropNotifications", "characteristic": "tx", "every": 7 }
  ]
}
```

UUIDs may be written in full or, for adopted ones, as 4 or 8 hex digits.
Properties are `broadcast`, `read`, `writeNoResponse`, `write`, `notify`, `indicate`, `signedWrite` and `extendedProps`; permissions (`read`, `write`) follow from them unless given.

Each characteristic takes its value from one of five behaviours.

| Behaviour | What it does |
|---|---|
| `static` | Fixed bytes, `{"hex": "01"}`. The default is empty. |
| `sequence` | Walks `values` every `stepMs`, optionally looping. |
| `generator` | A `sine`, `sawtooth`, seeded `random` or `counter`, encoded as `uint8`, `int16le`, `int32le` or `float32le`. |
| `echo` | Writes to this characteristic reappear on `toCharacteristic` after `delayMs`; it may be itself. |
| `replay` | Plays back `frames` (`{"atMs": 0, "hex": "01ff"}`) at their captured times; a looping replay needs `periodMs`. |

A behaviour starts when the central subscribes and restarts from the beginning on each subscription, so a test sees the same first value however long connection setup took.
Every tick is scheduled from that origin rather than from the previous tick, so a long replay keeps its captured timing; each notification event reports its `slipMs`.
A read returns the value last produced or written.

A profile is rejected with every problem at once, each against the JSON path to edit, including an advertisement over its 31-byte budget:

```
advertise: over the 31-byte budget by 17
  flags: 3 bytes (2 header + 1)
  serviceUuids (1 x 128-bit): 18 bytes (2 header + 16)
  includeName: 27 bytes (2 header + 25)
  total: 48 of 31
```

## Faults

A fault is a rule: armed in a profile's `faults` or at runtime with `arm`, it applies to every connection until disarmed and counts its triggers afresh on each connection.
`characteristic` is optional on request faults, where leaving it out means every characteristic.

The right-hand column is what an app on the emulator was told from API 33 to 37.0, as measured by [the end-to-end suite](e2e/android); [COMPATIBILITY.md](COMPATIBILITY.md) has the details.

| Fault | Parameters | What the app sees |
|---|---|---|
| `errorResponse` | `on` (`read`/`write`), `status`, `every` | The status in `onCharacteristicRead`/`onCharacteristicWrite`, such as `0x80` or `GATT_WRITE_NOT_PERMITTED`. |
| `slowResponse` | `on`, `delayMs`, `every` | The callback after the delay. |
| `noResponse` | `on`, `every` | Nothing, until Android's 30 s ATT timeout drops the link with status 22; the request fails with 133 first, except on Android 17, where it gets no callback. |
| `disconnectAfterWrite` | `count`, `reason` | The link drops with the reason, the peripheral having hung up after receiving the nth write and before answering; the write fails with 133 first, except on Android 17, where it gets no callback. |
| `disconnect` | `afterMs`, `reason` | A clean disconnect with the reason, by default 19. |
| `linkLoss` | `afterMs`, `durationMs` | A supervision timeout, status 8, as when a device goes out of range; it advertises again when the radio returns. Needs `android-netsim`. |
| `refuseConnection` | `reason` | `connectGatt` fails with 133 without ever reporting a connection. |
| `stopNotifying` | `characteristic`, `afterMs` or `afterCount` | Notifications stop; the link stays up. |
| `dropNotifications` | `characteristic`, `every` | Every nth notification never arrives. |
| `duplicateNotifications` | `characteristic`, `every` | Every nth notification arrives twice. |
| `truncateNotifications` | `characteristic`, `toBytes`, `every` | Shorter notifications, exactly as sent; with `toBytes` 0 an empty array, which a parser reading `value[0]` throws on. |
| `garbageNotifications` | `characteristic`, `every`, `seed` | Right-length notifications of seeded random bytes, exactly as sent, since Android never inspects a value. |
| `requestMtu` | `mtu`, `delayMs` | The peripheral starts the MTU exchange, so the app's own `requestMtu` reports the peripheral's choice; Android 13 still sends the app's exchange, which the peripheral answers with the same limit. |
| `requestConnectionParameters` | `intervalMs`, `latency`, `timeoutMs`, `delayMs` | Android applies them and reports `onConnectionUpdated`; from API 36.1 that follows an update of Android's own just after connecting. |

`linkLoss` drops the device's own connection to netsim, so its controller leaves the simulated air and the central's supervision timeout runs out; after `durationMs` the device reconnects as a fresh controller and advertises again.
netsim's controller announces a power-off as it closes, and netsim almost always takes the device off the air before that notice goes out; in the rare run where it does not, the central reports status 21 at once instead of the timeout.
A peripheral can only disconnect with the reasons HCI allows: `0x05`, `0x13`, `0x14`, `0x15`, `0x1a`, `0x29` and `0x3b`.
Faults compose in the order they were armed; a notification one fault dropped is not seen by the faults after it.

## Control surface

`phantom run` listens on `127.0.0.1:8800` (`--control` to change it) for one JSON object per line, and answers each with one line: `{"ok": true, ...}` or `{"ok": false, "error": "..."}`.
It is plain TCP rather than HTTP because an instrumented test runs under the app's network security policy, which blocks cleartext HTTP but not a socket.
`device` names a profile and may be left out when only one is served.

| Request | What it does |
|---|---|
| `{"op": "devices"}` | Lists devices with their address, connection state and armed faults. |
| `{"op": "arm", "device", "fault": {...}}` | Arms a fault and returns its `faultId`. |
| `{"op": "disarm", "device", "faultId"?}` | Disarms one fault, or every fault armed at runtime. |
| `{"op": "reset", "device"?}` | Disarms runtime faults and restores values and the radio. |
| `{"op": "disconnect", "device", "reason"?}` | Ends the connection now. |
| `{"op": "linkLoss", "device", "durationMs"}` | Silences the radio now. |
| `{"op": "notify", "device", "characteristic", "hex"}` | Notifies or indicates a value now. |
| `{"op": "setValue", "device", "characteristic", "hex"}` | Sets what a read returns. |
| `{"op": "requestMtu", "device", "mtu"}` | Starts an MTU exchange and returns the agreed `mtu`. |
| `{"op": "requestConnectionParameters", "device", "intervalMs", "latency", "timeoutMs"}` | Asks for new parameters now. |
| `{"op": "cursor"}` | Returns `next`, the end of the event log. |
| `{"op": "events", "device"?, "since"?, "waitMs"?}` | Returns events after `since`, waiting up to `waitMs` for one. |

Events record what each device saw and did: `advertising`, `connected`, `disconnected` (with `reason`), `mtu`, `connectionParameters`, `subscribed`, `unsubscribed`, `read`, `write` (with `withResponse`), `writeRejected`, `notified`, `indicated`, `fault`, `armed`, `disarmed`, `radio` and `error`.

## Fixtures

[fixtures/](fixtures) holds 39 profiles, each tested to parse and to serve a central.

- `sig/`: Battery, Heart Rate, Device Information, Health Thermometer, Blood Pressure, Weight Scale, Environmental Sensing, Cycling Speed and Cadence, Running Speed and Cadence, Cycling Power, Current Time, Pulse Oximeter, and a proximity tag.
- `vendor/`: Nordic UART, Nordic LED Button, Nordic buttonless DFU, u-blox SPS, TI Simple Profile, Microchip transparent UART, and an iBeacon.
- `misbehaving/`: a heart rate strap or UART device with one failure each, from `mtu-on-connect` and `hung-on-read` to `link-loss-after-5s` and `flaky-sensor`.
  Each advertises exactly like its well-behaved twin, so an app that scans by name finds it unchanged.

## Record

```bash
phantom record --transport usb:0 "Polar H10" --seconds 30 --out polar.json
```

Record mode connects to a real device as a central, through any Bumble transport with a radio, such as a USB Bluetooth dongle.
It writes a profile with the device's advertisement and GATT tree, every readable value, and every notification as a replay frame timed from the subscription, the same origin a replay starts from.
It is tested against Phantom's own peripherals; it has not yet been run against third-party hardware.

## Real phones

`--transport usb:0` serves a profile from a USB Bluetooth controller that Bumble supports, so a real phone can connect to it over a real radio.
`linkLoss` needs netsim; every other fault works on any transport.
This path is not yet covered by any test in this repository.

## Limits

- The emulator runs AOSP's Bluetooth stack, so vendor stacks may report some faults differently; that is what [COMPATIBILITY.md](COMPATIBILITY.md) is for.
- netsim's timing is not a radio's: a link loss ends after about 3 s whatever supervision timeout was negotiated.
- Each device serves one central at a time, as most peripherals do.
- Pairing and bonding are out of scope; `errorResponse` with `0x05` simulates a refusal.
- The iOS simulator has no Bluetooth, so this is Android only.

## Development

```bash
uv run pytest                       # the peripheral, in-process, over a simulated link
uv run ruff check && uv run ruff format --check
./gradlew :client:test              # the Kotlin client
e2e/run.sh                          # the Android suite, against a booted emulator
```

Most tests need no emulator: they run a Phantom peripheral and a Bumble central on an in-process link, over real ATT and link-layer exchanges.
[tests/contract/faults.json](tests/contract/faults.json) is read by both the Python and the Kotlin tests, so the client cannot drift from what the peripheral accepts.

## License

Copyright 2026 Todor Jovanovski.
Licensed under the [Apache License, Version 2.0](LICENSE).

# Compatibility

What an Android app is told when a peripheral misbehaves, by Android version and device.

Phantom produces each fault at the link or ATT layer; the Bluetooth stack on the phone decides which callback and status code the app sees.
Those answers are what an app's error handling is written against, and they are rarely documented, so this table records them as measured.

## How the rows are made

[e2e/run.sh](e2e/run.sh) runs the instrumented suite in [e2e/android](e2e/android) against a booted emulator.
Each test makes Phantom misbehave, checks what the app received, and prints a row.
CI runs it on every push against API 33, 34, 35, 36, 36.1 and 37.0, and a test fails when a level stops answering as this table says.
Rows from real phones, once the dongle path in [ROADMAP.md](ROADMAP.md) is verified, are the most useful contribution to this repository.

## Results

### Emulator, API 33 to 37.0

Measured by CI on the `sdk_gphone64_x86_64` images for API 33, 34, 35, 36, 36.1 and 37.0 (Android 13 to 17) with emulator 37.3 on Linux, and on `sdk_gphone64_arm64` API 35 with emulator 36.6 on macOS.
A row holds on every level unless it names some.

| Fault | What the app saw |
|---|---|
| `errorResponse` `0x80` on read, `0x03` on write | `onCharacteristicRead` status 128; `onCharacteristicWrite` status 3 (`GATT_WRITE_NOT_PERMITTED`) |
| `slowResponse` 2 s on read | `onCharacteristicRead` status 0 after 2014 to 2050 ms |
| `noResponse` on read | Nothing for 30 s, then the link drops with status 22, after 30004 to 30032 ms. Up to 36.1 the read fails with 133 just before; on 37.0 it gets no callback at all |
| `disconnect` with `0x13` | `onConnectionStateChange` status 19 |
| `disconnectAfterWrite` 2 | `onConnectionStateChange` status 19. Up to 36.1 the second write's callback reports 133 just before; on 37.0 it gets no callback at all |
| `linkLoss` (off the air) | `onConnectionStateChange` status 8 after 2977 to 3023 ms; the device is connectable again once the radio returns |
| `linkLoss` on one of two connected peripherals | Only that link reports status 8, after about 3 s; the other stays connected and keeps delivering its notifications on time |
| `refuseConnection` | No connected state at all: one `onConnectionStateChange` with state 0 and status 133 |
| `stopNotifying` after 5 | Exactly 5 notifications; the link stays up |
| `dropNotifications` every 2, then `duplicateNotifications` | Counters `0, 0, 2, 2, 4, 4, ...`: every other value lost and each survivor delivered twice |
| `truncateNotifications` to 1 byte, every 2 | Sizes `4, 1, 4, 1, ...`, each value exactly as sent |
| `truncateNotifications` to 0 bytes, every 2 | Sizes `4, 0, 4, 0, ...`: an empty notification reaches `onCharacteristicChanged` as an empty array |
| `garbageNotifications` every 2 | Every other value is 4 random bytes, delivered exactly as sent |
| `requestMtu` 100 from the peripheral | No callback when it happens; the app's later `requestMtu(247)` reports 100. On 33 Android still sends the app's own exchange, which the peripheral answers with 100; from 34 it sends none |
| `requestConnectionParameters` 100 ms, latency 4, 6 s | The hidden `onConnectionUpdated(80, 4, 600)`, in 1.25 ms and 10 ms units. From 36.1 it is the second such callback: about 150 ms after `connectGatt`, Android moves every new link to its balanced `(40, 0, 500)` first |
| `maxMtu` 23 | `requestMtu(517)` reports 23; a 100-byte notification arrives as 20 bytes |
| Non-connectable advertising | `ScanResult.isConnectable()` is false |

### Where the levels differ

- **A request pending when the link drops, Android 17.**
  Up to 36.1 Android fails a read or write that is still waiting for its answer with 133 before reporting the disconnect.
  On 37.0 that callback never comes, so an app that waits for it before sending the next request waits forever; the disconnect has to end everything pending.
- **The app's MTU exchange, Android 13.**
  After the peripheral has started the exchange, API 33 still sends the app's `requestMtu` to the peripheral, while API 34 and later answer it from the MTU already agreed.
  A peripheral that states one limit both ways gives the app the same answer either way.
- **Android's own connection update, Android 16 QPR2 and later.**
  From 36.1 Android connects with fast parameters and moves the link to its balanced ones shortly afterwards, so an app sees one `onConnectionUpdated` before any the peripheral asks for.

Two platform behaviours the suite ran into, which apps meet too:

- **Beacons and `neverForLocation`.**
  An app that declares `BLUETOOTH_SCAN` with `neverForLocation` never receives the iBeacon fixture in its scan results, although it is on the air: Android filters beacons out for apps that promise not to derive location.
  Declaring location access, and granting background location to an app that scans without an activity, makes it appear.
- **Scan throttling.**
  An app's sixth `startScan` within 30 s fails silently; the suite scans once and reconnects to the devices it found.

## Reading the table

Status codes are as the app receives them: 8 is a connection timeout, 19 a disconnect by the peripheral, 22 a disconnect by the local host, and 133 Android's generic `GATT_ERROR`.
netsim's timing is not a radio's, so durations on the emulator say what happens, not exactly when; a link loss ends after about 3 s whatever supervision timeout was negotiated.
In rare runs a link loss ends at once with status 21 instead: netsim's controller announces a power-off as it closes, and once in a while that notice reaches the central before netsim takes the device off the air.
The suite repeats the loss when that happens, so the row above is the timeout.

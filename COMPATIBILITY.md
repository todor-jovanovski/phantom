# Compatibility

BLE peripheral mode on Android is not universal, and the stacks that do support it disagree with each
other more than the documentation admits. This table records what real devices actually do.

The table is empty because `phantom selftest` is not built yet (see [ROADMAP.md](ROADMAP.md)). Once it is,
running it on your phone and opening a PR with the row it prints is the single most useful contribution you
can make to this repo.

## How to add your device

```bash
adb shell am broadcast -a dev.phantom.SELFTEST
adb logcat -s PhantomSelfTest:I    # prints a markdown row, ready to paste
```

The self-test takes about a minute, needs a second phone or any BLE central for the connection probes, and
does not require root.

## Results

| Device | Android / build | Chipset | Advertiser | Max adv payload | Extended adv | `addService` serialised? | MTU ceiling | Max centrals | Interval honoured |
|---|---|---|---|---|---|---|---|---|---|
| _no rows yet_ | | | | | | | | | |

## Column meanings

| Column | What is being probed |
|---|---|
| **Advertiser** | Does `BluetoothAdapter.getBluetoothLeAdvertiser()` return non-null? On some chipsets it does not, and there is no peripheral mode at all. |
| **Max adv payload** | The largest advertising data the stack accepts before `ADVERTISE_FAILED_DATA_TOO_LARGE` (error code `1`). Nominally 31 bytes. Measured by binary search, because the nominal figure is not always the real one. |
| **Extended adv** | Whether `isLeExtendedAdvertisingSupported()` reports true *and* an extended advertising set actually starts. |
| **`addService` serialised?** | Whether calling `addService()` twice without waiting for `onServiceAdded` silently drops the second service. Expected: yes on every device, but this is the most commonly hit and worst-documented failure in the API, so it is worth having on record. |
| **MTU ceiling** | The largest MTU the stack will agree to when a central requests 517. |
| **Max centrals** | How many simultaneous connections the GATT server accepts before refusing. |
| **Interval honoured** | Whether the requested advertising interval matches the observed one, measured from a second device. Several stacks quietly clamp it. |

## Reading the table

A blank cell means not measured, not "unsupported" — leave it blank rather than guessing. A device that
fails the advertiser probe is still a valuable row: knowing which chipsets have no peripheral mode is
exactly the thing nobody has written down.

# Roadmap

What runs today, what does not yet, and in what order the rest comes.

## Current state

Phantom serves profiles from Bumble, on the Android emulator's netsim radio or any Bumble transport.
It started as an Android app that turned a phone into the peripheral, and moved off it once the emulator gained a simulated radio that Bumble can join.
On a phone, Android's peripheral API could not produce the failures that matter most: a peripheral cannot start the MTU exchange, ask for connection parameters, or make a link fail as a lost one does, and `cancelConnection` often does not drop a link the central opened.
Bumble owns the whole host stack, so every fault in the README is real at the link and ATT layers.

What exists and is tested:

- The profile format and its parser, which reports every problem at once against a JSON path, including the 31-byte advertising budget measured from the bytes that go on the air.
- The five behaviours, scheduled from the subscription with absolute deadlines so a replay keeps its timing.
- Fourteen faults, as rules in a profile or armed at runtime, and the immediate actions of the control surface.
- The control surface, JSON lines over TCP, with an event log that tests read from a cursor.
- `dev.phantom:client`, the Kotlin client, with a build guard against Android dependencies.
- 39 fixtures across SIG services, vendor pseudo-standards and misbehaving devices.
- Record mode, writing a replay profile from a capture.
- Several devices served from one process, each its own netsim device, with one central linked to several at once and a fault on one leaving the others alone.

How it is tested:

- `uv run pytest` runs the peripheral and a Bumble central on an in-process link, covering every fault, behaviour and fixture over real ATT exchanges.
- `./gradlew :client:test` covers the client, and both suites read one contract file of fault JSON.
- `e2e/run.sh` runs an instrumented suite on the emulator that exercises each fault through Android's own Bluetooth stack; its observations fill [COMPATIBILITY.md](COMPATIBILITY.md).
  CI runs it on API 33, 34, 35, 36, 36.1 and 37.0, and each level's answers are asserted, so a level that changes fails the build.

## Not done

1. **Real phones over a dongle.**
   `--transport usb:0` should serve a profile to a real phone through a USB controller Bumble supports, but no test here has run it.
   It needs a dongle on a bench, and then the end-to-end suite run on a Pixel and a Samsung, whose stacks are known to differ.
2. **Record mode against third-party hardware.**
   It is tested against Phantom's own peripherals only.
3. **Publishing the client.**
   `dev.phantom:client` is consumed as a composite build until it is published to a Maven repository.
4. **Publishing the Python package** to PyPI, so `pip install phantom-ble` works without a Git URL.
5. **More of the compatibility table**: real phones once the dongle path is verified, and API 31 and 32, whose emulators have Bluetooth but whose GATT calls the suite does not use yet.

## Decided against

- **A general scripting behaviour.**
  The five behaviours and the fault rules are declarative on purpose; a fixture that provably cannot be expressed with them is the evidence that would change this.
- **A GUI profile editor.**
  The profile is the committed file, reviewed like code.
- **Pairing and bonding simulation.**
  `errorResponse` with `0x05` covers how an app handles a refusal.

## Open questions

- **Timing fidelity under netsim.**
  netsim ends a lost link after about 3 s regardless of the negotiated supervision timeout, and notification delivery jitters.
  Whether that matters for the apps people test is worth learning from use before working around it.

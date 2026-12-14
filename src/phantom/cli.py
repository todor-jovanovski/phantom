from __future__ import annotations

import argparse
import asyncio
import contextlib
import logging
import sys
from pathlib import Path

from bumble.transport import open_transport

from phantom import advertising as ad
from phantom import netsim, parser
from phantom.behaviours import Clock
from phantom.control import ControlServer
from phantom.events import EventLog
from phantom.netsim import NetsimRadio
from phantom.peripheral import Peripheral, create_device
from phantom.profile import Profile
from phantom.recorder import record

DEFAULT_TRANSPORT = "android-netsim"
DEFAULT_CONTROL = "127.0.0.1:8800"


def main(argv: list[str] | None = None) -> int:
    args = _arguments().parse_args(argv)
    logging.basicConfig(
        level=logging.DEBUG if getattr(args, "verbose", False) else logging.WARNING,
        format="%(asctime)s %(name)s %(levelname)s %(message)s",
    )
    return args.command(args)


def _arguments() -> argparse.ArgumentParser:
    root = argparse.ArgumentParser(prog="phantom", description="Misbehaving BLE peripherals defined in JSON.")
    commands = root.add_subparsers(required=True, metavar="command")

    check = commands.add_parser("check", help="validate profiles and show their advertising budget")
    check.add_argument("profiles", nargs="+", type=Path)
    check.set_defaults(command=_check)

    run = commands.add_parser("run", help="serve profiles as peripherals until interrupted")
    run.add_argument("profiles", nargs="+", type=Path)
    run.add_argument(
        "--transport",
        default=DEFAULT_TRANSPORT,
        help=f"a Bumble transport (default {DEFAULT_TRANSPORT}, the Android emulator; usb:0 for a dongle)",
    )
    run.add_argument(
        "--control", default=DEFAULT_CONTROL, metavar="HOST:PORT", help=f"default {DEFAULT_CONTROL}"
    )
    run.add_argument("-v", "--verbose", action="store_true")
    run.set_defaults(command=_run)

    record = commands.add_parser("record", help="capture a real peripheral as a replay profile")
    record.add_argument("target", help="the device's address or advertised name")
    record.add_argument("--transport", required=True, help="a Bumble transport with a radio, such as usb:0")
    record.add_argument("--seconds", type=float, default=30.0, help="how long to record notifications")
    record.add_argument("--out", type=Path, required=True, help="where to write the profile")
    record.add_argument("--name", help="the profile's name (default: the device's)")
    record.add_argument("-v", "--verbose", action="store_true")
    record.set_defaults(command=_record)
    return root


def _check(args: argparse.Namespace) -> int:
    failed = 0
    for path in args.profiles:
        result = parser.parse(path.read_text(encoding="utf-8"))
        for warning in result.warnings:
            print(f"{path}: warning: {warning}")
        if result.profile is None:
            failed += 1
            for error in result.errors:
                print(f"{path}: error: {error}")
            continue
        packets = [ad.advertisement(result.profile.advertising), ad.scan_response(result.profile.advertising)]
        used = ", ".join(f"{p.pointer} {p.used_bytes}/{ad.LEGACY_LIMIT_BYTES} bytes" for p in packets if p)
        print(f"{path}: ok ({used})")
    return 1 if failed else 0


def _run(args: argparse.Namespace) -> int:
    try:
        profiles = [parser.load(path) for path in args.profiles]
    except parser.ProfileError as error:
        print(error, file=sys.stderr)
        return 1
    names = [p.name for p in profiles]
    if len(set(names)) != len(names):
        print(
            "profiles must have distinct names, since control requests address devices by name",
            file=sys.stderr,
        )
        return 1
    is_netsim = args.transport.split(":", 1)[0] == netsim.SCHEME
    if len(profiles) > 1 and not is_netsim:
        print(f"{args.transport} has one controller, so it serves one profile; only android-netsim serves several",
              file=sys.stderr)  # fmt: skip
        return 1
    host, _, port = args.control.rpartition(":")
    if host not in ("127.0.0.1", "localhost", "::1"):
        print(f"phantom: warning: the control port has no authentication, and {host} exposes it beyond this machine",
              file=sys.stderr)  # fmt: skip
    with contextlib.suppress(KeyboardInterrupt):
        asyncio.run(_serve(profiles, args.transport, is_netsim, host, int(port)))
    return 0


async def _serve(profiles: list[Profile], transport: str, is_netsim: bool, host: str, port: int) -> None:
    clock = Clock()
    events = EventLog(clock)
    async with contextlib.AsyncExitStack() as stack:
        peripherals = []
        for profile in profiles:
            opened = await (
                netsim.open_transport(transport, profile.name) if is_netsim else open_transport(transport)
            )
            hci = await stack.enter_async_context(opened)
            device = create_device(profile, hci.source, hci.sink)
            radio = NetsimRadio(profile.name, netsim.instance_of(transport)) if is_netsim else None
            peripheral = Peripheral(profile, device, events, clock, radio)
            await peripheral.start()
            stack.push_async_callback(peripheral.stop)
            peripherals.append(peripheral)
            print(f"phantom: {profile.name} advertising as {peripheral.address} on {transport}", flush=True)
        server = await ControlServer(peripherals, events).start(host, port)
        print(f"phantom: control listening on {host}:{port}", flush=True)
        async with server:
            await server.serve_forever()


def _record(args: argparse.Namespace) -> int:
    recording = asyncio.run(record(args.transport, args.target, args.seconds, args.name))
    args.out.write_text(recording.to_json() + "\n", encoding="utf-8")
    for line in recording.summary:
        print(f"phantom: {line}")
    print(f"phantom: wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

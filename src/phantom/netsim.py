"""Switches a device's Bluetooth radio through netsim, the emulator's radio simulator.

A peripheral cannot lose its own link on purpose: any disconnect it sends is a clean termination the
central sees as one. Silencing the radio instead lets the central's supervision timeout expire, which is
what a device walking out of range or losing power looks like.
"""

from __future__ import annotations

import asyncio
import json
import urllib.request
from pathlib import Path

import grpc.aio
from bumble.transport.android_netsim import (
    find_grpc_port,
    get_ini_dir,
    ini_file_name,
    open_android_netsim_host_transport_with_channel,
)
from bumble.transport.common import Transport

SCHEME = "android-netsim"


class RadioUnavailable(Exception):
    pass


class NetsimRadio:
    def __init__(self, device_name: str, instance: int = 0):
        self.device_name = device_name
        self.instance = instance

    async def set_on(self, on: bool) -> None:
        await asyncio.to_thread(self._patch, on)

    def _patch(self, on: bool) -> None:
        chip = {"kind": "BLUETOOTH", "bt": {"lowEnergy": {"state": on}}}
        body = json.dumps({"device": {"name": self.device_name, "chips": [chip]}}).encode()
        request = urllib.request.Request(f"{self._web_url()}/v1/devices", data=body, method="PATCH")
        with urllib.request.urlopen(request, timeout=5) as response:
            response.read()

    def _web_url(self) -> str:
        ini_dir = get_ini_dir()
        ini = Path(ini_dir) / ini_file_name(self.instance) if ini_dir else None
        if ini is None or not ini.is_file():
            raise RadioUnavailable(f"netsim is not running: no {ini_file_name(self.instance)} in {ini_dir}")
        for line in ini.read_text().splitlines():
            key, _, value = line.partition("=")
            if key.strip() == "web.port" and value.strip().isdigit():
                return f"http://127.0.0.1:{int(value)}"
        raise RadioUnavailable(f"{ini} has no web.port, so netsim's radio cannot be switched")


def instance_of(spec: str) -> int:
    return int(_options(spec).get("instance", "0"))


async def open_transport(spec: str, device_name: str) -> Transport:
    """Connects one device to netsim, as `android-netsim[:<host>:<port>][,instance=<n>]` describes.

    netsim ties each HTTP/2 connection to one device, and gRPC shares one connection between channels to
    the same address unless told otherwise, so without a local subchannel pool a second device in the same
    process would never hear back from its controller.
    """
    options = _options(spec)
    if "name" in options or options.get("mode", "host") != "host":
        raise ValueError(f"{spec}: Phantom names each netsim device after its profile and connects as a host")
    address = next((part for part in _parts(spec) if "=" not in part), "")
    host, _, port = address.rpartition(":")
    port = port or str(find_grpc_port(instance_of(spec)) or "")
    if not port:
        raise RadioUnavailable("netsim is not running: start an emulator with Bluetooth first")
    channel = grpc.aio.insecure_channel(
        f"{host or 'localhost'}:{port}", options=[("grpc.use_local_subchannel_pool", 1)]
    )
    return await open_android_netsim_host_transport_with_channel(channel, {**options, "name": device_name})


def _parts(spec: str) -> list[str]:
    rest = spec.removeprefix(SCHEME).removeprefix(":")
    return [part for part in rest.split(",") if part]


def _options(spec: str) -> dict[str, str]:
    return dict(part.split("=", 1) for part in _parts(spec) if "=" in part)

"""Connects devices to netsim, the Android emulator's radio simulator, and drops them off it.

A peripheral cannot lose its own link on purpose: any disconnect it sends is a clean termination the
central sees as one. Dropping a device's connection to netsim removes its controller from the simulated air,
so the central's supervision timeout expires, which is what a device walking out of range or losing power
looks like. This needs nothing from netsim's control API, which emulator releases serve inconsistently.
"""

from __future__ import annotations

import grpc.aio
from bumble.transport.android_netsim import find_grpc_port, open_android_netsim_host_transport_with_channel
from bumble.transport.common import Transport

SCHEME = "android-netsim"


class RadioUnavailable(Exception):
    pass


class NetsimLink:
    """One device's connection to netsim, which can be dropped and opened again under the same name."""

    def __init__(self, spec: str, device_name: str):
        options = _options(spec)
        if "name" in options or options.get("mode", "host") != "host":
            raise ValueError(
                f"{spec}: Phantom names each netsim device after its profile and connects as a host"
            )
        self.spec = spec
        self.device_name = device_name
        self._transport: Transport | None = None

    async def open(self) -> Transport:
        """Connects as a new controller. netsim ties each HTTP/2 connection to one device, and gRPC shares one
        connection between channels to the same address unless told otherwise, so without a local subchannel
        pool a second device in the same process would never hear back from its controller."""
        options = _options(self.spec)
        address = next((part for part in _parts(self.spec) if "=" not in part), "")
        host, _, port = address.rpartition(":")
        port = port or str(find_grpc_port(int(options.get("instance", "0"))) or "")
        if not port:
            raise RadioUnavailable("netsim is not running: start an emulator with Bluetooth first")
        channel = grpc.aio.insecure_channel(
            f"{host or 'localhost'}:{port}", options=[("grpc.use_local_subchannel_pool", 1)]
        )
        self._transport = await open_android_netsim_host_transport_with_channel(
            channel, {**options, "name": self.device_name}
        )
        return self._transport

    async def close(self) -> None:
        if self._transport is not None:
            transport, self._transport = self._transport, None
            await transport.close()


def _parts(spec: str) -> list[str]:
    rest = spec.removeprefix(SCHEME).removeprefix(":")
    return [part for part in rest.split(",") if part]


def _options(spec: str) -> dict[str, str]:
    return dict(part.split("=", 1) for part in _parts(spec) if "=" in part)

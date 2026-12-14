"""Switches a device's Bluetooth radio through netsim, the emulator's radio simulator.

A peripheral cannot lose its own link on purpose: any disconnect it sends is a clean termination the
central sees as one. Silencing the radio instead lets the central's supervision timeout expire, which is
what a device walking out of range or losing power looks like.
"""

from __future__ import annotations

import grpc
import grpc.aio
from bumble.transport.android_netsim import find_grpc_port, open_android_netsim_host_transport_with_channel
from bumble.transport.common import Transport
from bumble.transport.grpc_protobuf.netsim import common_pb2, model_pb2

SCHEME = "android-netsim"
_PATCH_DEVICE = "/netsim.frontend.FrontendService/PatchDevice"


class RadioUnavailable(Exception):
    pass


class NetsimRadio:
    def __init__(self, device_name: str, instance: int = 0):
        self.device_name = device_name
        self.instance = instance

    async def set_on(self, on: bool) -> None:
        port = find_grpc_port(self.instance)
        if not port:
            raise RadioUnavailable(f"netsim is not running: no gRPC port for instance {self.instance}")
        request = patch_request(self.device_name, on)
        async with grpc.aio.insecure_channel(f"localhost:{port}") as channel:
            patch = channel.unary_unary(_PATCH_DEVICE, request_serializer=None, response_deserializer=None)
            try:
                await patch(request, timeout=5)
            except grpc.aio.AioRpcError as error:
                if error.code() == grpc.StatusCode.UNIMPLEMENTED:
                    raise RadioUnavailable(
                        "netsim is running without its control API; start the emulator with -feature NetsimCliUi"
                    ) from error
                raise RadioUnavailable(
                    f"netsim refused to switch the radio: {error.code().name} {error.details()}"
                ) from error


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


def patch_request(device_name: str, on: bool) -> bytes:
    """A FrontendService.PatchDevice request switching the device's BLE radio.

    PatchDeviceRequest.device is field 2, and its fields are numbered as netsim.model.Device's, so a
    serialised Device is its body; Bumble ships the model protos but not the frontend's.
    """
    chip = model_pb2.Chip(
        kind=common_pb2.ChipKind.BLUETOOTH,
        bt=model_pb2.Chip.Bluetooth(low_energy=model_pb2.Chip.Radio(state=on)),
    )
    fields = model_pb2.Device(name=device_name, chips=[chip]).SerializeToString()
    return b"\x12" + _varint(len(fields)) + fields


def _varint(value: int) -> bytes:
    encoded = bytearray()
    while True:
        byte, value = value & 0x7F, value >> 7
        encoded.append(byte | (0x80 if value else 0))
        if not value:
            return bytes(encoded)

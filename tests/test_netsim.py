import pytest
from bumble.transport.grpc_protobuf.netsim import model_pb2

from phantom import netsim


def test_the_instance_comes_from_the_transport_options():
    assert netsim.instance_of("android-netsim") == 0
    assert netsim.instance_of("android-netsim:localhost:8877,instance=2") == 2


async def test_phantom_names_each_device_itself():
    with pytest.raises(ValueError, match="names each netsim device after its profile"):
        await netsim.open_transport("android-netsim:name=mine", "e2e")


async def test_only_host_mode_is_supported():
    with pytest.raises(ValueError, match="connects as a host"):
        await netsim.open_transport("android-netsim:mode=controller", "e2e")


@pytest.mark.parametrize("on", [True, False])
def test_a_patch_request_names_the_device_and_sets_its_radio(on):
    request = netsim.patch_request("e2e", on)
    assert request[0] == 0x12
    device = model_pb2.Device.FromString(request[2:])
    assert request[1] == len(request) - 2
    assert device.name == "e2e"
    assert device.chips[0].bt.low_energy.state is on
    assert device.chips[0].bt.low_energy.HasField("state")


def test_lengths_over_127_take_two_varint_bytes():
    assert netsim._varint(127) == b"\x7f"
    assert netsim._varint(300) == b"\xac\x02"


@pytest.mark.parametrize("key", ["web.port", "http.port"])
def test_the_http_port_is_read_under_either_name(tmp_path, monkeypatch, key):
    (tmp_path / "netsim.ini").write_text(f"grpc.port=1234\n{key}=7681\n")
    monkeypatch.setattr(netsim, "get_ini_dir", lambda: tmp_path)
    assert netsim.NetsimRadio("e2e")._http_port() == 7681


def test_a_port_that_is_not_a_number_is_not_used(tmp_path, monkeypatch):
    (tmp_path / "netsim.ini").write_text("http.port=80@elsewhere.example\n")
    monkeypatch.setattr(netsim, "get_ini_dir", lambda: tmp_path)
    assert netsim.NetsimRadio("e2e")._http_port() is None

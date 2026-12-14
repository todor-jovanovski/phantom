import pytest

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


def test_a_web_port_that_is_not_a_number_is_not_used(tmp_path, monkeypatch):
    (tmp_path / "netsim.ini").write_text("web.port=80@elsewhere.example\n")
    monkeypatch.setattr(netsim, "get_ini_dir", lambda: tmp_path)
    with pytest.raises(netsim.RadioUnavailable, match="has no web.port"):
        netsim.NetsimRadio("e2e")._web_url()


def test_the_web_url_points_at_the_local_netsim(tmp_path, monkeypatch):
    (tmp_path / "netsim.ini").write_text("grpc.port=1234\nweb.port=7681\n")
    monkeypatch.setattr(netsim, "get_ini_dir", lambda: tmp_path)
    assert netsim.NetsimRadio("e2e")._web_url() == "http://127.0.0.1:7681"

import pytest

from phantom import netsim


def test_phantom_names_each_device_itself():
    with pytest.raises(ValueError, match="names each netsim device after its profile"):
        netsim.NetsimLink("android-netsim:name=mine", "e2e")


def test_only_host_mode_is_supported():
    with pytest.raises(ValueError, match="connects as a host"):
        netsim.NetsimLink("android-netsim:mode=controller", "e2e")


def test_an_address_and_options_are_both_accepted():
    link = netsim.NetsimLink("android-netsim:localhost:8877,instance=2", "e2e")
    assert netsim._options(link.spec) == {"instance": "2"}
    assert netsim._parts(link.spec) == ["localhost:8877", "instance=2"]

import asyncio
import json
from pathlib import Path

import pytest

from phantom.parser import parse
from phantom.uuids import short_form

FIXTURES = sorted((Path(__file__).parent.parent / "fixtures").glob("*/*.json"))


def test_the_library_has_the_families_it_promises():
    families = {path.parent.name for path in FIXTURES}
    assert families == {"sig", "vendor", "misbehaving"}
    assert len(FIXTURES) >= 30


@pytest.mark.parametrize("path", FIXTURES, ids=lambda p: f"{p.parent.name}/{p.stem}")
def test_a_fixture_parses_cleanly_and_is_named_after_its_file(path):
    result = parse(path.read_text())
    assert result.profile is not None, result.errors
    assert result.warnings == []
    assert result.profile.name == path.stem
    assert result.profile.description


def test_fixture_names_are_unique_so_several_can_be_served_at_once():
    names = [json.loads(path.read_text())["name"] for path in FIXTURES]
    assert len(names) == len(set(names))


@pytest.mark.parametrize(
    "path",
    [p for p in FIXTURES if json.loads(p.read_text())["advertise"].get("connectable", True)],
    ids=lambda p: f"{p.parent.name}/{p.stem}",
)
async def test_a_central_can_connect_and_discover_every_service(make_rig, path):
    rig = await make_rig(json.loads(path.read_text()))
    central = await rig.connect()
    if path.stem == "refuses-connections":
        assert await asyncio.wait_for(central.disconnected, 1) == 0x13
        return
    await central.peer.discover_services()
    discovered = {s.uuid.to_hex_str().lower() for s in central.peer.services}
    expected = {short_form(s.uuid).replace("-", "") for s in rig.profile.services}
    assert expected <= discovered


# Bumble's emulated controller reports every advertisement as connectable, so this checks what Phantom asks
# the controller for; the Android end-to-end suite checks what a real stack sees.
async def test_the_beacon_asks_for_non_connectable_advertising_with_its_payload(make_rig):
    rig = await make_rig(
        json.loads((Path(__file__).parent.parent / "fixtures/vendor/ibeacon.json").read_text())
    )
    advertising_set = rig.peripheral.device.legacy_advertising_set
    properties = advertising_set.advertising_parameters.advertising_event_properties
    assert not properties.is_connectable and not properties.is_scannable
    assert bytes.fromhex("1aff4c000215e2c56db5") in advertising_set.advertising_data


async def test_small_mtu_cuts_a_long_notification_to_twenty_bytes(make_rig):
    path = Path(__file__).parent.parent / "fixtures/misbehaving/small-mtu.json"
    rig = await make_rig(json.loads(path.read_text()))
    central = await rig.connect()
    assert await central.peer.request_mtu(517) == 23
    received = await central.subscribe("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    assert await asyncio.wait_for(received.get(), 2) == bytes(20)

"""One central linked to several peripherals at once, served as `phantom run` serves them: one link, one
event log, one control surface."""

import asyncio
import json

import pytest
from bumble.att import ATT_Error

from harness import VALUE, profile_json
from phantom.control import ControlServer


def other_profile():
    profile = profile_json(name="other")
    profile["services"][0]["characteristics"][0]["behaviour"]["values"] = ["aa", "bb"]
    return profile


async def two_links(make_rig, **rig_options):
    rig = await make_rig(**rig_options)
    other = await rig.serve_another(other_profile())
    return rig, other, await rig.connect(), await rig.connect(other)


async def next_value(queue: asyncio.Queue[bytes]) -> bytes:
    return await asyncio.wait_for(queue.get(), 1)


async def test_each_link_carries_its_own_peripherals_notifications(make_rig):
    _, _, first, second = await two_links(make_rig)
    from_first = await first.subscribe(VALUE)
    from_second = await second.subscribe(VALUE)
    assert {await next_value(from_first) for _ in range(3)} == {b"\x01", b"\x02", b"\x03"}
    assert {await next_value(from_second) for _ in range(2)} == {b"\xaa", b"\xbb"}


async def test_a_fault_armed_on_one_peripheral_leaves_the_other_alone(make_rig):
    rig, other, first, second = await two_links(make_rig)
    control = ControlServer([rig.peripheral, other], rig.events)
    fault = {"type": "errorResponse", "on": "read", "status": "0x80"}
    armed = await control.handle(json.dumps({"op": "arm", "device": "rig", "fault": fault}))
    assert armed["ok"], armed

    with pytest.raises(ATT_Error):
        await (await first.characteristic(VALUE)).read_value()
    assert await (await second.characteristic(VALUE)).read_value() == b"\xaa"
    devices = (await control.handle('{"op": "devices"}'))["devices"]
    assert {d["id"]: len(d["faults"]) for d in devices} == {"rig": 1, "other": 0}
    assert all(d["connected"] for d in devices)


async def test_disconnecting_one_peripheral_keeps_the_other_linked_and_notifying(make_rig):
    rig, other, first, second = await two_links(make_rig)
    from_second = await second.subscribe(VALUE)
    await rig.peripheral.disconnect(0x13)
    await asyncio.wait_for(first.disconnected, 1)

    await next_value(from_second)
    assert await next_value(from_second) in (b"\xaa", b"\xbb")
    assert other.connected and not second.disconnected.done()
    assert [e["device"] for e in rig.events_of("disconnected")] == ["rig"]


async def test_a_link_loss_takes_only_its_own_peripheral_off_the_air(make_rig):
    rig, other, _, second = await two_links(make_rig, droppable=True)
    from_second = await second.subscribe(VALUE)
    await rig.peripheral.link_loss(5_000)

    await next_value(from_second)
    assert await next_value(from_second) in (b"\xaa", b"\xbb")
    assert other.connected and not second.disconnected.done()
    assert [(e["device"], e["on"]) for e in rig.events_of("radio")] == [("rig", False)]

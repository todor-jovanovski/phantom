import asyncio
import json

from bumble.att import ATT_Error

from harness import VALUE
from phantom.control import ControlServer


async def control_for(rig):
    return ControlServer([rig.peripheral], rig.events)


async def send(control, **request):
    return await control.handle(json.dumps(request))


async def test_devices_lists_each_peripheral_with_its_faults(make_rig):
    rig = await make_rig(faults=[{"type": "requestMtu", "mtu": 100}])
    response = await send(await control_for(rig), op="devices")
    (device,) = response["devices"]
    assert response["ok"]
    assert device["id"] == "rig" and device["name"] == "Rig" and not device["connected"]
    assert device["faults"] == [
        {"id": 1, "fromProfile": True, "type": "requestMtu", "mtu": 100, "delayMs": 0}
    ]


async def test_arm_validates_a_fault_against_the_device_profile(make_rig):
    control = await control_for(await make_rig())
    response = await send(control, op="arm", fault={"type": "dropNotifications", "characteristic": "rx"})
    assert response == {
        "ok": False,
        "error": 'fault: missing required key "every"; fault.characteristic: "rx" has neither notify nor '
        "indicate, so it never notifies",
    }


async def test_an_armed_fault_takes_effect_and_disarm_removes_it(make_rig):
    rig = await make_rig()
    control = await control_for(rig)
    armed = await send(control, op="arm", fault={"type": "errorResponse", "on": "read", "status": "0x80"})
    central = await rig.connect()
    value = await central.characteristic(VALUE)
    errors = []
    try:
        await value.read_value()
    except ATT_Error as error:
        errors.append(error.error_code)
    assert errors == [0x80]
    assert await send(control, op="disarm", faultId=armed["faultId"]) == {
        "ok": True,
        "disarmed": [armed["faultId"]],
    }
    assert await value.read_value() == b"\x01"


async def test_actions_need_a_connected_central(make_rig):
    control = await control_for(await make_rig())
    response = await send(control, op="disconnect")
    assert response == {"ok": False, "error": '"rig" has no central connected'}


async def test_disconnect_validates_the_reason_and_drops_the_link(make_rig):
    rig = await make_rig()
    control = await control_for(rig)
    central = await rig.connect()
    rejected = await send(control, op="disconnect", reason=8)
    assert rejected["error"].startswith("reason: a peripheral can only disconnect with one of")
    assert await send(control, op="disconnect", reason="0x13") == {"ok": True}
    assert await asyncio.wait_for(central.disconnected, 1) == 0x13


async def test_notify_sends_a_value_to_a_subscribed_central(make_rig):
    rig = await make_rig()
    control = await control_for(rig)
    central = await rig.connect()
    received = await central.subscribe("7e1a0004-5f3b-4c2a-9d6e-0b1c2d3e4f50")
    assert await send(control, op="notify", characteristic="tx", hex="beef") == {"ok": True}
    assert await asyncio.wait_for(received.get(), 1) == b"\xbe\xef"
    unsubscribed = await send(control, op="notify", characteristic="value", hex="01")
    assert unsubscribed == {"ok": False, "error": 'the central has not subscribed to "value"'}


async def test_set_value_changes_what_a_read_returns(make_rig):
    rig = await make_rig()
    control = await control_for(rig)
    central = await rig.connect()
    assert await send(control, op="setValue", characteristic="value", hex="2a") == {"ok": True}
    assert await (await central.characteristic(VALUE)).read_value() == b"\x2a"


async def test_request_mtu_reports_the_negotiated_size(make_rig):
    rig = await make_rig()
    control = await control_for(rig)
    await rig.connect()
    assert await send(control, op="requestMtu", mtu=100) == {"ok": True, "mtu": 100}
    assert (await send(control, op="requestMtu", mtu=1000))["error"] == "mtu: must be in 23..517, was 1000"


async def test_events_continue_from_a_cursor_and_long_poll(make_rig):
    rig = await make_rig()
    control = await control_for(rig)
    first = await send(control, op="events")
    assert [e["type"] for e in first["events"]] == ["advertising"]
    waiting = asyncio.ensure_future(send(control, op="events", since=first["next"], waitMs=2000))
    await asyncio.sleep(0.05)
    assert not waiting.done()
    await rig.connect()
    page = await waiting
    assert page["events"][0]["type"] == "connected"


async def test_the_cursor_marks_the_end_of_the_log(make_rig):
    rig = await make_rig()
    control = await control_for(rig)
    mark = (await send(control, op="cursor"))["next"]
    await rig.connect()
    page = await send(control, op="events", since=mark, waitMs=1000)
    assert [e["type"] for e in page["events"]] == ["connected"]


async def test_bad_requests_are_answered_not_dropped(make_rig):
    control = await control_for(await make_rig())
    assert (await control.handle("not json"))["error"].startswith("not valid JSON")
    assert (await send(control, op="explode"))["error"].startswith('op: unknown value "explode"')
    assert (await send(control, op="devices", extra=1))["error"] == "extra: unknown key"
    assert (await send(control, op="reset", device="nope"))[
        "error"
    ] == 'device: unknown value "nope", expected one of: rig'


async def test_the_server_speaks_json_lines_over_tcp(make_rig):
    rig = await make_rig()
    server = await ControlServer([rig.peripheral], rig.events).start("127.0.0.1", 0)
    port = server.sockets[0].getsockname()[1]
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    writer.write(b'{"op": "devices"}\n\n{"op": "nope"}\n')
    first = json.loads(await reader.readline())
    second = json.loads(await reader.readline())
    assert first["ok"] and first["devices"][0]["id"] == "rig"
    assert not second["ok"]
    writer.close()
    server.close()

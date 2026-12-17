import asyncio
import time

import pytest
from bumble.att import ATT_Error

from harness import RX, TX, VALUE


async def test_a_central_reads_the_value_a_behaviour_starts_from(make_rig):
    rig = await make_rig()
    central = await rig.connect()
    assert await (await central.characteristic(VALUE)).read_value() == b"\x01"


async def test_a_sequence_notifies_in_order_from_subscription(make_rig):
    rig = await make_rig()
    central = await rig.connect()
    received = await central.subscribe(VALUE)
    values = [await asyncio.wait_for(received.get(), 1) for _ in range(4)]
    assert values == [b"\x01", b"\x02", b"\x03", b"\x01"]


async def test_an_echo_repeats_a_write_on_its_target_after_the_delay(make_rig):
    rig = await make_rig()
    central = await rig.connect()
    received = await central.subscribe(TX)
    started = time.monotonic()
    await (await central.characteristic(RX)).write_value(b"\xab\xcd", with_response=True)
    assert await asyncio.wait_for(received.get(), 1) == b"\xab\xcd"
    assert time.monotonic() - started >= 0.03


async def test_a_written_value_is_what_a_later_read_returns(make_rig):
    rig = await make_rig()
    central = await rig.connect()
    value = await central.characteristic(VALUE)
    await value.write_value(b"\x42", with_response=True)
    assert await value.read_value() == b"\x42"


async def test_the_event_log_records_what_the_central_did(make_rig):
    rig = await make_rig()
    central = await rig.connect()
    value = await central.characteristic(VALUE)
    await value.read_value()
    await value.write_value(b"\x07", with_response=False)
    await value.write_value(b"\x08", with_response=True)
    await asyncio.sleep(0.05)

    assert [e["type"] for e in rig.events.since(0).events][:2] == ["advertising", "connected"]
    assert rig.events_of("read") == [rig.events_of("read")[0] | {"characteristic": "value", "hex": "01"}]
    writes = [(e["hex"], e["withResponse"]) for e in rig.events_of("write")]
    assert writes == [("07", False), ("08", True)]


async def test_a_long_value_is_read_whole_and_logged_as_one_read(make_rig):
    rig = await make_rig(
        services=[
            {
                "uuid": "180f",
                "characteristics": [
                    {"uuid": "2a19", "name": "big", "properties": ["read"],
                     "behaviour": {"type": "static", "hex": "ab" * 512}},
                ],
            }
        ],
        advertise={"serviceUuids": ["180f"]},
    )  # fmt: skip
    central = await rig.connect()
    assert await (await central.characteristic("2a19")).read_value() == b"\xab" * 512
    assert len(rig.events_of("read")) == 1


async def test_max_mtu_caps_what_a_central_can_negotiate(make_rig):
    rig = await make_rig(maxMtu=23)
    central = await rig.connect()
    assert await central.peer.request_mtu(517) == 23


async def test_an_error_response_fires_on_every_nth_matching_read(make_rig):
    rig = await make_rig(faults=[{"type": "errorResponse", "on": "read", "characteristic": "value",
                                  "status": "0x80", "every": 2}])  # fmt: skip
    central = await rig.connect()
    value = await central.characteristic(VALUE)
    outcomes = []
    for _ in range(4):
        try:
            await value.read_value()
            outcomes.append("ok")
        except ATT_Error as error:
            outcomes.append(error.error_code)
    assert outcomes == ["ok", 0x80, "ok", 0x80]
    assert [e["fault"]["type"] for e in rig.events_of("fault")] == ["errorResponse", "errorResponse"]


async def test_an_error_response_on_write_rejects_the_value(make_rig):
    rig = await make_rig(faults=[{"type": "errorResponse", "on": "write", "status": 3}])
    central = await rig.connect()
    value = await central.characteristic(VALUE)
    with pytest.raises(ATT_Error) as raised:
        await value.write_value(b"\x09", with_response=True)
    assert raised.value.error_code == 0x03
    assert await value.read_value() == b"\x01"


async def test_a_slow_response_delays_the_answer(make_rig):
    rig = await make_rig(faults=[{"type": "slowResponse", "on": "read", "delayMs": 300}])
    central = await rig.connect()
    value = await central.characteristic(VALUE)
    started = time.monotonic()
    await value.read_value()
    assert time.monotonic() - started >= 0.3


async def test_no_response_leaves_the_request_unanswered(make_rig):
    rig = await make_rig(faults=[{"type": "noResponse", "on": "read"}])
    central = await rig.connect()
    value = await central.characteristic(VALUE)
    with pytest.raises(TimeoutError):
        await asyncio.wait_for(value.read_value(), 0.5)


async def test_disconnect_after_write_drops_the_link_before_the_response(make_rig):
    rig = await make_rig(faults=[{"type": "disconnectAfterWrite", "count": 2, "characteristic": "value"}])
    central = await rig.connect()
    value = await central.characteristic(VALUE)
    await value.write_value(b"\x01", with_response=True)
    second = asyncio.ensure_future(value.write_value(b"\x02", with_response=True))
    assert await asyncio.wait_for(central.disconnected, 2) == 0x13
    await asyncio.wait([second], timeout=1)
    assert second.cancelled() or second.exception() is not None
    assert [e["hex"] for e in rig.events_of("write")] == ["01", "02"]


async def test_writes_to_another_characteristic_do_not_count_towards_disconnect_after_write(make_rig):
    rig = await make_rig(faults=[{"type": "disconnectAfterWrite", "count": 1, "characteristic": "value"}])
    central = await rig.connect()
    await (await central.characteristic(RX)).write_value(b"\x01", with_response=True)
    await (await central.characteristic(RX)).write_value(b"\x02", with_response=True)
    assert not central.disconnected.done()


async def test_refuse_connection_drops_every_central_straight_away(make_rig):
    rig = await make_rig(faults=[{"type": "refuseConnection", "reason": "0x15"}])
    central = await rig.connect()
    assert await asyncio.wait_for(central.disconnected, 1) == 0x15


async def test_a_timed_disconnect_drops_the_link_after_its_delay(make_rig):
    rig = await make_rig(faults=[{"type": "disconnect", "afterMs": 200}])
    central = await rig.connect()
    started = time.monotonic()
    assert await asyncio.wait_for(central.disconnected, 2) == 0x13
    assert time.monotonic() - started >= 0.18


async def test_the_peripheral_can_start_the_mtu_exchange(make_rig):
    rig = await make_rig(faults=[{"type": "requestMtu", "mtu": 100}])
    central = await rig.connect()
    for _ in range(50):
        if central.connection.att_mtu == 100:
            break
        await asyncio.sleep(0.02)
    assert central.connection.att_mtu == 100
    assert [e["mtu"] for e in rig.events_of("mtu")] == [100]


async def test_a_peripheral_that_started_the_exchange_answers_the_centrals_with_the_same_limit(make_rig):
    rig = await make_rig()
    central = await rig.connect()
    assert await rig.peripheral.request_mtu(100) == 100
    assert await central.peer.request_mtu(247) == 100

    await central.connection.disconnect()
    again = await rig.connect()
    assert await again.peer.request_mtu(247) == 247


async def test_notifications_can_be_dropped_duplicated_and_truncated(make_rig):
    rig = await make_rig(
        services=[
            {
                "uuid": "180d",
                "characteristics": [
                    {"uuid": "2a37", "name": "hr", "properties": ["notify"],
                     "behaviour": {"type": "sequence", "values": ["0a0b", "0c0d", "0e0f", "1011"], "stepMs": 20}},
                ],
            }
        ],
        advertise={"serviceUuids": ["180d"]},
        faults=[
            {"type": "dropNotifications", "characteristic": "hr", "every": 2},
            {"type": "duplicateNotifications", "characteristic": "hr", "every": 2},
            {"type": "truncateNotifications", "characteristic": "hr", "toBytes": 1},
        ],
    )  # fmt: skip
    central = await rig.connect()
    received = await central.subscribe("2a37")
    await asyncio.sleep(0.3)
    values = [received.get_nowait() for _ in range(received.qsize())]
    assert values == [b"\x0a", b"\x0e", b"\x0e"]


async def test_stop_notifying_after_a_count_ends_the_stream_but_not_the_link(make_rig):
    rig = await make_rig(faults=[{"type": "stopNotifying", "characteristic": "value", "afterCount": 2}])
    central = await rig.connect()
    received = await central.subscribe(VALUE)
    await asyncio.sleep(0.4)
    assert [received.get_nowait() for _ in range(received.qsize())] == [b"\x01", b"\x02"]
    assert await (await central.characteristic(VALUE)).read_value() is not None
    assert not central.disconnected.done()


async def test_garbage_keeps_the_length_and_is_the_same_on_every_run(make_rig):
    async def run_once() -> list[bytes]:
        rig = await make_rig(faults=[{"type": "garbageNotifications", "characteristic": "value", "seed": 7}])
        central = await rig.connect()
        received = await central.subscribe(VALUE)
        return [await asyncio.wait_for(received.get(), 1) for _ in range(3)]

    first = await run_once()
    assert [len(v) for v in first] == [1, 1, 1]
    assert first != [b"\x01", b"\x02", b"\x03"]
    assert await run_once() == first


async def test_a_fault_armed_mid_connection_counts_from_its_arming(make_rig):
    from phantom.faults import DisconnectAfterWrite

    rig = await make_rig()
    central = await rig.connect()
    value = await central.characteristic(VALUE)
    for byte in range(3):
        await value.write_value(bytes([byte]), with_response=True)
    rig.peripheral.arm(DisconnectAfterWrite(count=2))
    await value.write_value(b"\x10", with_response=True)
    assert not central.disconnected.done()
    asyncio.ensure_future(value.write_value(b"\x11", with_response=True))
    assert await asyncio.wait_for(central.disconnected, 2) == 0x13


async def test_disarm_removes_runtime_faults_and_keeps_the_profiles_own(make_rig):
    from phantom.faults import SlowResponse

    rig = await make_rig(faults=[{"type": "slowResponse", "on": "read", "delayMs": 10}])
    armed = rig.peripheral.arm(SlowResponse("read", 20))
    assert rig.peripheral.disarm(None) == [armed.id]
    assert [f["id"] for f in rig.peripheral.describe()["faults"]] == [1]


async def test_link_loss_needs_a_radio_that_can_be_silenced(make_rig):
    from phantom.peripheral import PhantomError

    rig = await make_rig()
    await rig.connect()
    with pytest.raises(PhantomError, match="android-netsim"):
        await rig.peripheral.link_loss(1000)


async def test_a_link_loss_reports_a_timeout_and_the_device_comes_back(make_rig):
    rig = await make_rig(droppable=True)
    await rig.connect()
    await rig.peripheral.link_loss(150)
    assert [e["reason"] for e in rig.events_of("disconnected")] == [0x08]
    assert not rig.peripheral.connected

    await asyncio.sleep(0.3)
    assert rig.handle.opened == 2
    assert [e["on"] for e in rig.events_of("radio")] == [False, True]
    again = await rig.connect_from_another_central()
    assert await (await again.characteristic(VALUE)).read_value() == b"\x01"


async def test_a_link_loss_sends_nothing_to_the_controller_that_is_gone(make_rig, caplog):
    rig = await make_rig(droppable=True)
    await rig.connect()
    await rig.peripheral.link_loss(5_000)
    await asyncio.sleep(1.0)
    assert [r.getMessage() for r in caplog.records if r.levelname in ("ERROR", "WARNING")] == []


async def test_a_link_cannot_be_lost_twice_at_once(make_rig):
    from phantom.peripheral import PhantomError

    rig = await make_rig(droppable=True)
    await rig.peripheral.link_loss(10_000)
    with pytest.raises(PhantomError, match="already lost its link"):
        await rig.peripheral.link_loss(10_000)


async def test_reset_brings_back_a_lost_link_at_once(make_rig):
    rig = await make_rig(droppable=True)
    await rig.peripheral.link_loss(60_000)
    await rig.peripheral.reset()
    assert rig.handle.opened == 2
    assert await rig.connect_from_another_central() is not None


async def test_a_timed_link_loss_fault_takes_the_device_off_the_air(make_rig):
    rig = await make_rig(droppable=True, faults=[{"type": "linkLoss", "afterMs": 50, "durationMs": 100}])
    await rig.connect()
    await asyncio.sleep(0.4)
    assert [
        e["type"] for e in rig.events.since(0).events if e["type"] in ("fault", "disconnected", "radio")
    ] == [
        "fault",
        "disconnected",
        "radio",
        "radio",
    ]


async def test_a_behaviour_restarts_from_its_first_value_on_resubscription(make_rig):
    rig = await make_rig()
    central = await rig.connect()
    value = await central.characteristic(VALUE)
    received = await central.subscribe(VALUE)
    await asyncio.wait_for(received.get(), 1)
    await asyncio.wait_for(received.get(), 1)
    await value.unsubscribe()
    await asyncio.sleep(0.05)
    again: asyncio.Queue[bytes] = asyncio.Queue()
    await value.subscribe(again.put_nowait)
    assert await asyncio.wait_for(again.get(), 1) == b"\x01"


async def test_after_a_disconnection_the_peripheral_advertises_again(make_rig):
    rig = await make_rig()
    central = await rig.connect()
    await central.connection.disconnect()
    await asyncio.sleep(0.1)
    again = await rig.connect()
    assert await (await again.characteristic(VALUE)).read_value() == b"\x01"

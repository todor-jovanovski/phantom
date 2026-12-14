import asyncio

from phantom.behaviours import Clock
from phantom.events import EventLog


def test_events_are_numbered_and_read_from_a_cursor():
    log = EventLog(Clock())
    log.emit("a", "connected")
    log.emit("b", "connected")
    log.emit("a", "write", hex="01")
    page = log.since(1)
    assert [(e["seq"], e["device"]) for e in page.events] == [(1, "b"), (2, "a")]
    assert page.next == 3
    assert log.since(0, device="a").next == 3


def test_none_values_are_left_out_of_an_event():
    event = EventLog(Clock()).emit("a", "notified", slipMs=None, hex="01")
    assert "slipMs" not in event and event["hex"] == "01"


def test_events_beyond_capacity_are_dropped_and_counted():
    log = EventLog(Clock(), capacity=3)
    for _ in range(5):
        log.emit("a", "tick")
    page = log.since(0)
    assert [e["seq"] for e in page.events] == [2, 3, 4]
    assert page.dropped == 2


async def test_wait_returns_as_soon_as_an_event_arrives():
    log = EventLog(Clock())

    async def later():
        await asyncio.sleep(0.05)
        log.emit("a", "connected")

    asyncio.ensure_future(later())
    page = await log.wait(0, None, 2000)
    assert [e["type"] for e in page.events] == ["connected"]


async def test_wait_times_out_with_nothing():
    page = await EventLog(Clock()).wait(0, None, 50)
    assert page.events == [] and page.next == 0

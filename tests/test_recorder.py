import itertools
import json

from phantom import advertising as ad
from phantom.parser import parse
from phantom.recorder import Advertised, capture

HEART_RATE = {
    "name": "hr-sensor",
    "advertise": {"serviceUuids": ["180d"], "localName": "Polar H10", "includeName": True,
                  "manufacturerData": {"id": 107, "hex": "0102"}},
    "maxMtu": 100,
    "services": [
        {
            "uuid": "180d",
            "characteristics": [
                {"uuid": "2a37", "name": "hr", "properties": ["notify"],
                 "behaviour": {"type": "replay", "frames": [{"atMs": 0, "hex": "0048"}, {"atMs": 60, "hex": "004a"},
                                                            {"atMs": 120, "hex": "004c"}]}},
                {"uuid": "2a38", "name": "location", "properties": ["read"],
                 "behaviour": {"type": "static", "hex": "01"}},
            ],
        }
    ],
}  # fmt: skip


async def recorded(make_rig, profile, seconds=0.4):
    rig = await make_rig(profile)
    advertised = Advertised()
    advertised.merge(ad.advertisement(rig.profile.advertising).to_bytes(), scan_response=False)
    central = await rig.connect()
    return await capture(central.connection, advertised, seconds, None)


async def test_a_recording_is_a_profile_that_replays_what_was_captured(make_rig):
    recording = await recorded(make_rig, HEART_RATE)
    result = parse(recording.to_json())
    assert result.profile is not None, result.errors
    profile = result.profile

    assert profile.name == "Polar H10"
    assert profile.advertising.local_name == "Polar H10"
    assert profile.advertising.payload.manufacturer_data.company_id == 107
    assert profile.max_mtu == 100
    characteristics = {c.name: c for c in profile.characteristics}
    assert set(characteristics) == {"heartRateMeasurement", "bodySensorLocation"}
    assert characteristics["bodySensorLocation"].behaviour.value == b"\x01"
    frames = characteristics["heartRateMeasurement"].behaviour.frames
    assert [f.value for f in frames] == [b"\x00\x48", b"\x00\x4a", b"\x00\x4c"]
    gaps = [later.at_ms - earlier.at_ms for earlier, later in itertools.pairwise(frames)]
    assert all(40 <= gap <= 120 for gap in gaps), gaps


async def test_the_stack_services_are_left_to_the_replaying_peripheral(make_rig):
    recording = await recorded(make_rig, HEART_RATE, seconds=0.05)
    assert [s["uuid"] for s in recording.profile["services"]] == ["180d"]


async def test_the_summary_says_why_recording_ended_and_what_was_negotiated(make_rig):
    recording = await recorded(make_rig, HEART_RATE, seconds=0.3)
    assert recording.summary[0] == "recorded until 0.3 s elapsed"
    assert recording.summary[1].startswith("negotiated MTU 100")
    assert recording.summary[2] == "heartRateMeasurement: 3 notifications"


def test_advertised_data_is_merged_from_the_advertisement_and_scan_response():
    advertised = Advertised()
    advertised.merge(bytes.fromhex("020106" + "03030d18"), scan_response=False)
    advertised.merge(bytes([5, 0x09]) + b"Band", scan_response=True)
    assert [str(u) for u in advertised.service_uuids] == ["0000180d-0000-1000-8000-00805f9b34fb"]
    assert (advertised.name, advertised.name_in_scan_response) == ("Band", True)
    assert json.dumps(advertised.manufacturer_data) == "null"

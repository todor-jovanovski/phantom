from uuid import UUID

from phantom import advertising as ad
from phantom.profile import Advertising, AdvertisingPayload, ManufacturerData
from phantom.uuids import encoded_size, parse_uuid, short_form

NUS = parse_uuid("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
HEART_RATE = parse_uuid("180d")
BATTERY = parse_uuid("180f")


def advertising(payload=None, scan_response=None, local_name=None, connectable=True):
    return Advertising(payload or AdvertisingPayload(), scan_response, local_name, 100, connectable)


def test_short_and_full_forms_of_an_adopted_uuid_are_the_same_uuid():
    assert parse_uuid("180d") == UUID("0000180d-0000-1000-8000-00805f9b34fb")
    assert parse_uuid("0000180D-0000-1000-8000-00805F9B34FB") == parse_uuid("180d")
    assert parse_uuid("12345678") == UUID("12345678-0000-1000-8000-00805f9b34fb")
    assert parse_uuid("180") is None


def test_adopted_uuids_travel_compressed():
    assert encoded_size(HEART_RATE) == 2
    assert encoded_size(parse_uuid("12345678")) == 4
    assert encoded_size(NUS) == 16
    assert short_form(HEART_RATE) == "180d"


def test_the_advertisement_is_the_bytes_the_budget_measures():
    packet = ad.advertisement(advertising(AdvertisingPayload((HEART_RATE, BATTERY))))
    assert packet.to_bytes() == bytes.fromhex("020106" + "05030d180f18")
    assert packet.used_bytes == 9


def test_a_128_bit_uuid_goes_little_endian_and_costs_18_bytes():
    packet = ad.advertisement(advertising(AdvertisingPayload((NUS,))))
    assert packet.to_bytes()[3:] == bytes([17, 0x07]) + NUS.bytes[::-1]
    assert packet.used_bytes == 3 + 18


def test_uuids_of_each_size_share_one_list():
    packet = ad.advertisement(advertising(AdvertisingPayload((NUS, HEART_RATE, BATTERY))))
    assert [s.field for s in packet.structures] == [
        "flags",
        "serviceUuids (2 x 16-bit)",
        "serviceUuids (1 x 128-bit)",
    ]


def test_name_tx_power_and_manufacturer_data_are_encoded():
    payload = AdvertisingPayload((), True, True, ManufacturerData(0x0059, b"\x01\x02"))
    packet = ad.advertisement(advertising(payload, local_name="Né"))
    assert packet.to_bytes() == bytes.fromhex("020106" + "020a00" + "0409" + "4ec3a9" + "05ff59000102")


def test_the_name_costs_its_utf8_length_not_its_character_count():
    payload = AdvertisingPayload(include_name=True)
    assert ad.advertisement(advertising(payload, local_name="Né")).used_bytes == 3 + 2 + 3


def test_the_scan_response_has_its_own_budget_and_no_flags():
    scan_response = AdvertisingPayload(include_name=True)
    packet = ad.scan_response(advertising(AdvertisingPayload((NUS,)), scan_response, "Sensor"))
    assert packet.to_bytes() == bytes([7, 0x09]) + b"Sensor"
    assert ad.scan_response(advertising()) is None


def test_an_advertisement_that_fits_exactly_has_no_errors():
    name = "x" * 26  # 3 flags + 2 header + 26 = 31
    assert ad.budget_errors(advertising(AdvertisingPayload(include_name=True), local_name=name)) == []
    over = ad.budget_errors(advertising(AdvertisingPayload(include_name=True), local_name=name + "y"))
    assert [e.pointer for e in over] == ["advertise"]


def test_each_packet_over_budget_is_reported_against_its_own_key():
    long_name = "n" * 40
    errors = ad.budget_errors(
        advertising(AdvertisingPayload(include_name=True), AdvertisingPayload(include_name=True), long_name)
    )
    assert [e.pointer for e in errors] == ["advertise", "advertise.scanResponse"]

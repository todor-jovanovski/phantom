import json
from uuid import UUID

import pytest

from harness import profile_json
from phantom.faults import DisconnectAfterWrite, ErrorResponse, RequestConnectionParameters, StopNotifying
from phantom.parser import parse
from phantom.profile import (
    Counter,
    Echo,
    Encoding,
    Generator,
    Random,
    Replay,
    Sequence,
    Sine,
    Static,
    initial_value,
)

NUS = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"


def errors_of(profile) -> list[str]:
    result = parse(json.dumps(profile))
    assert result.profile is None, "expected the profile to be rejected"
    return [str(error) for error in result.errors]


def parsed(profile):
    result = parse(json.dumps(profile))
    assert result.profile is not None, result.errors
    return result.profile


def single(behaviour=None, properties=("read", "notify"), **extra):
    characteristic = {"uuid": "2a19", "name": "c", "properties": list(properties), **extra}
    if behaviour is not None:
        characteristic["behaviour"] = behaviour
    return profile_json(
        advertise={"serviceUuids": ["180f"]},
        services=[{"uuid": "180f", "characteristics": [characteristic]}],
    )


def test_parses_advertising_services_and_behaviours():
    profile = parsed(profile_json())
    assert profile.name == "rig"
    assert profile.advertising.local_name == "Rig"
    assert profile.advertising.interval_ms == 100
    assert profile.advertising.connectable
    assert [c.name for c in profile.characteristics] == ["value", "rx", "tx"]
    assert profile.characteristic("rx").behaviour == Echo("tx", 30)
    assert profile.max_mtu == 517
    assert profile.faults == ()


def test_the_device_name_is_the_local_name_or_else_the_profile_name():
    assert parsed(profile_json()).device_name == "Rig"
    unnamed = profile_json(advertise={"serviceUuids": [NUS]})
    assert parsed(unnamed).device_name == "rig"


def test_an_adopted_uuid_in_short_form_expands_to_its_full_value():
    assert parsed(single()).services[0].uuid == UUID("0000180f-0000-1000-8000-00805f9b34fb")


def test_permissions_are_derived_from_properties_when_absent():
    profile = parsed(single(properties=["read", "writeNoResponse", "notify"]))
    assert profile.characteristic("c").permissions == {"read", "write"}


def test_a_characteristic_without_a_behaviour_serves_empty_bytes():
    assert parsed(single()).characteristic("c").behaviour == Static(b"")


def test_a_behaviour_supplies_the_value_served_before_its_first_tick():
    sequence = {"type": "sequence", "values": ["64", "3f"], "stepMs": 1000}
    generator = {"type": "generator", "shape": "counter", "encoding": "int16le", "stepMs": 10, "amplitude": 5}
    assert initial_value(parsed(single(sequence)).characteristic("c").behaviour) == b"\x64"
    assert initial_value(parsed(single(generator)).characteristic("c").behaviour) == b"\x00\x00"


def test_a_generator_keeps_its_shape_encoding_and_default_offset():
    behaviour = {"type": "generator", "shape": "sine", "periodMs": 1000, "encoding": "int16le", "stepMs": 50,
                 "amplitude": 2048}  # fmt: skip
    assert parsed(single(behaviour)).characteristic("c").behaviour == Generator(
        Sine(1000), Encoding.INT16LE, 50, 2048.0, 0.0
    )


def test_a_counter_rejects_the_period_a_waveform_would_need():
    behaviour = {"type": "generator", "shape": "counter", "periodMs": 1000, "encoding": "uint8", "stepMs": 10,
                 "amplitude": 10}  # fmt: skip
    assert errors_of(single(behaviour)) == ["services[0].characteristics[0].behaviour.periodMs: unknown key"]


def test_a_random_generator_is_seeded_by_default_and_keeps_an_explicit_seed():
    behaviour = {"type": "generator", "shape": "random", "encoding": "uint8", "stepMs": 10, "amplitude": 10,
                 "offset": 100}  # fmt: skip
    assert parsed(single(behaviour)).characteristic("c").behaviour.shape == Random(0)
    assert parsed(single(behaviour | {"seed": 42})).characteristic("c").behaviour.shape == Random(42)


def test_a_generator_that_overflows_its_encoding_is_rejected():
    behaviour = {"type": "generator", "shape": "sine", "periodMs": 100, "encoding": "int16le", "stepMs": 10,
                 "amplitude": 40000}  # fmt: skip
    (error,) = errors_of(single(behaviour))
    assert error.startswith("services[0].characteristics[0].behaviour.amplitude: a sine of amplitude 40000")
    assert "does not fit int16le (-32768..32767)" in error


def test_a_counter_pushed_past_its_encoding_by_its_offset_is_rejected():
    behaviour = {"type": "generator", "shape": "counter", "encoding": "uint8", "stepMs": 10, "amplitude": 100,
                 "offset": 200}  # fmt: skip
    assert "reaches 200..299" in errors_of(single(behaviour))[0]


def test_a_generator_amplitude_must_be_positive():
    behaviour = {"type": "generator", "shape": "counter", "encoding": "uint8", "stepMs": 10, "amplitude": 0}
    assert errors_of(single(behaviour)) == [
        "services[0].characteristics[0].behaviour.amplitude: must be positive, was 0"
    ]


def test_a_replay_keeps_its_frames_in_order():
    behaviour = {"type": "replay", "frames": [{"atMs": 0, "hex": "01"}, {"atMs": 20, "hex": "02"}]}
    replay = parsed(single(behaviour)).characteristic("c").behaviour
    assert isinstance(replay, Replay)
    assert [(f.at_ms, f.value) for f in replay.frames] == [(0, b"\x01"), (20, b"\x02")]
    assert not replay.loop


def test_replay_frames_that_go_backwards_are_rejected_rather_than_sorted():
    behaviour = {"type": "replay", "frames": [{"atMs": 50, "hex": "01"}, {"atMs": 20, "hex": "02"}]}
    assert errors_of(single(behaviour)) == [
        "services[0].characteristics[0].behaviour.frames[1].atMs: frames must be ordered by time, 20 follows 50"
    ]


def test_a_looping_replay_needs_a_period_after_its_last_frame():
    frames = [{"atMs": 0, "hex": "01"}, {"atMs": 100, "hex": "02"}]
    missing = errors_of(single({"type": "replay", "frames": frames, "loop": True}))
    assert missing == [('services[0].characteristics[0].behaviour: a looping replay needs "periodMs", the length '
                       "of one cycle")]  # fmt: skip
    too_short = errors_of(single({"type": "replay", "frames": frames, "loop": True, "periodMs": 100}))
    assert "must be after the last frame (100 ms)" in too_short[0]
    looped = parsed(single({"type": "replay", "frames": frames, "loop": True, "periodMs": 150}))
    assert looped.characteristic("c").behaviour.period_ms == 150


def test_a_period_on_a_replay_that_does_not_loop_is_rejected():
    behaviour = {"type": "replay", "frames": [{"atMs": 0, "hex": "01"}], "periodMs": 100}
    assert 'only a replay with "loop": true has a period' in errors_of(single(behaviour))[0]


def test_an_advertised_service_that_is_not_served_is_a_warning():
    profile = profile_json(advertise={"serviceUuids": ["180d"]})
    result = parse(json.dumps(profile))
    assert result.profile is not None
    assert [w.pointer for w in result.warnings] == ["advertise.serviceUuids"]


def test_malformed_json_is_reported_rather_than_raised():
    result = parse("{")
    assert result.profile is None
    assert str(result.errors[0]).startswith("(root): not valid JSON")


def test_a_duplicate_key_is_rejected_because_json_would_keep_only_the_last():
    text = json.dumps(profile_json()).replace('"name": "rig"', '"name": "rig", "name": "other"')
    assert [str(e) for e in parse(text).errors] == ["name: duplicate key, of which JSON keeps only the last"]


def test_a_missing_required_key_names_the_object_that_lacks_it():
    profile = profile_json()
    del profile["services"][0]["characteristics"][0]["uuid"]
    assert errors_of(profile) == ['services[0].characteristics[0]: missing required key "uuid"']


def test_an_unknown_key_is_rejected_rather_than_ignored():
    assert errors_of(profile_json(colour="blue")) == ["colour: unknown key"]
    behaviour = {"type": "static", "hex": "01", "loop": True}
    assert errors_of(single(behaviour)) == ["services[0].characteristics[0].behaviour.loop: unknown key"]


def test_a_value_of_the_wrong_type_says_what_was_expected_and_found():
    assert errors_of(profile_json(name=7)) == ["name: expected a string, found 7"]
    assert errors_of(profile_json(maxMtu=True)) == ["maxMtu: expected a whole number, found true"]


def test_a_malformed_uuid_is_rejected_with_the_value_that_failed():
    profile = single()
    profile["services"][0]["uuid"] = "180x"
    assert errors_of(profile) == [('services[0].uuid: "180x" is not a UUID: expected 8-4-4-4-12 hex digits, or 4 '
                                  "or 8 for an adopted one")]  # fmt: skip


def test_hex_with_an_odd_number_of_digits_is_rejected():
    assert "is not hex" in errors_of(single({"type": "static", "hex": "abc"}))[0]


def test_an_unknown_property_lists_the_ones_that_exist():
    (error,) = errors_of(single(properties=["read", "teleport"]))
    assert error.startswith(
        'services[0].characteristics[0].properties[1]: unknown value "teleport", expected one'
    )


def test_an_encrypted_permission_is_rejected_with_the_alternative():
    (error,) = errors_of(single(permissions=["readEncrypted"]))
    assert "needs bonding" in error and "errorResponse" in error


def test_properties_and_permissions_must_agree():
    assert errors_of(single(properties=["read"], permissions=["write"])) == [
        'services[0].characteristics[0].permissions: the read property needs the "read" permission'
    ]
    assert errors_of(single(properties=["write"], permissions=["read"])) == [
        'services[0].characteristics[0].permissions: a write property needs the "write" permission'
    ]


def test_two_characteristics_cannot_share_a_name():
    profile = profile_json()
    profile["services"][0]["characteristics"][2]["name"] = "rx"
    assert errors_of(profile)[0].startswith('services[0].characteristics[2].name: "rx" is already used')


def test_echo_targets_must_exist_and_notify():
    profile = profile_json()
    profile["services"][0]["characteristics"][1]["behaviour"]["toCharacteristic"] = "nowhere"
    assert errors_of(profile) == [
        'services[0].characteristics[1].behaviour.toCharacteristic: no characteristic named "nowhere"'
    ]
    profile["services"][0]["characteristics"][2]["properties"] = ["read"]
    profile["services"][0]["characteristics"][1]["behaviour"]["toCharacteristic"] = "tx"
    assert "has neither notify nor indicate" in errors_of(profile)[0]


def test_a_loopback_characteristic_can_echo_to_itself():
    profile = profile_json()
    profile["services"][0]["characteristics"][0]["behaviour"] = {"type": "echo", "toCharacteristic": "value"}
    assert parsed(profile).characteristic("value").behaviour == Echo("value", 0)


def test_a_description_is_kept_for_people_reading_a_fixture():
    assert (
        parsed(profile_json(description="A sensor that drops off")).description == "A sensor that drops off"
    )
    assert parsed(profile_json()).description is None


def test_an_echo_needs_a_write_property_to_be_triggered():
    profile = profile_json()
    profile["services"][0]["characteristics"][1]["properties"] = ["read"]
    assert errors_of(profile) == [
        (
            "services[0].characteristics[1].properties: an echo repeats writes, so its characteristic needs a "
            "write property"
        )
    ]


def test_an_unknown_behaviour_type_lists_the_five_that_exist():
    assert errors_of(single({"type": "script"})) == [
        (
            'services[0].characteristics[0].behaviour.type: unknown value "script", expected one of: static, '
            "sequence, generator, echo, replay"
        )
    ]


def test_empty_services_and_characteristics_are_rejected():
    assert errors_of(profile_json(services=[])) == [
        "services: a connectable profile must declare at least one service"
    ]
    profile = profile_json()
    profile["services"][0]["characteristics"] = []
    assert errors_of(profile) == [
        "services[0].characteristics: a service must declare at least one characteristic"
    ]
    assert errors_of(single(properties=[])) == [
        "services[0].characteristics[0].properties: a characteristic needs at least one property"
    ]


def test_a_beacon_that_is_not_connectable_needs_no_services():
    beacon = {"name": "beacon", "advertise": {"connectable": False,
              "manufacturerData": {"id": 76, "hex": "0215" + "00" * 21}}}  # fmt: skip
    profile = parsed(beacon)
    assert profile.services == ()
    assert not profile.advertising.connectable


def test_the_advertising_interval_must_be_one_the_spec_allows():
    assert errors_of(profile_json(advertise={"intervalMs": 10})) == [
        "advertise.intervalMs: must be in 20..10240, was 10"
    ]


def test_including_the_name_needs_a_name_to_include():
    assert errors_of(profile_json(advertise={"includeName": True})) == [
        'advertise.includeName: needs "advertise.localName", the name to include'
    ]


def test_a_company_identifier_outside_sixteen_bits_is_rejected():
    profile = profile_json(advertise={"manufacturerData": {"id": 70000, "hex": "01"}})
    assert errors_of(profile) == ["advertise.manufacturerData.id: must be in 0..65535, was 70000"]


def test_a_blank_name_is_rejected():
    assert errors_of(profile_json(name="  ")) == ["name: must not be blank"]


def test_max_mtu_is_bounded_by_what_att_allows():
    assert errors_of(profile_json(maxMtu=20)) == ["maxMtu: must be in 23..517, was 20"]
    assert parsed(profile_json(maxMtu=23)).max_mtu == 23


def test_an_over_budget_advertisement_is_rejected_with_a_breakdown():
    advertise = {"serviceUuids": [NUS], "localName": "A rather long device name", "includeName": True}
    (error,) = errors_of(profile_json(advertise=advertise))
    assert error.startswith("advertise: over the 31-byte budget by 17")
    assert "serviceUuids (1 x 128-bit): 18 bytes (2 header + 16)" in error
    assert "includeName: 27 bytes (2 header + 25)" in error
    assert "total: 48 of 31" in error


def test_every_independent_problem_is_reported_in_one_pass():
    profile = profile_json(name="", advertise={"intervalMs": 0}, colour=1)
    profile["services"][0]["characteristics"][0]["properties"] = ["fly"]
    pointers = [e.split(":")[0] for e in errors_of(profile)]
    assert set(pointers) == {
        "name",
        "advertise.intervalMs",
        "colour",
        "services[0].characteristics[0].properties[0]",
    }


class TestFaults:
    def faults(self, *rules):
        return parsed(profile_json(faults=list(rules))).faults

    def fault_errors(self, *rules):
        return errors_of(profile_json(faults=list(rules)))

    def test_faults_parse_into_rules_with_their_defaults(self):
        assert self.faults(
            {"type": "errorResponse", "on": "read", "status": "0x0e"},
            {"type": "disconnectAfterWrite", "count": 3},
            {"type": "stopNotifying", "characteristic": "value", "afterMs": 30000},
            {"type": "requestConnectionParameters", "intervalMs": 50, "latency": 4, "timeoutMs": 6000},
        ) == (
            ErrorResponse("read", 0x0E),
            DisconnectAfterWrite(3),
            StopNotifying("value", after_ms=30000),
            RequestConnectionParameters(50.0, 4, 6000),
        )

    def test_an_unknown_fault_type_lists_the_ones_that_exist(self):
        (error,) = self.fault_errors({"type": "explode"})
        assert error.startswith('faults[0].type: unknown value "explode", expected one of: errorResponse')

    def test_a_fault_on_an_unknown_characteristic_lists_the_names(self):
        assert self.fault_errors({"type": "dropNotifications", "characteristic": "hr", "every": 2}) == [
            'faults[0].characteristic: unknown value "hr", expected one of: value, rx, tx'
        ]

    def test_a_fault_needs_its_characteristic_to_support_the_operation(self):
        assert self.fault_errors({"type": "dropNotifications", "characteristic": "rx", "every": 2}) == [
            'faults[0].characteristic: "rx" has neither notify nor indicate, so it never notifies'
        ]
        assert self.fault_errors(
            {"type": "errorResponse", "on": "read", "characteristic": "rx", "status": 1}
        ) == ['faults[0].characteristic: "rx" has no read property, so a central never reads it']
        assert self.fault_errors({"type": "disconnectAfterWrite", "count": 1, "characteristic": "tx"}) == [
            'faults[0].characteristic: "tx" has no write property, so a central never writes it'
        ]

    def test_a_disconnect_reason_must_be_one_hci_disconnect_accepts(self):
        (error,) = self.fault_errors({"type": "refuseConnection", "reason": "0x08"})
        assert error.startswith("faults[0].reason: a peripheral can only disconnect with one of: 0x05")

    def test_stop_notifying_takes_a_time_or_a_count_not_both(self):
        assert self.fault_errors(
            {"type": "stopNotifying", "characteristic": "value", "afterMs": 1, "afterCount": 1}
        ) == ['faults[0]: give "afterMs" or "afterCount", not both']

    def test_connection_parameters_must_satisfy_the_spec(self):
        (interval,) = self.fault_errors(
            {"type": "requestConnectionParameters", "intervalMs": 8, "latency": 0, "timeoutMs": 1000}
        )
        assert interval == "faults[0].intervalMs: must be a multiple of 1.25 in 7.5..4000, was 8.0"
        (timeout,) = self.fault_errors(
            {"type": "requestConnectionParameters", "intervalMs": 100, "latency": 9, "timeoutMs": 1000}
        )
        assert timeout == "faults[0].timeoutMs: must exceed (1 + latency) x interval x 2 = 2000 ms"

    def test_request_mtu_is_bounded_by_att(self):
        assert self.fault_errors({"type": "requestMtu", "mtu": 600}) == [
            "faults[0].mtu: must be in 23..517, was 600"
        ]

    def test_fault_keys_are_checked_like_any_other(self):
        assert self.fault_errors({"type": "slowResponse", "on": "read", "delayMs": 5, "dealyMs": 5}) == [
            "faults[0].dealyMs: unknown key"
        ]


@pytest.mark.parametrize(
    ("behaviour", "expected"),
    [
        ({"type": "sequence", "values": ["01"], "stepMs": 5, "loop": True}, Sequence((b"\x01",), 5, True)),
        (
            {"type": "generator", "shape": "counter", "encoding": "uint8", "stepMs": 5, "amplitude": 9},
            Generator(Counter(), Encoding.UINT8, 5, 9.0, 0.0),
        ),
    ],
)
def test_behaviours_parse_to_their_specs(behaviour, expected):
    assert parsed(single(behaviour)).characteristic("c").behaviour == expected

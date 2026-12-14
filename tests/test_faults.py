from phantom.faults import (
    ArmedFault,
    ConnectionFaults,
    Disconnect,
    DisconnectAfterWrite,
    DropNotifications,
    DuplicateNotifications,
    ErrorResponse,
    GarbageNotifications,
    LinkLoss,
    NoResponse,
    RefuseConnection,
    RequestMtu,
    SlowResponse,
    StopNotifying,
    describe,
)


class FakeClock:
    def __init__(self):
        self.now = 0

    def __call__(self):
        return self.now


def connection(*rules, clock=None):
    armed = [ArmedFault(i, rule, True) for i, rule in enumerate(rules, start=1)]
    return ConnectionFaults(lambda: armed, clock or FakeClock()), armed


def test_request_faults_only_match_their_operation_and_characteristic():
    faults, _ = connection(ErrorResponse("read", 0x80, "a"))
    assert faults.on_read("b").error is None
    assert faults.on_write("a", with_response=True).error is None
    assert faults.on_read("a").error == 0x80


def test_every_counts_only_the_events_the_fault_matches():
    faults, _ = connection(ErrorResponse("write", 0x0E, "a", every=3))
    results = []
    for target in ["a", "b", "a", "b", "a", "a", "a", "a"]:
        results.append(faults.on_write(target, with_response=True).error)
    assert results == [None, None, None, None, 0x0E, None, None, 0x0E]


def test_slow_responses_add_up_and_combine_with_an_error():
    faults, armed = connection(SlowResponse("read", 100), SlowResponse("read", 50), ErrorResponse("read", 5))
    outcome = faults.on_read("x")
    assert (outcome.delay_ms, outcome.error, outcome.fired) == (150, 5, armed)


def test_a_write_command_gets_no_response_faults_but_counts_towards_disconnect():
    faults, _ = connection(NoResponse("write"), DisconnectAfterWrite(2))
    first = faults.on_write("x", with_response=False)
    assert not first.hang and first.disconnect_reason is None
    assert faults.on_write("x", with_response=False).disconnect_reason == 0x13


def test_disconnect_after_write_fires_once_at_its_count():
    faults, _ = connection(DisconnectAfterWrite(2, reason=0x15))
    reasons = [faults.on_write("x", with_response=True).disconnect_reason for _ in range(4)]
    assert reasons == [None, 0x15, None, None]


def test_notification_faults_drop_and_garble_deterministically():
    faults, _ = connection(DropNotifications("n", every=2), GarbageNotifications("n", seed=3))
    sent = [faults.on_notification("n", b"\x01\x02")[0] for _ in range(4)]
    assert [len(p) for p in sent] == [1, 0, 1, 0]
    again, _ = connection(DropNotifications("n", every=2), GarbageNotifications("n", seed=3))
    assert [again.on_notification("n", b"\x01\x02")[0] for _ in range(4)] == sent
    assert all(p != [b"\x01\x02"] for p in sent if p)


def test_stop_notifying_after_ms_counts_from_the_subscription():
    clock = FakeClock()
    faults, _ = connection(StopNotifying("n", after_ms=1000), clock=clock)
    clock.now = 5000
    faults.on_subscribe("n")
    clock.now = 5999
    assert faults.on_notification("n", b"\x01")[0] == [b"\x01"]
    clock.now = 6000
    assert faults.on_notification("n", b"\x01")[0] == []
    faults.on_subscribe("n")
    assert faults.on_notification("n", b"\x01")[0] == [b"\x01"]


def test_stop_notifying_without_a_trigger_stops_at_once():
    faults, _ = connection(StopNotifying("n"))
    assert faults.on_notification("n", b"\x01") == ([], [faults._armed()[0]])


def test_refusal_wins_over_everything_planned_for_the_connection():
    faults, armed = connection(RequestMtu(100), RefuseConnection(0x13), Disconnect(10))
    plan = faults.on_connect()
    assert plan.refusal is armed[1]
    assert plan.timed == []


def test_timed_faults_are_planned_in_arming_order():
    faults, armed = connection(RequestMtu(100), LinkLoss(10, 1000), Disconnect(500))
    assert faults.on_connect().timed == armed


def test_a_rule_is_described_with_the_keys_a_profile_uses():
    assert describe(StopNotifying("hr", after_ms=30000)) == {
        "type": "stopNotifying",
        "characteristic": "hr",
        "afterMs": 30000,
    }


def test_faults_after_a_drop_neither_see_nor_count_the_dropped_notification():
    faults, _ = connection(DropNotifications("n", every=2), DuplicateNotifications("n", every=2))
    results = [faults.on_notification("n", bytes([i])) for i in range(4)]
    assert [payloads for payloads, _ in results] == [[b"\x00"], [], [b"\x02", b"\x02"], []]
    assert [[f.id for f in fired] for _, fired in results] == [[], [1], [2], [1]]

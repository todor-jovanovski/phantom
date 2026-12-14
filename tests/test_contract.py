"""The JSON the Kotlin client sends for each fault, which the client's own tests produce byte for byte, must be
what the peripheral accepts. Both suites read tests/contract/faults.json."""

import json
from pathlib import Path

import pytest

from harness import profile_json
from phantom.faults import FAULT_TYPES, describe, read_fault
from phantom.jsonreader import Field, Reader
from phantom.parser import parse

CONTRACT = json.loads((Path(__file__).parent / "contract/faults.json").read_text())
CHARACTERISTICS = {c.name: c for c in parse(json.dumps(profile_json())).profile.characteristics}


def test_the_contract_covers_every_fault_type():
    assert set(CONTRACT) == set(FAULT_TYPES)


@pytest.mark.parametrize("kind", sorted(CONTRACT))
def test_the_peripheral_accepts_what_the_client_sends(kind):
    reader = Reader()
    rule = read_fault(reader, Field("fault", CONTRACT[kind]), CHARACTERISTICS)
    assert reader.errors == []
    assert describe(rule)["type"] == kind

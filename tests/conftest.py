from __future__ import annotations

from collections.abc import AsyncIterator, Callable
from typing import Any

import pytest

from harness import Rig, profile_json


@pytest.fixture
async def make_rig() -> AsyncIterator[Callable[..., Any]]:
    rigs: list[Rig] = []

    async def make(profile: dict[str, Any] | None = None, droppable: bool = False, **overrides: Any) -> Rig:
        rig = await Rig(profile or profile_json(**overrides), droppable).start()
        rigs.append(rig)
        return rig

    yield make
    for rig in rigs:
        await rig.stop()

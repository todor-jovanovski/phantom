"""Validation over a parsed JSON tree that reports every problem at once, each against a path such as
`services[0].characteristics[1].properties[2]`, so a rejection says which line of the file to edit."""

from __future__ import annotations

import json
from collections.abc import Iterable
from dataclasses import dataclass
from typing import Any
from uuid import UUID

from phantom.uuids import parse_uuid


@dataclass(frozen=True)
class Issue:
    pointer: str
    message: str

    def __str__(self) -> str:
        return f"{self.pointer or '(root)'}: {self.message}"


class JsonObject(dict):
    """A dict that remembers which keys the document repeated, which `json.loads` would drop silently."""

    def __init__(self, pairs: list[tuple[str, Any]]):
        super().__init__()
        self.duplicates: list[str] = []
        for key, value in pairs:
            if key in self:
                self.duplicates.append(key)
            self[key] = value


def load_json(text: str) -> Any:
    def reject_constant(name: str) -> None:
        raise ValueError(f"{name} is not valid JSON")

    return json.loads(text, object_pairs_hook=JsonObject, parse_constant=reject_constant)


def child(pointer: str, key: str) -> str:
    return f"{pointer}.{key}" if pointer else key


@dataclass(frozen=True)
class Field:
    pointer: str
    value: Any

    def at(self, index: int, value: Any) -> Field:
        return Field(f"{self.pointer}[{index}]", value)


class Reader:
    def __init__(self) -> None:
        self.errors: list[Issue] = []

    def reject(self, pointer: str, message: str) -> None:
        self.errors.append(Issue(pointer, message))

    def fields(self, field: Field) -> Fields | None:
        if not isinstance(field.value, dict):
            return self._mistyped(field, "an object")
        for key in getattr(field.value, "duplicates", []):
            self.reject(child(field.pointer, key), "duplicate key, of which JSON keeps only the last")
        return Fields(self, field.pointer, field.value)

    def elements(self, field: Field) -> list[Field] | None:
        if not isinstance(field.value, list):
            return self._mistyped(field, "an array")
        return [field.at(index, value) for index, value in enumerate(field.value)]

    def string(self, field: Field) -> str | None:
        if isinstance(field.value, str):
            return field.value
        return self._mistyped(field, "a string")

    def non_blank(self, field: Field) -> str | None:
        text = self.string(field)
        if text is not None and not text.strip():
            self.reject(field.pointer, "must not be blank")
            return None
        return text

    def boolean(self, field: Field) -> bool | None:
        if isinstance(field.value, bool):
            return field.value
        return self._mistyped(field, "true or false")

    def integer(self, field: Field) -> int | None:
        if isinstance(field.value, int) and not isinstance(field.value, bool):
            return field.value
        return self._mistyped(field, "a whole number")

    def number(self, field: Field) -> float | None:
        if isinstance(field.value, int | float) and not isinstance(field.value, bool):
            return float(field.value)
        return self._mistyped(field, "a number")

    def positive(self, field: Field) -> int | None:
        return self.in_range(field, 1, None)

    def non_negative(self, field: Field) -> int | None:
        return self.in_range(field, 0, None)

    def in_range(self, field: Field, low: int, high: int | None) -> int | None:
        value = self.integer(field)
        if value is None:
            return None
        if value < low or (high is not None and value > high):
            bounds = f"at least {low}" if high is None else f"in {low}..{high}"
            self.reject(field.pointer, f"must be {bounds}, was {value}")
            return None
        return value

    # Protocol codes are written in hex in every spec, so "0x80" is accepted as well as 128.
    def code(self, field: Field, low: int, high: int) -> int | None:
        if isinstance(field.value, str):
            text = field.value
            if not text.lower().startswith("0x") or not _is_hex(text[2:]) or not text[2:]:
                self.reject(
                    field.pointer, f'"{text}" is not a code: expected a number or "0x" followed by hex'
                )
                return None
            value = int(text, 16)
            if not low <= value <= high:
                self.reject(field.pointer, f"must be in 0x{low:02x}..0x{high:02x}, was {text}")
                return None
            return value
        return self.in_range(field, low, high)

    def hex_bytes(self, field: Field) -> bytes | None:
        text = self.string(field)
        if text is None:
            return None
        if len(text) % 2 or not _is_hex(text):
            self.reject(field.pointer, f'"{text}" is not hex: expected an even number of hex digits, no 0x')
            return None
        return bytes.fromhex(text)

    def uuid(self, field: Field) -> UUID | None:
        text = self.string(field)
        if text is None:
            return None
        parsed = parse_uuid(text)
        if parsed is None:
            self.reject(
                field.pointer,
                f'"{text}" is not a UUID: expected 8-4-4-4-12 hex digits, or 4 or 8 for an adopted one',
            )
        return parsed

    def token(self, field: Field, choices: Iterable[str]) -> str | None:
        text = self.string(field)
        if text is None:
            return None
        choices = list(choices)
        if text not in choices:
            self.reject(field.pointer, unknown_token(text, choices))
            return None
        return text

    def _mistyped(self, field: Field, expected: str) -> None:
        self.reject(field.pointer, f"expected {expected}, found {_describe(field.value)}")


class Fields:
    """An object's keys, recording which were read so that `reject_unknown` catches a typo."""

    def __init__(self, reader: Reader, pointer: str, values: dict[str, Any]):
        self.reader = reader
        self.pointer = pointer
        self._values = values
        self._read: set[str] = set()

    def optional(self, key: str) -> Field | None:
        self._read.add(key)
        if key not in self._values:
            return None
        return Field(child(self.pointer, key), self._values[key])

    def required(self, key: str) -> Field | None:
        field = self.optional(key)
        if field is None:
            self.reader.reject(self.pointer, f'missing required key "{key}"')
        return field

    def reject_unknown(self) -> None:
        for key in self._values.keys() - self._read:
            self.reader.reject(child(self.pointer, key), "unknown key")


def unknown_token(found: str, expected: Iterable[str]) -> str:
    return f'unknown value "{found}", expected one of: {", ".join(expected)}'


def _is_hex(text: str) -> bool:
    return all(c in "0123456789abcdefABCDEF" for c in text)


def _describe(value: Any) -> str:
    if isinstance(value, dict):
        return "an object"
    if isinstance(value, list):
        return "an array"
    if isinstance(value, str):
        return f'the string "{value}"'
    return json.dumps(value)

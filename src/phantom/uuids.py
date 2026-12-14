import re
from uuid import UUID

BASE_UUID = UUID("00000000-0000-1000-8000-00805f9b34fb")

_FULL_FORM = re.compile(r"[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
_SHORT_FORM = re.compile(r"[0-9a-fA-F]{4}([0-9a-fA-F]{4})?")
_BASE_LOW_96_BITS = BASE_UUID.int & ((1 << 96) - 1)


def parse_uuid(text: str) -> UUID | None:
    if _FULL_FORM.fullmatch(text):
        return UUID(text)
    if _SHORT_FORM.fullmatch(text):
        return UUID(int=(int(text, 16) << 96) | _BASE_LOW_96_BITS)
    return None


# Adopted UUIDs are written out in full but travel as 2 or 4 bytes, because anything derived from the base
# UUID is compressed before it reaches the air. Counting them as 16 would reject profiles that fit.
def encoded_size(uuid: UUID) -> int:
    if uuid.int & ((1 << 96) - 1) != _BASE_LOW_96_BITS:
        return 16
    return 2 if uuid.int >> 96 <= 0xFFFF else 4


def short_form(uuid: UUID) -> str:
    size = encoded_size(uuid)
    if size == 16:
        return str(uuid)
    return f"{uuid.int >> 96:0{size * 2}x}"

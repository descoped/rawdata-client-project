"""Messages and their ids."""

from __future__ import annotations

import uuid
from collections.abc import Mapping
from dataclasses import dataclass, field

from . import _codec


def beginning_of(timestamp_millis: int) -> uuid.UUID:
    """The lowest UUIDv7 id of a millisecond: every id given at or after it orders at or after it."""
    return uuid.UUID(bytes=timestamp_millis.to_bytes(6, "big") + bytes([0x70, 0, 0x80]) + bytes(7))


def timestamp_millis(id: uuid.UUID) -> int:
    """The Unix time in milliseconds of a UUIDv7 id: its first 48 bits."""
    return int.from_bytes(id.bytes[:6], "big")


@dataclass(frozen=True)
class Message:
    """A message of a topic: a position, its data as named binary contents, and an id (given by the provider if
    none is), an ordering group and a sequence number. Ids are UUIDv7, and ``uuid.UUID`` orders them as unsigned
    bytes, as the Java API's ``RawdataIds.ORDER`` does. Messages compare by value; they are not hashable, since
    their data is a mapping."""

    __hash__ = None  # type: ignore[assignment]

    position: str
    data: Mapping[str, bytes] = field(default_factory=dict)
    id: uuid.UUID | None = None
    ordering_group: str | None = None
    sequence_number: int = 0

    def get(self, key: str) -> bytes | None:
        """The content under a key."""
        return self.data.get(key)

    def _encode(self) -> _codec.Writer:
        writer = _codec.Writer()
        writer.bytes(1, self.id.bytes if self.id is not None else None)
        writer.string(2, self.ordering_group)
        writer.number(3, self.sequence_number)
        writer.string(4, self.position)
        for key, value in self.data.items():
            writer.message(5, _codec.Writer().string(1, key).bytes(2, bytes(value)))
        return writer

    @staticmethod
    def _decode(data: bytes) -> Message:
        id = None
        group = None
        sequence = 0
        position = ""
        contents: dict[str, bytes] = {}
        for number, value in _codec.fields(data):
            if number == 1 and isinstance(value, bytes) and value:
                if len(value) != 16:
                    raise _codec.ProtocolError(f"An id of {len(value)} bytes")
                id = uuid.UUID(bytes=value)
            elif number == 2 and isinstance(value, bytes):
                group = value.decode("utf-8")
            elif number == 3 and isinstance(value, int):
                sequence = _codec.signed64(value)
            elif number == 4 and isinstance(value, bytes):
                position = value.decode("utf-8")
            elif number == 5 and isinstance(value, bytes):
                key, content = "", b""
                for entry_number, entry_value in _codec.fields(value):
                    if entry_number == 1 and isinstance(entry_value, bytes):
                        key = entry_value.decode("utf-8")
                    elif entry_number == 2 and isinstance(entry_value, bytes):
                        content = entry_value
                contents[key] = content
        return Message(position, contents, id, group, sequence)

"""The protobuf wire format of the bridge protocol (``rawdata_bridge.proto``): varints and length-delimited fields,
which is all the protocol uses. A codec of its own, as the bridge's Java side has, so that the package depends on no
protobuf runtime; ``tests/test_codec.py`` checks it against Google's."""

from __future__ import annotations

import builtins
from collections.abc import Iterator

_MASK64 = (1 << 64) - 1

# Request: id = 1, then the call's field
REQUEST_ID = 1
OPEN, CLOSE, OPEN_PRODUCER, PUBLISH, OPEN_CURSOR, OPEN_CONSUMER, RECEIVE, SEEK = 2, 3, 4, 5, 6, 7, 8, 9
CLOSE_HANDLE, LAST_MESSAGE, FLUSH, METADATA_KEYS, METADATA_GET, METADATA_PUT, METADATA_REMOVE = (
    10,
    11,
    12,
    13,
    14,
    15,
    16,
)
# Response: id = 1, then the result's field
RESPONSE_ID = 1
OK, HANDLE, MESSAGES, KEYS, VALUE, ERROR, OPENED = 2, 3, 4, 5, 6, 7, 8


def varint(value: int) -> bytes:
    """A varint: seven bits a byte, low bits first; a negative int64 takes ten bytes, as in protobuf."""
    rest = value & _MASK64
    out = bytearray()
    while rest > 0x7F:
        out.append((rest & 0x7F) | 0x80)
        rest >>= 7
    out.append(rest)
    return bytes(out)


class Writer:
    """Writes one message. Numbers equal to 0 and false are left out, as proto3 leaves out a default; a string or
    bytes field is written whenever it is not None, so that an ``optional`` field keeps its presence."""

    __slots__ = ("_out",)

    def __init__(self) -> None:
        self._out = bytearray()

    def _tag(self, field: int, wire_type: int) -> None:
        self._out += varint(field << 3 | wire_type)

    def number(self, field: int, value: int) -> Writer:
        if value:
            self._tag(field, 0)
            self._out += varint(value)
        return self

    def bool(self, field: int, value: builtins.bool) -> Writer:  # `bool` here would be this method
        return self.number(field, 1 if value else 0)

    def bytes(self, field: int, value: builtins.bytes | None) -> Writer:
        if value is not None:
            self._tag(field, 2)
            self._out += varint(len(value))
            self._out += value
        return self

    def string(self, field: int, value: str | None) -> Writer:
        return self if value is None else self.bytes(field, value.encode("utf-8"))

    def message(self, field: int, message: Writer) -> Writer:
        """A message field, written even if empty: a ``oneof`` case such as ``Ok`` is told by its presence."""
        self._tag(field, 2)
        self._out += varint(len(message._out))
        self._out += message._out
        return self

    def payload(self) -> bytearray:
        """The message's bytes, without a copy; the writer must not be used after."""
        return self._out

    def to_bytes(self) -> builtins.bytes:
        return bytes(self._out)


class ProtocolError(Exception):
    """A frame or message that breaks the protocol."""


def read_varint(data: bytes | memoryview, offset: int) -> tuple[int, int]:
    """A varint at an offset: its value and the offset after it."""
    value = 0
    shift = 0
    while True:
        if offset >= len(data):
            raise ProtocolError("A varint ends past the end of its message")
        byte: int = data[offset]  # ty types an item of a bare memoryview as Any
        offset += 1
        value |= (byte & 0x7F) << shift
        if byte < 0x80:
            return value & _MASK64, offset
        shift += 7
        if shift >= 70:
            raise ProtocolError("A varint of more than ten bytes")


def fields(data: bytes | memoryview) -> Iterator[tuple[int, int | bytes]]:
    """The fields of a message: (field number, value), an int for a varint and bytes for a length-delimited field;
    fixed-size fields, which the protocol does not use, are skipped."""
    view = memoryview(data)
    offset = 0
    while offset < len(view):
        key, offset = read_varint(view, offset)
        field, wire_type = key >> 3, key & 7
        if field == 0:
            raise ProtocolError("Field number 0")
        if wire_type == 0:
            value, offset = read_varint(view, offset)
            yield field, value
        elif wire_type == 2:
            length, offset = read_varint(view, offset)
            if offset + length > len(view):
                raise ProtocolError("A field ends past the end of its message")
            yield field, bytes(view[offset : offset + length])
            offset += length
        elif wire_type == 1:
            offset += 8
        elif wire_type == 5:
            offset += 4
        else:
            raise ProtocolError(f"Wire type {wire_type}")
        if offset > len(view):
            raise ProtocolError("A field ends past the end of its message")


def signed64(value: int) -> int:
    """An int64 from its varint."""
    return value - (1 << 64) if value >= 1 << 63 else value

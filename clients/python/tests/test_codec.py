"""The codec against Google's protobuf: what it writes, Google reads as the same message, and what Google writes, it
reads; the field numbers come from rawdata_bridge.proto itself, compiled with grpcio-tools' protoc. Those tests need the
dependency group `codec` (protobuf, grpcio-tools), which has no free-threaded wheels on every platform: without it,
they are skipped."""

from __future__ import annotations

import importlib
import io
import sys
import uuid
from pathlib import Path
from types import ModuleType

import pytest

from rawdata_client import Message, _codec
from rawdata_client._connection import _error, read_frame

PROTO = Path(__file__).resolve().parents[3] / "rawdata-bridge" / "src" / "main" / "proto"


@pytest.fixture(scope="module")
def pb(tmp_path_factory: pytest.TempPathFactory) -> ModuleType:
    protoc = pytest.importorskip("grpc_tools.protoc", reason="the dependency group codec is not installed")

    out = tmp_path_factory.mktemp("pb")
    assert protoc.main(["protoc", f"-I{PROTO}", f"--python_out={out}", str(PROTO / "rawdata_bridge.proto")]) == 0
    sys.path.insert(0, str(out))
    try:
        return importlib.import_module("rawdata_bridge_pb2")
    finally:
        sys.path.remove(str(out))


def test_varints_as_protobuf_writes_them() -> None:
    assert _codec.varint(0) == b"\x00"
    assert _codec.varint(300) == b"\xac\x02"
    assert _codec.varint(-1) == b"\xff" * 9 + b"\x01", "a negative int64 takes ten bytes"
    assert _codec.read_varint(b"\xac\x02", 0) == (300, 2)
    assert _codec.signed64(_codec.read_varint(_codec.varint(-5), 0)[0]) == -5
    with pytest.raises(_codec.ProtocolError):
        _codec.read_varint(b"\x80", 0)


def test_a_message_google_reads_as_written(pb: ModuleType) -> None:
    id = uuid.UUID("0190f5a2-7c1e-7d3a-9f00-0123456789ab")
    message = Message("pos", {"a": b"1", "b": b""}, id, "group", -3)
    parsed = pb.Message.FromString(message._encode().to_bytes())
    assert parsed.id == id.bytes
    assert parsed.ordering_group == "group"
    assert parsed.sequence_number == -3
    assert parsed.position == "pos"
    assert [(e.key, e.value) for e in parsed.data] == [("a", b"1"), ("b", b"")]
    assert Message._decode(parsed.SerializeToString()) == message


def test_a_request_google_reads(pb: ModuleType) -> None:
    receive = _codec.Writer().number(1, 7).number(2, 100).number(3, 5000).number(4, 3)
    frame = _codec.Writer().number(_codec.REQUEST_ID, 42).message(_codec.RECEIVE, receive).to_bytes()
    request = pb.Request.FromString(frame)
    assert request.id == 42
    assert request.WhichOneof("call") == "receive"
    assert (
        request.receive.handle,
        request.receive.max_messages,
        request.receive.timeout_millis,
        request.receive.ack,
    ) == (
        7,
        100,
        5000,
        3,
    )
    empty = pb.Request.FromString(_codec.Writer().number(1, 1).message(_codec.CLOSE, _codec.Writer()).to_bytes())
    assert empty.WhichOneof("call") == "close", "an empty message is told by its presence"
    present = pb.MetadataPut.FromString(_codec.Writer().string(1, "t").string(2, "k").bytes(3, b"").to_bytes())
    assert present.HasField("value") and present.value == b"", "an empty optional value keeps its presence"


def test_the_call_and_result_numbers_are_the_protos(pb: ModuleType) -> None:
    calls = {f.name: f.number for f in pb.Request.DESCRIPTOR.oneofs_by_name["call"].fields}
    assert calls == {
        "open": _codec.OPEN,
        "close": _codec.CLOSE,
        "open_producer": _codec.OPEN_PRODUCER,
        "publish": _codec.PUBLISH,
        "open_cursor": _codec.OPEN_CURSOR,
        "open_consumer": _codec.OPEN_CONSUMER,
        "receive": _codec.RECEIVE,
        "seek": _codec.SEEK,
        "close_handle": _codec.CLOSE_HANDLE,
        "last_message": _codec.LAST_MESSAGE,
        "flush": _codec.FLUSH,
        "metadata_keys": _codec.METADATA_KEYS,
        "metadata_get": _codec.METADATA_GET,
        "metadata_put": _codec.METADATA_PUT,
        "metadata_remove": _codec.METADATA_REMOVE,
    }
    results = {f.name: f.number for f in pb.Response.DESCRIPTOR.oneofs_by_name["result"].fields}
    assert results == {
        "ok": _codec.OK,
        "handle": _codec.HANDLE,
        "messages": _codec.MESSAGES,
        "keys": _codec.KEYS,
        "value": _codec.VALUE,
        "error": _codec.ERROR,
        "opened": _codec.OPENED,
    }
    from rawdata_client.errors import BY_CODE

    codes = {value.number: value.name for value in pb.Error.Code.DESCRIPTOR.values}
    assert set(codes) == set(BY_CODE), "an error class for every code"
    assert BY_CODE[codes_by_name(codes)["WRITER_CONFLICT"]].kind == "writer_conflict"
    assert BY_CODE[codes_by_name(codes)["NO_SUCH_HANDLE"]].kind == "no_such_handle"


def codes_by_name(codes: dict[int, str]) -> dict[str, int]:
    return {name: number for number, name in codes.items()}


def test_responses_google_writes(pb: ModuleType) -> None:
    response = pb.Response(id=9, messages=pb.Messages(messages=[pb.Message(position="p", id=bytes(16))], batch=4))
    frame = response.SerializeToString()
    read = read_frame(io.BytesIO(_codec.varint(len(frame)) + frame))
    assert read is not None and read == frame
    parsed = dict(_codec.fields(read))
    assert parsed[_codec.RESPONSE_ID] == 9
    error = pb.Error(code=pb.Error.DUPLICATE_ID, message="taken", topic="t", id=bytes(range(16)))
    failure = _error(error.SerializeToString())
    assert type(failure).__name__ == "DuplicateIdError"
    assert (failure.message, failure.topic, failure.id) == ("taken", "t", uuid.UUID(bytes=bytes(range(16))))
    assert read_frame(io.BytesIO(b"")) is None
    with pytest.raises(EOFError):
        read_frame(io.BytesIO(b"\x05ab"))


def test_messages_compare_by_value_and_are_not_hashable() -> None:
    assert Message("p", {"a": b"1"}) == Message("p", {"a": b"1"})
    with pytest.raises(TypeError):
        hash(Message("p"))

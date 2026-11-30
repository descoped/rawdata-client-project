// The codec against protobufjs: what it writes, protobufjs reads as the same message, and what protobufjs writes, it
// reads; the field numbers come from rawdata_bridge.proto itself.

import assert from "node:assert/strict";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import protobuf from "protobufjs";

import * as codec from "../src/codec.js";
import { _errorOf, FrameReader } from "../src/connection.js";
import { BY_CODE, DuplicateIdError, InvalidArgumentError } from "../src/errors.js";
import { beginningOf, decodeMessage, encodeMessage, idBytes, timestampMillis } from "../src/message.js";

const PROTO = fileURLToPath(new URL("../../../../rawdata-bridge/src/main/proto/rawdata_bridge.proto", import.meta.url));
const root = protobuf.loadSync(PROTO);
const type = (name: string) => root.lookupType(`descoped.rawdata.bridge.v1.${name}`);
const hex = (bytes: Uint8Array) => Buffer.from(bytes).toString("hex");

test("varints as protobuf writes them", () => {
  assert.equal(hex(codec.varint(0)), "00");
  assert.equal(hex(codec.varint(300)), "ac02");
  assert.equal(hex(codec.varint(-1)), `${"ff".repeat(9)}01`, "a negative int64 takes ten bytes");
  assert.deepEqual(codec.readVarint(Uint8Array.of(0xac, 0x02), 0), [300n, 2]);
  assert.equal(codec.signed64(codec.readVarint(codec.varint(-5), 0)[0]), -5n);
  assert.throws(() => codec.readVarint(Uint8Array.of(0x80), 0), codec.ProtocolError);
});

test("a message protobufjs reads as written", () => {
  const id = "0190f5a2-7c1e-7d3a-9f00-0123456789ab";
  const message = {
    position: "pos",
    data: { a: Uint8Array.of(0x31), b: new Uint8Array(0) },
    id,
    orderingGroup: "group",
    sequenceNumber: -3n,
  };
  const bytes = encodeMessage(message).toBytes();
  const parsed = type("Message").toObject(type("Message").decode(bytes), { longs: String, bytes: Array }) as {
    id: number[];
    orderingGroup: string;
    sequenceNumber: string;
    position: string;
    data: { key: string; value?: number[] }[];
  };
  assert.equal(hex(Uint8Array.from(parsed.id)), hex(idBytes(id)));
  assert.equal(parsed.orderingGroup, "group");
  assert.equal(parsed.sequenceNumber, "-3");
  assert.equal(parsed.position, "pos");
  assert.deepEqual(
    parsed.data.map((e) => [e.key, e.value ?? []]),
    [
      ["a", [0x31]],
      ["b", []],
    ],
  );
  assert.deepEqual(decodeMessage(bytes), message);
});

test("a request protobufjs reads", () => {
  const receive = new codec.Writer().number(1, 7).number(2, 100).number(3, 5000).number(4, 3);
  const frame = new codec.Writer().number(codec.REQUEST_ID, 42).message(codec.RECEIVE, receive).toBytes();
  const request = type("Request").toObject(type("Request").decode(frame), { longs: Number, oneofs: true }) as {
    id: number;
    call: string;
    receive: { handle: number; maxMessages: number; timeoutMillis: number; ack: number };
  };
  assert.equal(request.id, 42);
  assert.equal(request.call, "receive");
  assert.deepEqual(request.receive, { handle: 7, maxMessages: 100, timeoutMillis: 5000, ack: 3 });
  const empty = type("Request").toObject(
    type("Request").decode(new codec.Writer().number(1, 1).message(codec.CLOSE, new codec.Writer()).toBytes()),
    { oneofs: true },
  ) as { call: string };
  assert.equal(empty.call, "close", "an empty message is told by its presence");
  const put = type("MetadataPut").decode(
    new codec.Writer().string(1, "t").string(2, "k").bytes(3, new Uint8Array(0)).toBytes(),
  ) as unknown as { value?: Uint8Array; hasOwnProperty(name: string): boolean };
  assert.ok(Object.hasOwn(put, "value") && put.value?.length === 0, "an empty optional value keeps its presence");
});

test("the call, result and error numbers are the proto's", () => {
  const fieldsOf = (message: string, oneof: string) =>
    Object.fromEntries(type(message).oneofs[oneof]!.fieldsArray.map((f) => [f.name, f.id]));
  assert.deepEqual(fieldsOf("Request", "call"), {
    open: codec.OPEN,
    close: codec.CLOSE,
    openProducer: codec.OPEN_PRODUCER,
    publish: codec.PUBLISH,
    openCursor: codec.OPEN_CURSOR,
    openConsumer: codec.OPEN_CONSUMER,
    receive: codec.RECEIVE,
    seek: codec.SEEK,
    closeHandle: codec.CLOSE_HANDLE,
    lastMessage: codec.LAST_MESSAGE,
    flush: codec.FLUSH,
    metadataKeys: codec.METADATA_KEYS,
    metadataGet: codec.METADATA_GET,
    metadataPut: codec.METADATA_PUT,
    metadataRemove: codec.METADATA_REMOVE,
  });
  assert.deepEqual(fieldsOf("Response", "result"), {
    ok: codec.OK,
    handle: codec.HANDLE,
    messages: codec.MESSAGES,
    keys: codec.KEYS,
    value: codec.VALUE,
    error: codec.ERROR,
    opened: codec.OPENED,
  });
  const codes = root.lookupEnum("descoped.rawdata.bridge.v1.Error.Code").values;
  assert.deepEqual(new Set(Object.values(codes)), new Set(BY_CODE.keys()), "an error class for every code");
  assert.equal(new (BY_CODE.get(codes["WRITER_CONFLICT"]!)!)("x").kind, "writer_conflict");
  assert.equal(new (BY_CODE.get(codes["NO_SUCH_HANDLE"]!)!)("x").kind, "no_such_handle");
});

test("responses protobufjs writes", () => {
  const Response = type("Response");
  const frame = Response.encode(
    Response.create({ id: 9, messages: { messages: [{ position: "p", id: new Uint8Array(16) }], batch: 4 } }),
  ).finish();
  const reader = new FrameReader();
  const length = codec.varint(frame.length);
  assert.deepEqual(reader.push(length), [], "a length alone is no frame");
  const halfway = reader.push(frame.subarray(0, 3));
  assert.deepEqual(halfway, []);
  assert.ok(reader.partial);
  const [read] = reader.push(frame.subarray(3));
  assert.equal(hex(read!), hex(frame));
  assert.equal(reader.partial, false);
  const parsed = new Map(codec.fields(read!));
  assert.equal(parsed.get(codec.RESPONSE_ID), 9n);

  const ErrorType = type("Error");
  const error = ErrorType.encode(
    ErrorType.create({ code: 5, message: "taken", topic: "t", id: Uint8Array.from({ length: 16 }, (_, i) => i) }),
  ).finish();
  const failure = _errorOf(error);
  assert.ok(failure instanceof DuplicateIdError);
  assert.deepEqual(
    [failure.message, failure.topic, failure.id],
    ["taken", "t", "00010203-0405-0607-0809-0a0b0c0d0e0f"],
  );
});

test("ids: the beginning of a millisecond, and unsigned order as strings", () => {
  const start = beginningOf(1_700_000_000_000);
  assert.equal(timestampMillis(start), 1_700_000_000_000);
  assert.equal(start[14], "7");
  assert.ok("0190f5a2-7c1e-7d3a-9f00-0123456789ab" < "ffffffff-ffff-7fff-bfff-ffffffffffff");
  assert.throws(() => idBytes("not-a-uuid"), TypeError);
});

test("a large frame in small chunks is read in linear time", () => {
  const payload = new Uint8Array(64 * 1024 * 1024).fill(7);
  const frame = new codec.Writer().number(codec.RESPONSE_ID, 1).bytes(codec.VALUE, payload).toBytes();
  const stream = new Uint8Array(frame.length + 12);
  const length = codec.varint(frame.length);
  stream.set(length, 0);
  stream.set(frame, length.length);
  const reader = new FrameReader();
  const started = performance.now();
  const frames: Uint8Array[] = [];
  const end = length.length + frame.length;
  for (let offset = 0; offset < end; offset += 64 * 1024) {
    frames.push(...reader.push(stream.subarray(offset, Math.min(offset + 64 * 1024, end))));
  }
  const elapsed = performance.now() - started;
  assert.equal(frames.length, 1);
  assert.equal(frames[0]!.length, frame.length);
  assert.equal(reader.partial, false);
  assert.ok(elapsed < 5_000, `64 MiB in 64 KiB chunks took ${Math.round(elapsed)} ms`);
});

test("frames whose length spans chunks, several in a chunk", () => {
  const one = new codec.Writer().number(1, 1).toBytes();
  const big = new codec.Writer().bytes(2, new Uint8Array(300)).toBytes();
  const stream = Uint8Array.from([
    ...codec.varint(one.length),
    ...one,
    ...codec.varint(big.length),
    ...big,
    ...codec.varint(one.length),
    ...one,
  ]);
  for (let cut = 1; cut < stream.length; cut++) {
    const reader = new FrameReader();
    const frames = [...reader.push(stream.subarray(0, cut)), ...reader.push(stream.subarray(cut))];
    assert.deepEqual(
      frames.map((f) => f.length),
      [one.length, big.length, one.length],
      `cut at ${cut}`,
    );
  }
});

test("a string with an unpaired surrogate is refused, never sent changed", () => {
  for (const unpaired of ["a\uD800", "a\uD800b", "\uDC00", "a\uDC00\uD800b"]) {
    assert.throws(() => new codec.Writer().string(1, unpaired), InvalidArgumentError, JSON.stringify(unpaired));
  }
  const pair = "\u00fc\u20ac\uD83D\uDE00"; // ü, € and 😀 as a surrogate pair
  assert.equal(new codec.Writer().string(1, pair).toBytes().length, 2 + 2 + 3 + 4);
});

/**
 * The protobuf wire format of the bridge protocol (`rawdata_bridge.proto`): varints and length-delimited fields, which
 * is all the protocol uses. A codec of its own, as the bridge's Java side has, so that the package depends on no
 * protobuf library; `test/codec.test.ts` checks it against protobufjs and the `.proto`.
 */

import { InvalidArgumentError } from "./errors.js";

const MASK64 = (1n << 64n) - 1n;

// Request: id = 1, then the call's field
export const REQUEST_ID = 1;
export const OPEN = 2,
  CLOSE = 3,
  OPEN_PRODUCER = 4,
  PUBLISH = 5,
  OPEN_CURSOR = 6,
  OPEN_CONSUMER = 7,
  RECEIVE = 8,
  SEEK = 9;
export const CLOSE_HANDLE = 10,
  LAST_MESSAGE = 11,
  FLUSH = 12,
  METADATA_KEYS = 13,
  METADATA_GET = 14;
export const METADATA_PUT = 15,
  METADATA_REMOVE = 16;
// Response: id = 1, then the result's field
export const RESPONSE_ID = 1;
export const OK = 2,
  HANDLE = 3,
  MESSAGES = 4,
  KEYS = 5,
  VALUE = 6,
  ERROR = 7,
  OPENED = 8;

export class ProtocolError extends Error {
  override name = "ProtocolError";
}

/** A varint: seven bits a byte, low bits first; a negative int64 takes ten bytes, as in protobuf. */
export function varint(value: number | bigint): Uint8Array {
  let rest = BigInt(value) & MASK64;
  const out: number[] = [];
  while (rest > 0x7fn) {
    out.push(Number(rest & 0x7fn) | 0x80);
    rest >>= 7n;
  }
  out.push(Number(rest));
  return Uint8Array.from(out);
}

const encoder = new TextEncoder();
/** A high surrogate not followed by a low one, or a low surrogate not after a high one. */
const UNPAIRED_SURROGATE = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/;
const decoder = new TextDecoder("utf-8", { fatal: true });

/**
 * Writes one message. Numbers equal to 0 and false are left out, as proto3 leaves out a default; a string or bytes
 * field is written whenever it is not undefined, so that an `optional` field keeps its presence.
 */
export class Writer {
  private readonly parts: Uint8Array[] = [];
  private size = 0;

  private push(part: Uint8Array): void {
    this.parts.push(part);
    this.size += part.length;
  }

  private tag(field: number, wireType: number): void {
    this.push(varint((field << 3) | wireType));
  }

  number(field: number, value: number | bigint): this {
    if (value !== 0 && value !== 0n) {
      this.tag(field, 0);
      this.push(varint(value));
    }
    return this;
  }

  bool(field: number, value: boolean): this {
    return this.number(field, value ? 1 : 0);
  }

  bytes(field: number, value: Uint8Array | undefined): this {
    if (value !== undefined) {
      this.tag(field, 2);
      this.push(varint(value.length));
      this.push(value);
    }
    return this;
  }

  /**
   * A string field in UTF-8. A string with an unpaired surrogate has no UTF-8 form: `TextEncoder` would send it as
   * U+FFFD, a different string, so it is refused, as the Java API refuses it.
   */
  string(field: number, value: string | undefined): this {
    if (value === undefined) {
      return this;
    }
    if (UNPAIRED_SURROGATE.test(value)) {
      throw new InvalidArgumentError(`field ${field}: a string with an unpaired surrogate has no UTF-8 form`);
    }
    return this.bytes(field, encoder.encode(value));
  }

  /** A message field, written even if empty: a `oneof` case such as `Ok` is told by its presence. */
  message(field: number, message: Writer): this {
    this.tag(field, 2);
    this.push(varint(message.size));
    for (const part of message.parts) {
      this.push(part);
    }
    return this;
  }

  toBytes(): Uint8Array {
    const out = new Uint8Array(this.size);
    let offset = 0;
    for (const part of this.parts) {
      out.set(part, offset);
      offset += part.length;
    }
    return out;
  }
}

/** A varint at an offset: its value and the offset after it. */
export function readVarint(data: Uint8Array, start: number): [bigint, number] {
  let value = 0n;
  let shift = 0n;
  let offset = start;
  for (;;) {
    const byte = data[offset++];
    if (byte === undefined) {
      throw new ProtocolError("A varint ends past the end of its message");
    }
    value |= BigInt(byte & 0x7f) << shift;
    if (byte < 0x80) {
      return [value & MASK64, offset];
    }
    shift += 7n;
    if (shift >= 70n) {
      throw new ProtocolError("A varint of more than ten bytes");
    }
  }
}

export type Field = [number, bigint | Uint8Array];

/**
 * The fields of a message: [field number, value], a bigint for a varint and bytes for a length-delimited field;
 * fixed-size fields, which the protocol does not use, are skipped.
 */
export function* fields(data: Uint8Array): Generator<Field> {
  let offset = 0;
  while (offset < data.length) {
    const [key, afterKey] = readVarint(data, offset);
    offset = afterKey;
    const field = Number(key >> 3n);
    const wireType = Number(key & 7n);
    if (field === 0) {
      throw new ProtocolError("Field number 0");
    }
    if (wireType === 0) {
      const [value, after] = readVarint(data, offset);
      offset = after;
      yield [field, value];
    } else if (wireType === 2) {
      const [length, after] = readVarint(data, offset);
      const end = after + Number(length);
      if (end > data.length) {
        throw new ProtocolError("A field ends past the end of its message");
      }
      yield [field, data.subarray(after, end)];
      offset = end;
    } else if (wireType === 1) {
      offset += 8;
    } else if (wireType === 5) {
      offset += 4;
    } else {
      throw new ProtocolError(`Wire type ${wireType}`);
    }
    if (offset > data.length) {
      throw new ProtocolError("A field ends past the end of its message");
    }
  }
}

/** An int64 from its varint. */
export function signed64(value: bigint): bigint {
  return value >= 1n << 63n ? value - (1n << 64n) : value;
}

export function text(bytes: Uint8Array): string {
  return decoder.decode(bytes);
}

export function isBytes(value: bigint | Uint8Array): value is Uint8Array {
  return value instanceof Uint8Array;
}

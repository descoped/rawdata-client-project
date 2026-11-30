/** Messages and their ids. */

import { fields, isBytes, ProtocolError, signed64, text, Writer } from "./codec.js";
import { InvalidArgumentError } from "./errors.js";

/**
 * A message of a topic: a position, its data as named binary contents, and an id (given by the provider if none is),
 * an ordering group and a sequence number. Ids are UUIDv7 strings in lowercase hex, which order as the Java API's
 * `RawdataIds.ORDER` does when compared as strings.
 */
export interface Message {
  readonly position: string;
  readonly data?: Readonly<Record<string, Uint8Array>>;
  readonly id?: string;
  readonly orderingGroup?: string;
  readonly sequenceNumber?: bigint | number;
}

/** A message as the bridge answered it: every field present. */
export interface ReceivedMessage extends Message {
  readonly data: Readonly<Record<string, Uint8Array>>;
  readonly id: string;
  readonly sequenceNumber: bigint;
}

const HEX = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

/** The 16 bytes of an id in its hyphenated form. */
export function idBytes(id: string): Uint8Array {
  const lower = id.toLowerCase();
  if (!HEX.test(lower)) {
    throw new TypeError(`Not a UUID: ${id}`);
  }
  return Uint8Array.from(Buffer.from(lower.replaceAll("-", ""), "hex"));
}

/** The hyphenated form of an id's 16 bytes. */
export function idText(bytes: Uint8Array): string {
  const hex = Buffer.from(bytes).toString("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

/** The lowest UUIDv7 id of a millisecond: every id given at or after it orders at or after it. */
export function beginningOf(timestampMillis: number): string {
  if (!Number.isFinite(timestampMillis)) {
    throw new InvalidArgumentError(`The time is not a finite number: ${timestampMillis}`);
  }
  const bytes = new Uint8Array(16);
  let time = BigInt(Math.max(0, Math.trunc(timestampMillis))); // a UUIDv7 holds no time before 1970
  for (let i = 5; i >= 0; i--) {
    bytes[i] = Number(time & 0xffn);
    time >>= 8n;
  }
  bytes[6] = 0x70;
  bytes[8] = 0x80;
  return idText(bytes);
}

/** The Unix time in milliseconds of a UUIDv7 id: its first 48 bits. */
export function timestampMillis(id: string): number {
  return Number.parseInt(id.replaceAll("-", "").slice(0, 12), 16);
}

export function encodeMessage(message: Message): Writer {
  const writer = new Writer()
    .bytes(1, message.id === undefined ? undefined : idBytes(message.id))
    .string(2, message.orderingGroup)
    .number(3, message.sequenceNumber ?? 0)
    .string(4, message.position);
  for (const [key, value] of Object.entries(message.data ?? {})) {
    writer.message(5, new Writer().string(1, key).bytes(2, value));
  }
  return writer;
}

export function decodeMessage(data: Uint8Array): ReceivedMessage {
  let id = "";
  let orderingGroup: string | undefined;
  let sequenceNumber = 0n;
  let position = "";
  const contents: Record<string, Uint8Array> = {};
  for (const [number, value] of fields(data)) {
    if (number === 1 && isBytes(value) && value.length > 0) {
      if (value.length !== 16) {
        throw new ProtocolError(`An id of ${value.length} bytes`);
      }
      id = idText(value);
    } else if (number === 2 && isBytes(value)) {
      orderingGroup = text(value);
    } else if (number === 3 && !isBytes(value)) {
      sequenceNumber = signed64(value);
    } else if (number === 4 && isBytes(value)) {
      position = text(value);
    } else if (number === 5 && isBytes(value)) {
      let key = "";
      let content = new Uint8Array(0);
      for (const [entryNumber, entryValue] of fields(value)) {
        if (entryNumber === 1 && isBytes(entryValue)) {
          key = text(entryValue);
        } else if (entryNumber === 2 && isBytes(entryValue)) {
          content = Uint8Array.from(entryValue);
        }
      }
      contents[key] = content;
    }
  }
  return orderingGroup === undefined
    ? { position, data: contents, id, sequenceNumber }
    : { position, data: contents, id, orderingGroup, sequenceNumber };
}

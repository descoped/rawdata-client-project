// A fake bridge for test/connection.test.ts: it speaks the protocol on its standard input and output, and logs each
// request it reads on its standard error. It answers every request at once, and by its mode (its one argument):
// `slow` answers OpenProducer after 300 ms; `silent` never answers Flush; `slowopen` answers Open after 2 s; `exit`
// exits with status 3 at the first request after Open, unanswered; `tail` writes a log line without a newline after Open.

import * as codec from "../src/codec.js";
import { FrameReader } from "../src/connection.js";
import { decodeMessage } from "../src/message.js";

const mode = process.argv[2] ?? "ok";
const reader = new FrameReader();
let handles = 0n;

function answer(id: bigint, result: number, body: codec.Writer): void {
  const frame = new codec.Writer().number(codec.RESPONSE_ID, id).message(result, body).toBytes();
  process.stdout.write(codec.varint(frame.length));
  process.stdout.write(frame);
}

function first(payload: Uint8Array, field: number): bigint | Uint8Array | undefined {
  for (const [number, value] of codec.fields(payload)) {
    if (number === field) {
      return value;
    }
  }
  return undefined;
}

async function handle(frame: Uint8Array): Promise<void> {
  let id = 0n;
  let call = 0;
  let args: Uint8Array = new Uint8Array(0);
  for (const [number, value] of codec.fields(frame)) {
    if (number === codec.REQUEST_ID && !codec.isBytes(value)) {
      id = value;
    } else if (codec.isBytes(value)) {
      call = number;
      args = value;
    }
  }
  const ok = () => answer(id, codec.OK, new codec.Writer());
  if (mode === "exit" && call !== codec.OPEN) {
    process.exit(3);
  }
  switch (call) {
    case codec.OPEN:
      if (mode === "slowopen") {
        await new Promise((resolve) => setTimeout(resolve, 2_000));
      }
      answer(id, codec.OPENED, new codec.Writer().string(2, "fake").string(3, "memory"));
      if (mode === "tail") {
        process.stderr.write("last words");
      }
      return;
    case codec.OPEN_PRODUCER:
    case codec.OPEN_CONSUMER:
    case codec.OPEN_CURSOR:
      if (mode === "slow" && call === codec.OPEN_PRODUCER) {
        await new Promise((resolve) => setTimeout(resolve, 300));
      }
      handles += 1n;
      answer(id, codec.HANDLE, new codec.Writer().number(1, handles));
      break;
    case codec.PUBLISH: {
      const message = first(args, 2);
      const position = message instanceof Uint8Array ? decodeMessage(message).position : "";
      process.stderr.write(`fake: publish ${position}\n`);
      ok();
      break;
    }
    case codec.CLOSE_HANDLE:
      process.stderr.write(`fake: close handle ${first(args, 1)}\n`);
      ok();
      break;
    case codec.SEEK:
      process.stderr.write(`fake: seek ${first(args, 2) ?? 0n}\n`);
      ok();
      break;
    case codec.FLUSH:
      if (mode !== "silent") {
        ok();
      }
      break;
    case codec.RECEIVE:
    case codec.LAST_MESSAGE:
      answer(id, codec.MESSAGES, new codec.Writer());
      break;
    default:
      ok();
  }
}

let work = Promise.resolve();
process.stdin.on("data", (chunk: Buffer) => {
  for (const frame of reader.push(chunk)) {
    work = work.then(() => handle(frame)); // one at a time, in order
  }
});
process.stdin.on("end", () => {
  work.then(() => process.exit(0));
});

// The conformance scenario every language client runs, against the bridge built from the same commit: the runtime in
// RAWDATA_BRIDGE_RUNTIME (CI builds it with build-runtime). Each test runs the filesystem provider in a folder of its
// own.

import assert from "node:assert/strict";
import { mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, test } from "node:test";

import * as rd from "../src/index.js";
import { Client, type Consumer, type Message, type ReceivedMessage } from "../src/index.js";

const RUNTIME = process.env[rd.RUNTIME_ENV];
const bytes = (text: string) => new TextEncoder().encode(text);

function config(folder: string, buffer = "buffer", more: Record<string, string> = {}): Record<string, string> {
  return {
    "filesystem.storage-folder": join(folder, "topics"),
    "local-temp-folder": join(folder, buffer),
    "avro-file.max.seconds": "1",
    "listing.min-interval-seconds": "0",
    ...more,
  };
}

const folder = () => mkdtempSync(join(tmpdir(), "rawdata-ts-"));
const openFs = (dir: string, buffer = "buffer", heap = "256m", more: Record<string, string> = {}) =>
  Client.open("filesystem", { config: config(dir, buffer, more), maxHeap: heap });

async function receiveAll(consumer: Consumer, count: number): Promise<ReceivedMessage[]> {
  const deadline = Date.now() + 30_000;
  const received: ReceivedMessage[] = [];
  while (received.length < count && Date.now() < deadline) {
    received.push(...(await consumer.receiveUpTo(100, 500)));
  }
  return received;
}

const positions = (messages: readonly Message[]) => messages.map((m) => m.position);

async function rejects<T extends rd.RawdataError>(
  promise: Promise<unknown>,
  kind: new (...args: never[]) => T,
): Promise<T> {
  try {
    await promise;
  } catch (e) {
    assert.ok(e instanceof kind, `expected ${kind.name}, got ${String(e)}`);
    return e;
  }
  assert.fail(`expected ${kind.name}`);
}

describe("conformance", {
  skip: RUNTIME ? false : `set ${rd.RUNTIME_ENV} to a bridge runtime`,
  concurrency: true,
}, () => {
  test("the reference flow", async () => {
    const client = await openFs(folder());
    assert.ok(client.bridgeVersion);
    for (const provider of ["discard", "filesystem", "memory"]) {
      assert.ok(client.providers.includes(provider));
    }
    const producer = await client.producer("flow");
    await Promise.all(["a", "b", "c"].map((p) => producer.publish([{ position: p, data: { payload: bytes(p) } }])));
    await rejects(producer.publish([{ position: "bad\0position" }]), rd.InvalidArgumentError);
    await producer.publish([{ position: "d", data: { payload: bytes("d") } }]);
    await client.flush("flow");

    const metadata = client.metadata("flow");
    await metadata.put("owner", bytes("typescript"));
    assert.deepEqual(await metadata.get("owner"), bytes("typescript"));
    assert.deepEqual(await metadata.keys(), ["owner"]);
    await metadata.remove("owner");
    assert.equal(await metadata.get("owner"), undefined);

    const consumer = await client.consumer("flow");
    const received = await receiveAll(consumer, 4);
    assert.deepEqual(positions(received), ["a", "b", "c", "d"], "in the order sent, also when not awaited one by one");
    assert.deepEqual(received[1]!.data["payload"], bytes("b"));
    const ids = received.map((m) => m.id);
    assert.ok(ids.every((id) => id[14] === "7"));
    assert.deepEqual(ids, [...ids].sort(), "ids as strings order unsigned, as RawdataIds.ORDER");
    assert.equal(await consumer.receive(200), undefined);

    assert.equal((await client.lastMessage("flow"))?.position, "d");
    assert.equal(await client.lastMessage("empty"), undefined);

    await producer.close();
    await rejects(producer.publish([{ position: "e" }]), rd.ClosedError);
    await client.close();
    await rejects(client.producer("flow"), rd.ClosedError);
  });

  test("cursors and seek", async () => {
    await using client = await openFs(folder());
    await (await client.producer("cursors")).publish(["a", "b", "c"].map((position) => ({ position })));
    await client.flush("cursors");
    const all = await receiveAll(await client.consumer("cursors"), 3);
    const b = all[1]!.id;
    const after = await client.cursorAtId("cursors", b);
    assert.deepEqual(positions(await receiveAll(await client.consumer("cursors", after), 1)), ["c"]);
    const at = await client.cursorAtId("cursors", b, true);
    assert.deepEqual(positions(await receiveAll(await client.consumer("cursors", at), 2)), ["b", "c"]);
    const byPosition = await client.cursorAtPosition("cursors", "b", true, rd.timestampMillis(b), 60);
    assert.deepEqual(positions(await receiveAll(await client.consumer("cursors", byPosition), 2)), ["b", "c"]);
    await rejects(
      client.cursorAtPosition("cursors", "nowhere", true, rd.timestampMillis(b), 1),
      rd.NoSuchPositionError,
    );
    const consumer = await client.consumer("cursors");
    assert.deepEqual(positions(await receiveAll(consumer, 3)), ["a", "b", "c"]);
    await consumer.seek(0);
    const again: string[] = [];
    for await (const message of consumer) {
      again.push(message.position);
      if (again.length === 3) {
        break;
      }
    }
    assert.deepEqual(again, ["a", "b", "c"]);
  });

  test("large messages come one at a time", async () => {
    await using client = await openFs(folder(), "buffer", "512m");
    const payload = new Uint8Array(9 * 1024 * 1024);
    await (await client.producer("large")).publish(
      ["a", "b", "c"].map((position) => ({ position, data: { payload } })),
    );
    await client.flush("large");
    const consumer = await client.consumer("large");
    const seen: string[] = [];
    while (seen.length < 3) {
      const batch = await consumer.receiveUpTo(10, 10_000);
      assert.equal(batch.length, 1, "9 + 9 MiB is past 16");
      assert.equal(batch[0]!.data["payload"]!.length, payload.length);
      seen.push(batch[0]!.position);
    }
    assert.deepEqual(seen, ["a", "b", "c"]);
  });

  test("ids are unique in a topic", async () => {
    await using client = await openFs(folder());
    const producer = await client.producer("ids");
    const id = rd.beginningOf(1_800_000_000_000);
    const message = { position: "p", data: { v: bytes("1") }, id };
    await producer.publish([message]);
    await producer.publish([message]);
    const refused = await rejects(
      producer.publish([{ position: "q", data: { v: bytes("2") }, id }]),
      rd.DuplicateIdError,
    );
    assert.equal(refused.topic, "ids");
    assert.equal(refused.id, id);
  });

  test("a second writer is a conflict", async () => {
    const dir = folder();
    const first = await openFs(dir, "first");
    const producer = await first.producer("shared");
    await producer.publish([{ position: "a" }]);
    await first.flush("shared");
    {
      await using second = await openFs(dir, "second");
      await (await second.producer("shared")).publish([{ position: "b" }]);
      await second.flush("shared");
    }
    const conflict = await rejects(
      producer.publish([{ position: "c" }]).then(() => first.flush("shared")),
      rd.WriterConflictError,
    );
    assert.equal(conflict.topic, "shared");
    await first.close().catch(() => undefined);
  });

  test("a crashed bridge loses no publish", async () => {
    const dir = folder();
    const crashed = await openFs(dir, "buffer", "256m", { "avro-file.max.seconds": "3600" });
    const producer = await crashed.producer("crash");
    await producer.publish([{ position: "a" }, { position: "b" }]);
    await crashed.killBridge();
    await rejects(producer.publish([{ position: "c" }]), rd.BridgeEndedError);
    await rejects(crashed.lastMessage("crash"), rd.BridgeEndedError);
    await using restarted = await openFs(dir);
    const recovering = await restarted.producer("crash");
    await restarted.flush("crash");
    assert.deepEqual(positions(await receiveAll(await restarted.consumer("crash"), 2)), ["a", "b"]);
    await recovering.close();
  });

  test("refusals say what to do", async () => {
    const unknown = await rejects(Client.open("nowhere"), rd.InvalidArgumentError);
    assert.ok(unknown.message.includes("memory"), unknown.message);
    await rejects(Client.open("memory", { runtime: folder() }), rd.RuntimeNotFoundError);
    await rejects(Client.open("memory", { command: ["/nonexistent/java"] }), rd.RuntimeNotFoundError);
  });

  test("memory, and a client never closed", async () => {
    const client = await Client.open("memory", { maxHeap: "64m" });
    await (await client.producer("m")).publish([{ position: "x" }]);
    const message = await (await client.consumer("m")).receive(5000);
    assert.equal(message?.position, "x");
    // not closed: it does not keep Node running, and the bridge exits when Node does
  });

  test("an aborted receive loses nothing", async () => {
    await using client = await openFs(folder());
    const producer = await client.producer("abort");
    const consumer = await client.consumer("abort");
    await assert.rejects(consumer.receiveUpTo(10, 20_000, { signal: AbortSignal.timeout(300) }), {
      name: "TimeoutError",
    });
    const started = Date.now();
    assert.deepEqual(await consumer.receiveUpTo(10, 100), [], "an aborted receive does not hold the consumer");
    assert.ok(Date.now() - started < 3_000, `the next receive waited ${Date.now() - started} ms`);
    await Promise.all([producer.publish([{ position: "a" }]), producer.publish([{ position: "b" }])]);
    await client.flush("abort");
    assert.deepEqual(positions(await receiveAll(consumer, 2)), ["a", "b"], "in the order sent, none lost");
    await consumer.seek(0);
    assert.equal((await consumer.receive(10_000))?.position, "a");
    await consumer.close();
    await producer.close();
  });
});

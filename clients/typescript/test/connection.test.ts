// The client's own behaviour against a fake bridge (test/fake-bridge.ts, run by this Node): calls that give up, the
// order of publishes, how the bridge ended, its log. These tests need no runtime.

import assert from "node:assert/strict";
import { join } from "node:path";
import { test } from "node:test";

import { BridgeEndedError, beginningOf, Client, InvalidArgumentError } from "../src/index.js";

const FAKE = join(import.meta.dirname, "fake-bridge.js");

async function fake(mode: string, signal?: AbortSignal): Promise<{ client: Client; lines: string[] }> {
  const lines: string[] = [];
  const client = await Client.open("memory", {
    command: [process.execPath, FAKE, mode],
    log: (_level, line) => lines.push(line),
    ...(signal === undefined ? {} : { signal }),
  });
  return { client, lines };
}

async function logged(lines: string[], line: string): Promise<void> {
  const deadline = Date.now() + 10_000;
  while (!lines.includes(line)) {
    assert.ok(Date.now() < deadline, `the bridge never logged ${JSON.stringify(line)}: ${JSON.stringify(lines)}`);
    await new Promise((resolve) => setTimeout(resolve, 10));
  }
}

test("a call gives up when its signal aborts", async () => {
  const { client } = await fake("silent");
  const started = Date.now();
  await assert.rejects(client.flush("t", { signal: AbortSignal.timeout(100) }), { name: "TimeoutError" });
  assert.ok(Date.now() - started < 2_000, `it waited ${Date.now() - started} ms`);
  await assert.rejects(client.lastMessage("t", { signal: AbortSignal.abort() }), { name: "AbortError" });
  await client.killBridge();
});

test("a handle the bridge opens for a call that gave up is closed", async () => {
  const { client, lines } = await fake("slow");
  await assert.rejects(client.producer("t", { signal: AbortSignal.timeout(50) }), { name: "TimeoutError" });
  await logged(lines, "fake: close handle 1");
  await client.close();
});

test("open gives up when its signal aborts, and the bridge is killed", async () => {
  const started = Date.now();
  await assert.rejects(fake("slowopen", AbortSignal.timeout(200)), { name: "TimeoutError" });
  assert.ok(Date.now() - started < 1_500, `it waited ${Date.now() - started} ms`);
});

test("open gives up when its signal aborts while the bridge starts", async () => {
  const started = Date.now();
  const controller = new AbortController();
  const opening = fake("slowopen", controller.signal);
  controller.abort(); // open checked the signal, and awaits the bridge's start
  await assert.rejects(opening, { name: "AbortError" });
  assert.ok(Date.now() - started < 1_500, `it waited ${Date.now() - started} ms`);
});

test("publishes not awaited are written in the order they were called", async () => {
  const { client, lines } = await fake("ok");
  const producer = await client.producer("t");
  const positions = Array.from({ length: 50 }, (_, i) => String(i));
  await Promise.all(positions.map((position) => producer.publish([{ position }])));
  await logged(lines, "fake: publish 49");
  assert.deepEqual(
    lines.filter((line) => line.startsWith("fake: publish ")).map((line) => line.slice("fake: publish ".length)),
    positions,
  );
  await client.close();
});

test("calls after the bridge exited say how it ended", async () => {
  const { client } = await fake("exit");
  await assert.rejects(
    client.producer("t"),
    (e: unknown) => e instanceof BridgeEndedError && /status 3/.test(e.message),
  );
  await assert.rejects(client.flush("t"), (e: unknown) => e instanceof BridgeEndedError && /status 3/.test(e.message));
});

test("the bridge's last log line is forwarded, also without a newline", async () => {
  const { client, lines } = await fake("tail");
  await client.close();
  assert.ok(lines.includes("last words"), JSON.stringify(lines));
});

test("times are whole milliseconds: a fraction is cut off, what is not a number is refused", async () => {
  const { client, lines } = await fake("ok");
  const consumer = await client.consumer("t");
  await consumer.seek(1_700_000_000_000.7);
  await logged(lines, "fake: seek 1700000000000");
  await assert.rejects(consumer.seek(Number.NaN), InvalidArgumentError);
  await assert.rejects(consumer.receiveUpTo(1, Number.POSITIVE_INFINITY), InvalidArgumentError);
  assert.equal(beginningOf(-5), beginningOf(0), "no time before 1970");
  assert.equal(beginningOf(1.9), beginningOf(1));
  assert.throws(() => beginningOf(Number.NaN), InvalidArgumentError);
  await client.close();
});

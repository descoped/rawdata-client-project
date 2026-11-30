/** The client, its producers, consumers, cursors and metadata. */

import * as codec from "./codec.js";
import { type Answer, Connection, type Log } from "./connection.js";
import { ClosedError, ProtocolMismatchError } from "./errors.js";
import { decodeMessage, encodeMessage, idBytes, type Message, type ReceivedMessage } from "./message.js";
import * as runtime from "./runtime.js";

export const PROTOCOL_VERSION = 1;
const EXIT_TIMEOUT_MILLIS = 30_000;
/** How long one request of a receive waits in the bridge at most. */
const RECEIVE_SLICE_MILLIS = 1_000;

/** How to start the bridge, and its client's configuration. */
export interface OpenOptions {
  /** The provider's keys, as the Java providers read them, such as `s3.bucket-name`. */
  readonly config?: Readonly<Record<string, string>>;
  /** The runtime folder; by default `RAWDATA_BRIDGE_RUNTIME`, then this platform's runtime package. */
  readonly runtime?: string;
  /** The whole command that starts the bridge, instead of a runtime. */
  readonly command?: readonly string[];
  /** The bridge's largest heap, as `-Xmx` takes it: at least three times the largest publish. Default `1g`. */
  readonly maxHeap?: string;
  /** More options of the JVM. */
  readonly javaOptions?: readonly string[];
  /** Where the bridge's log lines go; by default its warnings and errors to `console.warn`. */
  readonly log?: Log;
}

function expect(answer: Answer, field: number, what: string): Uint8Array {
  if (answer[0] !== field) {
    throw new ProtocolMismatchError(`Expected ${what}, got the result field ${answer[0]}`);
  }
  return answer[1];
}

function handleOf(answer: Answer): bigint {
  for (const [number, value] of codec.fields(expect(answer, codec.HANDLE, "a Handle"))) {
    if (number === 1 && !codec.isBytes(value)) {
      return value;
    }
  }
  return 0n;
}

function messagesOf(answer: Answer): [bigint, ReceivedMessage[]] {
  let batch = 0n;
  const messages: ReceivedMessage[] = [];
  for (const [number, value] of codec.fields(expect(answer, codec.MESSAGES, "Messages"))) {
    if (number === 1 && codec.isBytes(value)) {
      messages.push(decodeMessage(value));
    } else if (number === 2 && !codec.isBytes(value)) {
      batch = value;
    }
  }
  return [batch, messages];
}

function topicArgs(topic: string): codec.Writer {
  return new codec.Writer().string(1, topic);
}

/** Keeps an object reachable up to here, so that its finalizer cannot run before. */
function keepAlive(object: unknown): void {
  if (object === Symbol.for("rawdata-client.never")) {
    throw new Error("unreachable");
  }
}

function abortError(signal: AbortSignal): Error {
  return signal.reason instanceof Error ? signal.reason : new DOMException("The receive was aborted", "AbortError");
}

/**
 * A rawdata client in a bridge process of its own: topics of messages ordered by id, with producers, consumers,
 * cursors and metadata. `close()` (or `await using`) closes it and waits for the bridge to exit, which uploads the
 * Avro providers' windows. A client that is never closed does not keep Node running: when Node exits, the bridge's
 * input ends, and it closes its client and exits on its own.
 */
export class Client implements AsyncDisposable {
  private closing = false;
  private readonly handles = new FinalizationRegistry<bigint>((handle) => this.forget(handle));

  private constructor(
    private readonly connection: Connection,
    /** The bridge's version. */
    readonly bridgeVersion: string,
    /** The providers the bridge has. */
    readonly providers: readonly string[],
  ) {}

  /**
   * Starts the bridge and opens its client.
   *
   * @param provider `filesystem`, `gcs`, `s3`, `postgres`, `memory` or `discard`
   * @throws RuntimeNotFoundError no runtime, or the bridge did not start
   * @throws InvalidArgumentError the provider refuses its configuration, or the bridge lacks it
   * @throws UnsupportedError the bridge speaks another protocol version
   */
  static async open(provider: string, options: OpenOptions = {}): Promise<Client> {
    let command = options.command;
    if (command === undefined) {
      const folder = runtime.locate(options.runtime);
      command = [
        runtime.java(folder),
        `-Xmx${options.maxHeap ?? "1g"}`,
        "-XX:+UseSerialGC",
        ...(options.javaOptions ?? []),
        "-jar",
        `${folder}/${runtime.LAUNCHER}`,
      ];
    }
    const connection = await Connection.start(command, options.log);
    const args = new codec.Writer().number(2, PROTOCOL_VERSION);
    for (const [key, value] of Object.entries({ ...options.config, "rawdata.client.provider": provider })) {
      args.message(1, new codec.Writer().string(1, key).string(2, value));
    }
    let answer: Answer;
    try {
      answer = await connection.send(codec.OPEN, args);
    } catch (e) {
      connection.closeInput();
      await connection.waitForExit(5_000).catch(() => undefined);
      throw e;
    }
    if (answer[0] !== codec.OPENED) {
      await connection.kill();
      throw new ProtocolMismatchError("Open was not answered with Opened: the bridge is older than protocol 1");
    }
    let version = "";
    const providers: string[] = [];
    for (const [number, value] of codec.fields(answer[1])) {
      if (number === 2 && codec.isBytes(value)) {
        version = codec.text(value);
      } else if (number === 3 && codec.isBytes(value)) {
        providers.push(codec.text(value));
      }
    }
    return new Client(connection, version, providers);
  }

  /** @internal */
  send(call: number, args: codec.Writer): Promise<Answer> {
    if (this.closing) {
      return Promise.reject(new ClosedError("The client is closed"));
    }
    return this.connection.send(call, args);
  }

  /** @internal A handle whose owner is gone: closed in the bridge without waiting. */
  forget(handle: bigint): void {
    if (!this.closing) {
      this.connection.send(codec.CLOSE_HANDLE, new codec.Writer().number(1, handle)).catch(() => undefined);
    }
  }

  /** @internal */
  track(owner: object, handle: bigint): void {
    this.handles.register(owner, handle, owner);
  }

  /** @internal */
  untrack(owner: object): void {
    this.handles.unregister(owner);
  }

  /** A producer of a topic. Only one process writes a topic: a second one fails with `WriterConflictError`. */
  async producer(topic: string): Promise<Producer> {
    return new Producer(this, topic, handleOf(await this.send(codec.OPEN_PRODUCER, topicArgs(topic))));
  }

  /** A consumer of a topic, from its start, or after (or at, if inclusive) a cursor. */
  async consumer(topic: string, cursor?: Cursor): Promise<Consumer> {
    const args = topicArgs(topic).number(2, cursor?.handle ?? 0n);
    const answer = await this.send(codec.OPEN_CONSUMER, args);
    keepAlive(cursor); // the cursor's handle stays open in the bridge until the consumer is opened
    return new Consumer(this, topic, handleOf(answer));
  }

  /** A cursor at a message's id. */
  async cursorAtId(topic: string, id: string, inclusive = false): Promise<Cursor> {
    const args = topicArgs(topic).bytes(2, idBytes(id)).bool(4, inclusive);
    return new Cursor(this, handleOf(await this.send(codec.OPEN_CURSOR, args)));
  }

  /**
   * A cursor at a position, looked for within `toleranceSeconds` of a time; fails with `NoSuchPositionError` if it is
   * not found there.
   */
  async cursorAtPosition(
    topic: string,
    position: string,
    inclusive: boolean,
    approxTimestampMillis: number,
    toleranceSeconds: number,
  ): Promise<Cursor> {
    const seconds = Math.trunc(toleranceSeconds);
    const nanos = Math.round((toleranceSeconds - seconds) * 1e9);
    const args = topicArgs(topic)
      .string(3, position)
      .bool(4, inclusive)
      .number(5, approxTimestampMillis)
      .number(6, seconds)
      .number(7, nanos);
    return new Cursor(this, handleOf(await this.send(codec.OPEN_CURSOR, args)));
  }

  /** The topic's last message, or undefined. */
  async lastMessage(topic: string): Promise<ReceivedMessage | undefined> {
    const [, messages] = messagesOf(await this.send(codec.LAST_MESSAGE, topicArgs(topic)));
    return messages[0];
  }

  /** Uploads the topic's open window and waits (Avro providers); nothing to do for the others. */
  async flush(topic: string): Promise<void> {
    expect(await this.send(codec.FLUSH, topicArgs(topic)), codec.OK, "Ok");
  }

  /** The topic's metadata: named binary values. */
  metadata(topic: string): Metadata {
    return new Metadata(this, topic);
  }

  /** Whether `close` was called. */
  get closed(): boolean {
    return this.closing;
  }

  /** Closes the client (the Avro providers upload their windows) and waits for the bridge to exit. */
  async close(): Promise<void> {
    if (this.closing) {
      return;
    }
    this.closing = true;
    try {
      await this.connection.send(codec.CLOSE, new codec.Writer());
    } catch (e) {
      this.connection.closeInput();
      await this.connection.waitForExit(EXIT_TIMEOUT_MILLIS).catch(() => undefined); // the first error is the one to throw
      throw e;
    }
    this.connection.closeInput();
    await this.connection.waitForExit(EXIT_TIMEOUT_MILLIS);
  }

  [Symbol.asyncDispose](): Promise<void> {
    return this.close();
  }

  /** @internal Kills the bridge at once, as a crash does: for tests of recovery. */
  killBridge(): Promise<void> {
    return this.connection.kill();
  }
}

/** A producer of a topic. Its publishes are written in the order they are sent, also when they are not awaited one by one. */
export class Producer implements AsyncDisposable {
  private closed = false;

  /** @internal */
  constructor(
    private readonly client: Client,
    readonly topic: string,
    private readonly handle: bigint,
  ) {
    client.track(this, handle);
  }

  /**
   * Publishes messages; resolves once the provider has written them, as it writes every publish: the Avro providers
   * write them to the upload window's file, which survives a crash. Publishes not awaited keep their order.
   */
  async publish(messages: Iterable<Message>): Promise<void> {
    if (this.closed) {
      throw new ClosedError(`The producer of '${this.topic}' is closed`);
    }
    const args = new codec.Writer().number(1, this.handle);
    for (const message of messages) {
      args.message(2, encodeMessage(message));
    }
    expect(await this.client.send(codec.PUBLISH, args), codec.OK, "Ok");
  }

  /** Closes the producer, after its publishes. */
  async close(): Promise<void> {
    if (!this.closed) {
      this.closed = true;
      this.client.untrack(this);
      expect(await this.client.send(codec.CLOSE_HANDLE, new codec.Writer().number(1, this.handle)), codec.OK, "Ok");
    }
  }

  [Symbol.asyncDispose](): Promise<void> {
    return this.close();
  }
}

/** What a receive may be given: an `AbortSignal` that gives up waiting. */
export interface ReceiveOptions {
  readonly signal?: AbortSignal;
}

/**
 * A consumer of a topic, pulled with `receive` and `receiveUpTo`; its receives run one at a time, in the order they
 * are called. A batch is acknowledged with the next receive only once it was returned: a receive that fails or is
 * aborted loses nothing, the next one gets its messages again.
 */
export class Consumer implements AsyncDisposable {
  private closed = false;
  private delivered = 0n;
  private turn: Promise<unknown> = Promise.resolve();

  /** @internal */
  constructor(
    private readonly client: Client,
    readonly topic: string,
    private readonly handle: bigint,
  ) {
    client.track(this, handle);
  }

  /** The next message, waiting at most `timeoutMillis`; undefined if none came. */
  async receive(timeoutMillis: number, options: ReceiveOptions = {}): Promise<ReceivedMessage | undefined> {
    return (await this.receiveUpTo(1, timeoutMillis, options))[0];
  }

  /**
   * Up to `maxMessages`: waits at most `timeoutMillis` for the first, then takes those already there, at most 16 MiB
   * together or one larger message.
   */
  receiveUpTo(maxMessages: number, timeoutMillis: number, options: ReceiveOptions = {}): Promise<ReceivedMessage[]> {
    const received = this.turn.then(() => this.fetch(maxMessages, timeoutMillis, options.signal));
    this.turn = received.catch(() => undefined);
    return received;
  }

  /**
   * Receives in slices of at most RECEIVE_SLICE_MILLIS in the bridge, so that an aborted receive holds the consumer
   * for one slice at most, not its whole timeout.
   */
  private async fetch(maxMessages: number, timeoutMillis: number, signal?: AbortSignal): Promise<ReceivedMessage[]> {
    const deadline = Date.now() + Math.max(0, Math.trunc(timeoutMillis));
    for (;;) {
      const slice = Math.max(0, Math.min(RECEIVE_SLICE_MILLIS, deadline - Date.now()));
      const messages = await this.fetchSlice(maxMessages, slice, signal);
      if (messages.length > 0 || Date.now() >= deadline) {
        return messages;
      }
    }
  }

  private async fetchSlice(maxMessages: number, sliceMillis: number, signal?: AbortSignal): Promise<ReceivedMessage[]> {
    if (this.closed) {
      throw new ClosedError(`The consumer of '${this.topic}' is closed`);
    }
    signal?.throwIfAborted();
    const args = new codec.Writer()
      .number(1, this.handle)
      .number(2, Math.min(Math.max(1, Math.trunc(maxMessages)), 0xffffffff))
      .number(3, sliceMillis)
      .number(4, this.delivered);
    const answer = this.client.send(codec.RECEIVE, args);
    answer.catch(() => undefined); // an aborted slice's answer is not awaited
    if (signal === undefined) {
      return this.commit(await answer);
    }
    let onAbort: (() => void) | undefined;
    const aborted = new Promise<never>((_, reject) => {
      onAbort = () => reject(abortError(signal));
      signal.addEventListener("abort", onAbort, { once: true });
    });
    try {
      // An aborted receive commits nothing: its batch is answered again to the next receive.
      return this.commit(await Promise.race([answer, aborted]));
    } finally {
      signal.removeEventListener("abort", onAbort!);
    }
  }

  private commit(answer: Answer): ReceivedMessage[] {
    const [batch, messages] = messagesOf(answer);
    if (messages.length > 0) {
      this.delivered = batch;
    }
    return messages;
  }

  /**
   * Moves to the first message at or after a time (Unix milliseconds); what was read and not received is dropped. A
   * receive waiting meanwhile returns empty.
   */
  async seek(timestampMillis: number): Promise<void> {
    if (this.closed) {
      throw new ClosedError(`The consumer of '${this.topic}' is closed`);
    }
    const args = new codec.Writer().number(1, this.handle).number(2, timestampMillis);
    expect(await this.client.send(codec.SEEK, args), codec.OK, "Ok");
  }

  /** Closes the consumer. */
  async close(): Promise<void> {
    if (!this.closed) {
      this.closed = true;
      this.client.untrack(this);
      expect(await this.client.send(codec.CLOSE_HANDLE, new codec.Writer().number(1, this.handle)), codec.OK, "Ok");
    }
  }

  [Symbol.asyncDispose](): Promise<void> {
    return this.close();
  }

  /** The messages, as they come, waiting `timeoutMillis` at most for each batch; ends when a batch is empty. */
  async *[Symbol.asyncIterator](): AsyncGenerator<ReceivedMessage> {
    for (;;) {
      const batch = await this.receiveUpTo(1000, 1000);
      if (batch.length === 0) {
        return;
      }
      yield* batch;
    }
  }
}

/**
 * A place in a topic, made by `Client.cursorAtId` or `Client.cursorAtPosition`, for `Client.consumer`: the consumer
 * starts after it, or at it if it is inclusive. A cursor can open several consumers; it is closed in the bridge when
 * it is garbage-collected.
 */
export class Cursor {
  /** @internal */
  constructor(
    client: Client,
    /** @internal */ readonly handle: bigint,
  ) {
    client.track(this, handle);
  }
}

/** A topic's metadata: named binary values. */
export class Metadata {
  /** @internal */
  constructor(
    private readonly client: Client,
    readonly topic: string,
  ) {}

  /** The metadata's keys. */
  async keys(): Promise<string[]> {
    const payload = expect(await this.client.send(codec.METADATA_KEYS, topicArgs(this.topic)), codec.KEYS, "Keys");
    const keys: string[] = [];
    for (const [number, value] of codec.fields(payload)) {
      if (number === 1 && codec.isBytes(value)) {
        keys.push(codec.text(value));
      }
    }
    return keys;
  }

  /** The value of a key, or undefined. */
  async get(key: string): Promise<Uint8Array | undefined> {
    const answer = await this.client.send(codec.METADATA_GET, topicArgs(this.topic).string(2, key));
    for (const [number, value] of codec.fields(expect(answer, codec.VALUE, "a Value"))) {
      if (number === 1 && codec.isBytes(value)) {
        return Uint8Array.from(value);
      }
    }
    return undefined;
  }

  /** Puts the value of a key; a key is at most 127 bytes in UTF-8. */
  async put(key: string, value: Uint8Array): Promise<void> {
    const answer = await this.client.send(codec.METADATA_PUT, topicArgs(this.topic).string(2, key).bytes(3, value));
    expect(answer, codec.OK, "Ok");
  }

  /** Removes a key. */
  async remove(key: string): Promise<void> {
    expect(await this.client.send(codec.METADATA_REMOVE, topicArgs(this.topic).string(2, key)), codec.OK, "Ok");
  }
}


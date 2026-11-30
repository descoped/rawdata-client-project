/** The client, its producers, consumers, cursors and metadata. */

import * as codec from "./codec.js";
import { type Answer, Connection, type Log } from "./connection.js";
import { ClosedError, InvalidArgumentError, ProtocolMismatchError } from "./errors.js";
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
  /** Gives up opening: the bridge is killed, and `open` rejects with the signal's reason. */
  readonly signal?: AbortSignal;
}

/**
 * What every call may be given: an `AbortSignal` that gives up waiting for the bridge's answer. The call rejects
 * with the signal's reason; what it asked of the bridge may still be done (a publish may still be written), and a
 * producer, consumer or cursor the bridge opens for it is closed.
 */
export interface CallOptions {
  readonly signal?: AbortSignal;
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
  throw new ProtocolMismatchError("A Handle without a handle");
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
  return signal.reason instanceof Error ? signal.reason : new DOMException("The call was aborted", "AbortError");
}

/** The answer, or the signal's reason if it aborts first. */
function unlessAborted<T>(answer: Promise<T>, signal: AbortSignal | undefined): Promise<T> {
  if (signal === undefined) {
    return answer;
  }
  if (signal.aborted) {
    answer.catch(() => undefined); // let go: its failure fails no one
    return Promise.reject(abortError(signal)); // an abort event already fired is not fired again
  }
  return new Promise<T>((resolve, reject) => {
    const onAbort = () => reject(abortError(signal));
    signal.addEventListener("abort", onAbort, { once: true });
    answer.then(
      (value) => {
        signal.removeEventListener("abort", onAbort);
        resolve(value);
      },
      (error: unknown) => {
        signal.removeEventListener("abort", onAbort);
        reject(error);
      },
    );
  });
}

/** A whole number of a time or duration: a fraction is cut off; what is not a finite number is refused. */
function whole(value: number, what: string): number {
  if (!Number.isFinite(value)) {
    throw new InvalidArgumentError(`${what} is not a finite number: ${value}`);
  }
  return Math.trunc(value);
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
    options.signal?.throwIfAborted();
    const connection = await Connection.start(command, options.log);
    const args = new codec.Writer().number(2, PROTOCOL_VERSION);
    for (const [key, value] of Object.entries({ ...options.config, "rawdata.client.provider": provider })) {
      args.message(1, new codec.Writer().string(1, key).string(2, value));
    }
    let answer: Answer;
    try {
      answer = await unlessAborted(connection.send(codec.OPEN, args), options.signal);
    } catch (e) {
      if (options.signal?.aborted) {
        await connection.kill(); // the caller gave up: it holds nothing of the bridge
      } else {
        connection.closeInput();
        await connection.waitForExit(5_000).catch(() => undefined);
      }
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

  /** @internal A call that gives up when its signal aborts; an abandoned answer is let go. */
  call(call: number, args: codec.Writer, options: CallOptions = {}): Promise<Answer> {
    try {
      options.signal?.throwIfAborted();
    } catch (e) {
      return Promise.reject(e);
    }
    const answer = this.send(call, args);
    answer.catch(() => undefined); // an abandoned answer that fails fails no one
    return unlessAborted(answer, options.signal);
  }

  /** @internal Opens a handle; if the call gives up first, the handle the bridge opens is closed when it comes. */
  private async open(call: number, args: codec.Writer, options: CallOptions): Promise<bigint> {
    const answer = this.send(call, args);
    answer.catch(() => undefined);
    try {
      return handleOf(await unlessAborted(answer, options.signal));
    } catch (e) {
      if (options.signal?.aborted) {
        answer.then((late) => this.forget(handleOf(late))).catch(() => undefined);
      }
      throw e;
    }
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
  async producer(topic: string, options: CallOptions = {}): Promise<Producer> {
    options.signal?.throwIfAborted();
    return new Producer(this, topic, await this.open(codec.OPEN_PRODUCER, topicArgs(topic), options));
  }

  /** A consumer of a topic, from its start, or after (or at, if inclusive) a cursor. */
  async consumer(topic: string, cursor?: Cursor, options: CallOptions = {}): Promise<Consumer> {
    options.signal?.throwIfAborted();
    const args = topicArgs(topic).number(2, cursor?.handle ?? 0n);
    const handle = await this.open(codec.OPEN_CONSUMER, args, options);
    keepAlive(cursor); // the cursor's handle stays open in the bridge until the consumer is opened
    return new Consumer(this, topic, handle);
  }

  /** A cursor at a message's id. */
  async cursorAtId(topic: string, id: string, inclusive = false, options: CallOptions = {}): Promise<Cursor> {
    options.signal?.throwIfAborted();
    const args = topicArgs(topic).bytes(2, idBytes(id)).bool(4, inclusive);
    return new Cursor(this, await this.open(codec.OPEN_CURSOR, args, options));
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
    options: CallOptions = {},
  ): Promise<Cursor> {
    options.signal?.throwIfAborted();
    const tolerance = Math.max(0, whole(toleranceSeconds * 1e3, "The tolerance")); // in milliseconds
    const args = topicArgs(topic)
      .string(3, position)
      .bool(4, inclusive)
      .number(5, whole(approxTimestampMillis, "The time"))
      .number(6, Math.trunc(tolerance / 1e3))
      .number(7, (tolerance % 1e3) * 1e6);
    return new Cursor(this, await this.open(codec.OPEN_CURSOR, args, options));
  }

  /** The topic's last message, or undefined. */
  async lastMessage(topic: string, options: CallOptions = {}): Promise<ReceivedMessage | undefined> {
    const [, messages] = messagesOf(await this.call(codec.LAST_MESSAGE, topicArgs(topic), options));
    return messages[0];
  }

  /** Uploads the topic's open window and waits (Avro providers); nothing to do for the others. */
  async flush(topic: string, options: CallOptions = {}): Promise<void> {
    expect(await this.call(codec.FLUSH, topicArgs(topic), options), codec.OK, "Ok");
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
   * write them to the upload window's file, which survives a crash. Publishes not awaited keep the order they were
   * called in: each is sent when `publish` is called. A publish whose signal aborts is still written if it was sent.
   */
  async publish(messages: Iterable<Message>, options: CallOptions = {}): Promise<void> {
    if (this.closed) {
      throw new ClosedError(`The producer of '${this.topic}' is closed`);
    }
    const args = new codec.Writer().number(1, this.handle);
    for (const message of messages) {
      args.message(2, encodeMessage(message));
    }
    expect(await this.client.call(codec.PUBLISH, args, options), codec.OK, "Ok");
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
    const deadline = Date.now() + Math.max(0, whole(timeoutMillis, "The timeout"));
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
    const args = new codec.Writer()
      .number(1, this.handle)
      .number(2, Math.min(Math.max(1, whole(maxMessages, "The number of messages")), 0xffffffff))
      .number(3, sliceMillis)
      .number(4, this.delivered);
    // An aborted receive commits nothing: its batch is answered again to the next receive.
    return this.commit(await this.client.call(codec.RECEIVE, args, signal === undefined ? {} : { signal }));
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
  async seek(timestampMillis: number, options: CallOptions = {}): Promise<void> {
    if (this.closed) {
      throw new ClosedError(`The consumer of '${this.topic}' is closed`);
    }
    const args = new codec.Writer().number(1, this.handle).number(2, whole(timestampMillis, "The time"));
    expect(await this.client.call(codec.SEEK, args, options), codec.OK, "Ok");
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

  /** The messages, as they come, in batches of at most 1000; ends when no message came within a second. */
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
  async keys(options: CallOptions = {}): Promise<string[]> {
    const answer = await this.client.call(codec.METADATA_KEYS, topicArgs(this.topic), options);
    const keys: string[] = [];
    for (const [number, value] of codec.fields(expect(answer, codec.KEYS, "Keys"))) {
      if (number === 1 && codec.isBytes(value)) {
        keys.push(codec.text(value));
      }
    }
    return keys;
  }

  /** The value of a key, or undefined. */
  async get(key: string, options: CallOptions = {}): Promise<Uint8Array | undefined> {
    const answer = await this.client.call(codec.METADATA_GET, topicArgs(this.topic).string(2, key), options);
    for (const [number, value] of codec.fields(expect(answer, codec.VALUE, "a Value"))) {
      if (number === 1 && codec.isBytes(value)) {
        return Uint8Array.from(value);
      }
    }
    return undefined;
  }

  /** Puts the value of a key; a key is at most 127 bytes in UTF-8. */
  async put(key: string, value: Uint8Array, options: CallOptions = {}): Promise<void> {
    const args = topicArgs(this.topic).string(2, key).bytes(3, value);
    expect(await this.client.call(codec.METADATA_PUT, args, options), codec.OK, "Ok");
  }

  /** Removes a key. */
  async remove(key: string, options: CallOptions = {}): Promise<void> {
    expect(
      await this.client.call(codec.METADATA_REMOVE, topicArgs(this.topic).string(2, key), options),
      codec.OK,
      "Ok",
    );
  }
}

/**
 * The bridge process and its protocol: length-delimited `Request`s on its standard input, `Response`s on its standard
 * output, matched by id since they come in any order.
 */

import { type ChildProcessByStdio, spawn } from "node:child_process";
import type { Readable, Writable } from "node:stream";

import * as codec from "./codec.js";
import { BridgeEndedError, BY_CODE, ProtocolMismatchError, RawdataError, RuntimeNotFoundError } from "./errors.js";
import { idText } from "./message.js";

const MAX_FRAME = 513 * 1024 * 1024;

/** The result's field, and its message. */
export type Answer = [number, Uint8Array];

/** Where the bridge's log lines go: by default, warnings and errors to `console.warn`. */
export type Log = (level: "error" | "warn" | "info", line: string) => void;

const defaultLog: Log = (level, line) => {
  if (level !== "info") {
    console.warn(line);
  }
};

interface Waiting {
  resolve: (answer: Answer) => void;
  reject: (error: Error) => void;
}

function errorOf(payload: Uint8Array): RawdataError {
  let code = 0;
  let message = "";
  let topic: string | undefined;
  let id: string | undefined;
  for (const [number, value] of codec.fields(payload)) {
    if (number === 1 && !codec.isBytes(value)) {
      code = Number(value);
    } else if (number === 2 && codec.isBytes(value)) {
      message = codec.text(value);
    } else if (number === 3 && codec.isBytes(value) && value.length > 0) {
      topic = codec.text(value);
    } else if (number === 4 && codec.isBytes(value) && value.length === 16) {
      id = idText(value);
    }
  }
  const Kind = BY_CODE.get(code) ?? RawdataError;
  return new Kind(message, topic, id);
}

export { errorOf as _errorOf };

/**
 * Splits a stream into length-delimited frames. Chunks are kept as they come and joined once per frame, so a frame of
 * N bytes costs O(N) however small the chunks are.
 */
export class FrameReader {
  private chunks: Uint8Array[] = [];
  private buffered = 0;
  /** The length of the frame being read and where its bytes start, once its length is complete. */
  private frame: { start: number; length: number } | undefined;

  /** Takes more bytes; returns the frames complete with them. */
  push(chunk: Uint8Array): Uint8Array[] {
    if (chunk.length > 0) {
      this.chunks.push(chunk);
      this.buffered += chunk.length;
    }
    const frames: Uint8Array[] = [];
    for (;;) {
      if (this.frame === undefined) {
        const head = this.peek(Math.min(this.buffered, 10));
        let length: bigint;
        let start: number;
        try {
          [length, start] = codec.readVarint(head, 0);
        } catch (e) {
          if (head.length >= 10) {
            throw e;
          }
          return frames; // the length is not complete yet
        }
        if (length > BigInt(MAX_FRAME)) {
          throw new codec.ProtocolError(`A frame of ${length} bytes`);
        }
        this.frame = { start, length: Number(length) };
      }
      const { start, length } = this.frame;
      if (this.buffered < start + length) {
        return frames;
      }
      const joined = this.take(start + length);
      frames.push(joined.subarray(start));
      this.frame = undefined;
    }
  }

  /** The first bytes buffered, without taking them. */
  private peek(count: number): Uint8Array {
    const first = this.chunks[0];
    if (first !== undefined && first.length >= count) {
      return first.subarray(0, count);
    }
    const out = new Uint8Array(count);
    let offset = 0;
    for (const chunk of this.chunks) {
      if (offset >= count) {
        break;
      }
      const part = chunk.subarray(0, count - offset);
      out.set(part, offset);
      offset += part.length;
    }
    return out;
  }

  /** Takes the first bytes buffered, in one array of their own. */
  private take(count: number): Uint8Array {
    const out = new Uint8Array(count);
    let offset = 0;
    while (offset < count) {
      const chunk = this.chunks[0];
      if (chunk === undefined) {
        throw new codec.ProtocolError("A frame taken past what was read");
      }
      const needed = count - offset;
      if (chunk.length <= needed) {
        out.set(chunk, offset);
        offset += chunk.length;
        this.chunks.shift();
      } else {
        out.set(chunk.subarray(0, needed), offset);
        this.chunks[0] = chunk.subarray(needed);
        offset += needed;
      }
    }
    this.buffered -= count;
    return out;
  }

  /** Whether bytes of a frame are left over. */
  get partial(): boolean {
    return this.buffered > 0;
  }
}

export class Connection {
  private readonly process: ChildProcessByStdio<Writable, Readable, Readable>;
  private readonly waiting = new Map<bigint, Waiting>();
  private nextId = 0n;
  private ended: string | undefined;
  private inputClosed = false;
  /** How the bridge ended, once it has. */
  private exit: string | undefined;
  readonly exited: Promise<number | null>;

  private constructor(process: ChildProcessByStdio<Writable, Readable, Readable>, log: Log) {
    this.process = process;
    const reader = new FrameReader();
    process.stdout.on("data", (chunk: Buffer) => {
      try {
        for (const frame of reader.push(chunk)) {
          this.answer(frame);
        }
      } catch (e) {
        this.end(`Reading the bridge's answers failed: ${(e as Error).message}`);
        process.kill();
      }
    });
    let pending = "";
    process.stderr.setEncoding("utf8");
    const forward = (line: string) =>
      log(line.includes(" ERROR ") ? "error" : line.includes(" WARN ") ? "warn" : "info", line);
    process.stderr.on("data", (chunk: string) => {
      const lines = (pending + chunk).split(/\r?\n/);
      pending = lines.pop() ?? "";
      for (const line of lines) {
        forward(line);
      }
    });
    process.stderr.on("end", () => {
      if (pending !== "") {
        forward(pending); // the last line, without a newline
        pending = "";
      }
    });
    process.stdin.on("error", () => {
      // a bridge that ended: the waiting requests fail with the reason the exit gives
    });
    process.on("error", (e) => {
      // after the start, only a failed kill: the connection ends now, and the bridge, whose input ends, exits
      this.end(`The bridge failed: ${e.message}`);
      this.closeInput();
    });
    this.exited = new Promise((resolve) => {
      process.on("close", (status, signal) => {
        this.exit = signal ? `The bridge ended by ${signal}` : `The bridge ended with status ${status}`;
        this.end(this.exit);
        resolve(status);
      });
    });
    this.idle();
  }

  static start(command: readonly string[], log: Log = defaultLog): Promise<Connection> {
    return new Promise((resolve, reject) => {
      const [program, ...args] = command;
      if (program === undefined) {
        reject(new RuntimeNotFoundError("An empty command"));
        return;
      }
      const child = spawn(program, args, { stdio: ["pipe", "pipe", "pipe"], windowsHide: true });
      child.once("error", (e) =>
        reject(new RuntimeNotFoundError(`The bridge did not start (${command.join(" ")}): ${e.message}`)),
      );
      child.once("spawn", () => resolve(new Connection(child, log)));
    });
  }

  /** While requests wait, the bridge keeps Node running; while none do, it does not. */
  private busy(): void {
    this.process.ref();
    for (const stream of this.pipes()) {
      stream.ref?.();
    }
  }

  private idle(): void {
    this.process.unref();
    for (const stream of this.pipes()) {
      stream.unref?.();
    }
  }

  /** The pipes, which are sockets that can be ref'd and unref'd. */
  private pipes(): { ref?: () => void; unref?: () => void }[] {
    return [this.process.stdin, this.process.stdout, this.process.stderr] as { ref?: () => void; unref?: () => void }[];
  }

  /**
   * Sends a request; its answer. The request is queued in Node's memory until the bridge reads it: publishes not
   * awaited one by one all wait there.
   */
  send(call: number, args: codec.Writer): Promise<Answer> {
    if (this.ended !== undefined) {
      return Promise.reject(new BridgeEndedError(this.ended));
    }
    if (this.inputClosed) {
      return Promise.reject(new BridgeEndedError("The bridge's input is closed"));
    }
    const id = ++this.nextId;
    const frame = new codec.Writer().number(codec.REQUEST_ID, id).message(call, args).toBytes();
    const answer = new Promise<Answer>((resolve, reject) => this.waiting.set(id, { resolve, reject }));
    if (this.waiting.size === 1) {
      this.busy();
    }
    this.process.stdin.write(codec.varint(frame.length));
    this.process.stdin.write(frame);
    return answer;
  }

  private answer(frame: Uint8Array): void {
    let id = 0n;
    let result: Answer | undefined;
    for (const [number, value] of codec.fields(frame)) {
      if (number === codec.RESPONSE_ID && !codec.isBytes(value)) {
        id = value;
      } else if (codec.isBytes(value)) {
        result = [number, value];
      }
    }
    const waiting = this.waiting.get(id);
    if (waiting === undefined) {
      return;
    }
    this.waiting.delete(id);
    if (this.waiting.size === 0) {
      this.idle();
    }
    if (result === undefined) {
      waiting.reject(new ProtocolMismatchError("An answer without a result"));
    } else if (result[0] === codec.ERROR) {
      waiting.reject(errorOf(result[1]));
    } else {
      waiting.resolve(result);
    }
  }

  private end(reason: string): void {
    if (this.ended !== undefined) {
      return;
    }
    this.ended = reason;
    const waiting = [...this.waiting.values()];
    this.waiting.clear();
    for (const request of waiting) {
      request.reject(new BridgeEndedError(reason));
    }
    this.idle();
  }

  /** Ends the bridge's input: a bridge whose input ends closes its client and exits. */
  closeInput(): void {
    if (!this.inputClosed) {
      this.inputClosed = true;
      this.process.stdin.end();
    }
  }

  /** Waits at most this long for the bridge to exit, then kills it. */
  async waitForExit(timeoutMillis: number): Promise<void> {
    this.busy();
    let timer: NodeJS.Timeout | undefined;
    const timedOut = new Promise<"timeout">((resolve) => {
      timer = setTimeout(() => resolve("timeout"), timeoutMillis);
    });
    const status = await Promise.race([this.exited, timedOut]);
    clearTimeout(timer);
    this.idle();
    if (status === "timeout") {
      this.process.kill("SIGKILL");
      await this.exited;
      throw new BridgeEndedError(`The bridge did not exit within ${timeoutMillis} ms: killed`);
    }
    if (status !== 0) {
      throw new BridgeEndedError(this.exit ?? `The bridge ended with status ${status}`);
    }
  }

  /** Kills the bridge at once, as a crash does. */
  async kill(): Promise<void> {
    this.process.kill("SIGKILL");
    await this.exited;
  }
}

/**
 * The rawdata client for TypeScript and Node.js: ordered streams of raw data messages on S3, GCS, a file system or
 * PostgreSQL, through the rawdata bridge, a Java process this package starts on a runtime of its own.
 */

export type { CallOptions, OpenOptions, ReceiveOptions } from "./client.js";
export { Client, Consumer, Cursor, Metadata, PROTOCOL_VERSION, Producer } from "./client.js";
export type { Log } from "./connection.js";
export * from "./errors.js";
export type { Message, ReceivedMessage } from "./message.js";
export { beginningOf, timestampMillis } from "./message.js";
export { RUNTIME_ENV } from "./runtime.js";

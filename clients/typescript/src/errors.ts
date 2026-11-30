/** The client's errors: one class for each error code of the bridge, and the client's own. */

export type ErrorKind =
  | "internal"
  | "invalid_argument"
  | "rawdata"
  | "closed"
  | "writer_conflict"
  | "duplicate_id"
  | "no_such_position"
  | "null_argument"
  | "illegal_state"
  | "unsupported"
  | "no_such_handle"
  | "bridge_ended"
  | "runtime"
  | "protocol";

/** A failure of the rawdata client, with the topic and the id where the bridge names them. */
export class RawdataError extends Error {
  override name = "RawdataError";
  readonly kind: ErrorKind = "internal";

  constructor(
    message: string,
    readonly topic?: string,
    readonly id?: string,
  ) {
    super(message);
  }
}

/** An argument the API refuses: a limit, a topic name, a NUL or an unpaired surrogate, a provider the bridge lacks. */
export class InvalidArgumentError extends RawdataError {
  override name = "InvalidArgumentError";
  override readonly kind = "invalid_argument";
}
/** The store failed, does not exist, or refused the credentials. */
export class StoreError extends RawdataError {
  override name = "StoreError";
  override readonly kind = "rawdata";
}
/** The client, producer or consumer is closed. */
export class ClosedError extends RawdataError {
  override name = "ClosedError";
  override readonly kind = "closed";
}
/** Another process writes the topic: only one process writes a topic. */
export class WriterConflictError extends RawdataError {
  override name = "WriterConflictError";
  override readonly kind = "writer_conflict";
}
/** The id is taken by another message of the topic. */
export class DuplicateIdError extends RawdataError {
  override name = "DuplicateIdError";
  override readonly kind = "duplicate_id";
}
/** A cursor's position is not in the topic. */
export class NoSuchPositionError extends RawdataError {
  override name = "NoSuchPositionError";
  override readonly kind = "no_such_position";
}
/** A required argument is absent. */
export class NullArgumentError extends RawdataError {
  override name = "NullArgumentError";
  override readonly kind = "null_argument";
}
/** A call the client's state does not allow. */
export class IllegalStateError extends RawdataError {
  override name = "IllegalStateError";
  override readonly kind = "illegal_state";
}
/** A call the provider does not support, or a protocol version the bridge does not speak. */
export class UnsupportedError extends RawdataError {
  override name = "UnsupportedError";
  override readonly kind = "unsupported";
}
/** The handle of a producer, consumer or cursor is not open in the bridge. */
export class NoSuchHandleError extends RawdataError {
  override name = "NoSuchHandleError";
  override readonly kind = "no_such_handle";
}
/** The bridge process ended: it exited, crashed or was killed. Every call after it fails. */
export class BridgeEndedError extends RawdataError {
  override name = "BridgeEndedError";
  override readonly kind = "bridge_ended";
}
/** The bridge's runtime could not be found or started. */
export class RuntimeNotFoundError extends RawdataError {
  override name = "RuntimeNotFoundError";
  override readonly kind = "runtime";
}
/** The bridge answered something this client does not understand. */
export class ProtocolMismatchError extends RawdataError {
  override name = "ProtocolMismatchError";
  override readonly kind = "protocol";
}

type ErrorClass = new (message: string, topic?: string, id?: string) => RawdataError;

/** By the code of the bridge's Error, as numbered in rawdata_bridge.proto. */
export const BY_CODE: ReadonlyMap<number, ErrorClass> = new Map<number, ErrorClass>([
  [0, RawdataError],
  [1, InvalidArgumentError],
  [2, StoreError],
  [3, ClosedError],
  [4, WriterConflictError],
  [5, DuplicateIdError],
  [6, NoSuchPositionError],
  [7, NullArgumentError],
  [8, IllegalStateError],
  [9, UnsupportedError],
  [10, NoSuchHandleError],
]);

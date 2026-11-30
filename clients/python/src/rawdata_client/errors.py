"""The client's errors: one class for each error code of the bridge, and the client's own."""

from __future__ import annotations

import uuid


class RawdataError(Exception):
    """A failure of the rawdata client, with the topic and the id where the bridge names them."""

    kind = "internal"

    def __init__(self, message: str, topic: str | None = None, id: uuid.UUID | None = None) -> None:
        super().__init__(message)
        self.message = message
        self.topic = topic
        self.id = id


class InvalidArgumentError(RawdataError, ValueError):
    """An argument the API refuses: a limit, a topic name, a NUL in a position, a provider the bridge lacks."""

    kind = "invalid_argument"


class StoreError(RawdataError):
    """The store failed, does not exist, or refused the credentials."""

    kind = "rawdata"


class ClosedError(RawdataError):
    """The client, producer or consumer is closed."""

    kind = "closed"


class WriterConflictError(RawdataError):
    """Another process writes the topic: only one process writes a topic."""

    kind = "writer_conflict"


class DuplicateIdError(RawdataError):
    """The id is taken by another message of the topic."""

    kind = "duplicate_id"


class NoSuchPositionError(RawdataError):
    """A cursor's position is not in the topic."""

    kind = "no_such_position"


class NullArgumentError(RawdataError, ValueError):
    """A required argument is absent."""

    kind = "null_argument"


class IllegalStateError(RawdataError):
    """A call the client's state does not allow."""

    kind = "illegal_state"


class UnsupportedError(RawdataError):
    """A call the provider does not support, or a protocol version the bridge does not speak."""

    kind = "unsupported"


class NoSuchHandleError(RawdataError):
    """The handle of a producer, consumer or cursor is not open in the bridge."""

    kind = "no_such_handle"


class BridgeEndedError(RawdataError):
    """The bridge process ended: it exited, crashed or was killed. Every call after it fails."""

    kind = "bridge_ended"


class RuntimeNotFoundError(RawdataError):
    """The bridge's runtime could not be found or started."""

    kind = "runtime"


class ProtocolMismatchError(RawdataError):
    """The bridge answered something this client does not understand."""

    kind = "protocol"


# By the code of the bridge's Error, as numbered in rawdata_bridge.proto
BY_CODE: dict[int, type[RawdataError]] = {
    0: RawdataError,
    1: InvalidArgumentError,
    2: StoreError,
    3: ClosedError,
    4: WriterConflictError,
    5: DuplicateIdError,
    6: NoSuchPositionError,
    7: NullArgumentError,
    8: IllegalStateError,
    9: UnsupportedError,
    10: NoSuchHandleError,
}

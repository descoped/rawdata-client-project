"""The rawdata client for Python: topics of messages ordered by UUIDv7 id, with binary contents and per-topic
metadata, stored in S3, GCS, a file system or PostgreSQL. It runs the Java rawdata client in a bridge process of its
own, so every provider behaves as it does in Java.

    from rawdata_client import Client, Message

    with Client.open("filesystem", {"filesystem.storage-folder": "/var/lib/app/topics",
                                    "local-temp-folder": "/var/lib/app/buffer"}) as client:
        with client.producer("events") as producer:
            producer.publish([Message("event-1", {"payload": b"hello"})])
        client.flush("events")
        for message in client.consumer("events").receive_up_to(100, timeout=5):
            print(message.id, message.position)
"""

from ._runtime import RUNTIME_ENV
from .client import PROTOCOL_VERSION, Client, Consumer, Cursor, Metadata, Producer, Publication
from .errors import (
    BridgeEndedError,
    ClosedError,
    DuplicateIdError,
    IllegalStateError,
    InvalidArgumentError,
    NoSuchHandleError,
    NoSuchPositionError,
    NullArgumentError,
    ProtocolMismatchError,
    RawdataError,
    RuntimeNotFoundError,
    StoreError,
    UnsupportedError,
    WriterConflictError,
)
from .message import Message, beginning_of, timestamp_millis

__all__ = [
    "PROTOCOL_VERSION",
    "RUNTIME_ENV",
    "BridgeEndedError",
    "Client",
    "ClosedError",
    "Consumer",
    "Cursor",
    "DuplicateIdError",
    "IllegalStateError",
    "InvalidArgumentError",
    "Message",
    "Metadata",
    "NoSuchHandleError",
    "NoSuchPositionError",
    "NullArgumentError",
    "Producer",
    "ProtocolMismatchError",
    "Publication",
    "RawdataError",
    "RuntimeNotFoundError",
    "StoreError",
    "UnsupportedError",
    "WriterConflictError",
    "beginning_of",
    "timestamp_millis",
]

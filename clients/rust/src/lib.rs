//! # rawdata-client
//!
//! The rawdata client for Rust: topics of messages ordered by UUIDv7 id, with binary contents and per-topic metadata,
//! stored in S3, GCS, a file system or PostgreSQL. The client runs the Java rawdata client in a bridge process of its
//! own, through the bridge's protocol on the process's standard input and output, so every provider behaves as it
//! does in Java: the same contract tests run through the bridge.
//!
//! ```no_run
//! use rawdata_client::{Client, Message};
//! use std::time::Duration;
//!
//! # fn main() -> rawdata_client::Result<()> {
//! let client = Client::builder()
//!     .provider("filesystem")
//!     .config("filesystem.storage-folder", "/var/lib/myapp/topics")
//!     .config("local-temp-folder", "/var/lib/myapp/buffer") // must outlive the process
//!     .open()?;
//! let producer = client.producer("events")?;
//! producer.publish(&[Message::new("event-1").with_data("payload", b"hello".to_vec())])?;
//! producer.close()?;
//! client.flush("events")?;
//!
//! let consumer = client.consumer("events", None)?;
//! for message in consumer.receive_up_to(100, Duration::from_secs(5))? {
//!     println!("{} {}", message.id().unwrap(), message.position());
//! }
//! client.close()?;
//! # Ok(())
//! # }
//! ```
//!
//! ## The bridge's runtime
//!
//! The bridge runs on a Java runtime of its own, a folder made by the bridge's `build-runtime`. The client starts it
//! from, in this order: [`ClientBuilder::runtime`], the environment variable `RAWDATA_BRIDGE_RUNTIME`, the cache
//! (`~/.cache/rawdata/<version>/<platform>`), or, with the default feature `download`, a download of the prebuilt
//! runtime of this version from the GitHub release, checked against the SHA-256 pinned in this crate. In production,
//! put the runtime in the image and set `RAWDATA_BRIDGE_RUNTIME`, so nothing is downloaded at run time.
//!
//! ## What the client can rely on
//!
//! - A publish that returned is written as the provider writes every publish: the Avro providers write it to the
//!   upload window's file in `local-temp-folder`, which survives a crash of the bridge or of this process.
//! - [`Client::close`] closes the client (the windows are uploaded) and waits for the bridge to exit; dropping the
//!   last clone sends the same close without waiting, and the bridge finishes on its own.
//! - Only one process writes a topic: a second one fails with [`ErrorKind::WriterConflict`].
//! - A receive that fails or is cancelled on this side loses no message: the bridge answers it again.
//! - No call writes to the bridge itself: requests are queued in the order they are sent and written by a thread of
//!   the connection's own. A call waits only for its turn while 64 MiB of requests wait for the bridge, and a `Drop`
//!   never waits. A bridge that stops reading blocks no `Drop`, and no task of the async API.
//!
//! ## Errors
//!
//! Every call fails with [`ErrorKind::Closed`] if the client is closed, [`ErrorKind::BridgeEnded`] if the bridge
//! ended (it exited, crashed or was killed: the message says how), [`ErrorKind::Rawdata`] if the store failed, and
//! [`ErrorKind::InvalidArgument`] or [`ErrorKind::NullArgument`] for an argument the API refuses. A call's own
//! failures are on its documentation.
//!
//! ## Features
//!
//! - `download` (default): download the prebuilt runtime on first use.
//! - `tokio`: `AsyncClient`, an async API whose calls await their turn and their answer without a thread, and
//!   whose futures are cancel-safe.

mod client;
mod connection;
mod error;
mod message;
mod runtime;

#[cfg(feature = "download")]
mod checksums;

#[cfg(feature = "tokio")]
mod asynchronous;

#[allow(clippy::all, clippy::pedantic, missing_docs, dead_code)]
mod pb {
    include!("generated/descoped.rawdata.bridge.v1.rs");
}

pub use client::{Client, ClientBuilder, Consumer, Cursor, Metadata, PROTOCOL_VERSION, Producer, Publication};
pub use error::{Error, ErrorKind, Result};
pub use message::{Id, Message};
pub use runtime::RUNTIME_ENV;

#[cfg(feature = "tokio")]
pub use asynchronous::{AsyncClient, AsyncConsumer, AsyncMetadata, AsyncProducer};

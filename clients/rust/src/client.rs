use crate::connection::{Connection, Pending};
use crate::message::{Id, Message};
use crate::pb::{self, request::Call, response};
use crate::runtime;
use crate::{Error, Result};
use std::path::PathBuf;
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// The protocol version this client speaks.
pub const PROTOCOL_VERSION: u32 = 1;

/// How long [`Client::close`] waits for the bridge to exit after `Close` was answered.
const EXIT_TIMEOUT: Duration = Duration::from_secs(30);

/// Starts a [`Client`]: the provider, its configuration, and how to start the bridge.
#[derive(Debug, Clone)]
pub struct ClientBuilder {
    configuration: Vec<(String, String)>,
    runtime: Option<PathBuf>,
    command: Option<Vec<String>>,
    max_heap: String,
    java_options: Vec<String>,
}

impl ClientBuilder {
    /// The provider the bridge runs: `filesystem`, `gcs`, `s3`, `postgres`, `memory` or `discard`.
    pub fn provider(self, provider: impl Into<String>) -> ClientBuilder {
        self.config("rawdata.client.provider", provider)
    }

    /// A key of the provider's configuration, as the Java providers read it, such as `s3.bucket` or
    /// `local-temp-folder`.
    pub fn config(mut self, key: impl Into<String>, value: impl Into<String>) -> ClientBuilder {
        let key = key.into();
        self.configuration.retain(|(k, _)| *k != key);
        self.configuration.push((key, value.into()));
        self
    }

    /// The runtime folder to start the bridge from, as `build-runtime` makes it; by default `RAWDATA_BRIDGE_RUNTIME`,
    /// then the cached runtime of this version, then a download of it (feature `download`).
    pub fn runtime(mut self, folder: impl Into<PathBuf>) -> ClientBuilder {
        self.runtime = Some(folder.into());
        self
    }

    /// The whole command that starts the bridge, instead of a runtime, such as
    /// `["java", "-jar", "rawdata-bridge-3.2.0/rawdata-bridge-3.2.0.jar"]`.
    pub fn command<I, S>(mut self, command: I) -> ClientBuilder
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.command = Some(command.into_iter().map(Into::into).collect());
        self
    }

    /// The bridge's largest heap, as `-Xmx` takes it; by default `1g`. Give it at least three times the largest
    /// publish, plus 16 MiB for each consumer.
    pub fn max_heap(mut self, heap: impl Into<String>) -> ClientBuilder {
        self.max_heap = heap.into();
        self
    }

    /// One more option for the bridge's JVM.
    pub fn java_option(mut self, option: impl Into<String>) -> ClientBuilder {
        self.java_options.push(option.into());
        self
    }

    fn bridge_command(&self) -> Result<Command> {
        if let Some(words) = &self.command {
            let (program, arguments) = words.split_first().ok_or_else(|| Error::runtime("An empty command"))?;
            let mut command = Command::new(program);
            command.args(arguments);
            return Ok(command);
        }
        let folder = runtime::locate(self.runtime.as_deref())?;
        let mut command = Command::new(runtime::java(&folder));
        command
            .arg(format!("-Xmx{}", self.max_heap))
            .arg("-XX:+UseSerialGC")
            .args(&self.java_options);
        command.arg("-jar").arg(folder.join(runtime::LAUNCHER));
        Ok(command)
    }

    /// Starts the bridge and opens its client.
    ///
    /// Fails with [`ErrorKind::Runtime`](crate::ErrorKind::Runtime) if no runtime is found or the bridge does not start,
    /// [`ErrorKind::InvalidArgument`](crate::ErrorKind::InvalidArgument) if the provider refuses its configuration or the bridge lacks it, and
    /// [`ErrorKind::Unsupported`](crate::ErrorKind::Unsupported) if the bridge speaks another protocol version.
    pub fn open(self) -> Result<Client> {
        let connection = Connection::start(self.bridge_command()?)?;
        let open = pb::Open {
            configuration: self.configuration.into_iter().collect(),
            protocol_version: PROTOCOL_VERSION,
        };
        let opened = match connection.call(Call::Open(open)) {
            Ok(response::Result::Opened(opened)) => opened,
            Ok(other) => {
                connection.kill();
                return Err(Error::protocol(format!(
                    "Open was answered with {other:?}: the bridge is older than protocol 1"
                )));
            }
            Err(e) => {
                connection.close_input();
                let _ = connection.wait_for_exit(Duration::from_secs(5));
                return Err(e);
            }
        };
        Ok(Client {
            inner: Arc::new(Inner {
                connection,
                closed: AtomicBool::new(false),
                bridge_version: opened.bridge_version,
                providers: opened.providers,
            }),
        })
    }
}

pub(crate) struct Inner {
    connection: Connection,
    closed: AtomicBool,
    bridge_version: String,
    providers: Vec<String>,
}

impl Inner {
    fn call(&self, call: Call) -> Result<response::Result> {
        if self.closed.load(Ordering::Acquire) {
            return Err(Error::closed("The client"));
        }
        self.connection.call(call)
    }

    fn send(&self, call: Call) -> Result<Pending> {
        if self.closed.load(Ordering::Acquire) {
            return Err(Error::closed("The client"));
        }
        self.connection.send(call)
    }

    /// Closes a handle without waiting: for `Drop`.
    fn forget(&self, handle: u64) {
        if !self.closed.load(Ordering::Acquire) {
            let _ = self.connection.send(Call::CloseHandle(pb::CloseHandle { handle }));
        }
    }

    fn close(&self) -> Result<()> {
        if self.closed.swap(true, Ordering::AcqRel) {
            return Ok(());
        }
        let closed = self.connection.call(Call::Close(pb::Close {}));
        self.connection.close_input();
        let exited = self.connection.wait_for_exit(EXIT_TIMEOUT);
        closed.map(|_| ()).and(exited)
    }
}

impl Drop for Inner {
    fn drop(&mut self) {
        if !self.closed.swap(true, Ordering::AcqRel) {
            // Without waiting: the bridge closes its client (uploading the windows) when its input ends, also after
            // this process exits.
            let _ = self.connection.send(Call::Close(pb::Close {}));
            self.connection.close_input();
        }
    }
}

fn handle_of(answer: response::Result) -> Result<u64> {
    match answer {
        response::Result::Handle(handle) => Ok(handle.handle),
        other => Err(Error::protocol(format!("Expected a Handle, got {other:?}"))),
    }
}

fn ok(answer: response::Result) -> Result<()> {
    match answer {
        response::Result::Ok(_) => Ok(()),
        other => Err(Error::protocol(format!("Expected Ok, got {other:?}"))),
    }
}

fn messages_of(answer: response::Result) -> Result<(u64, Vec<Message>)> {
    match answer {
        response::Result::Messages(messages) => {
            let batch = messages.batch;
            let messages = messages
                .messages
                .into_iter()
                .map(Message::from_pb)
                .collect::<Result<Vec<_>>>()?;
            Ok((batch, messages))
        }
        other => Err(Error::protocol(format!("Expected Messages, got {other:?}"))),
    }
}

/// A rawdata client in a bridge process of its own: topics of messages ordered by id, with producers, consumers,
/// cursors and metadata. Cheap to clone; every clone is the same client. Thread-safe.
///
/// [`Client::close`] closes it and waits for the bridge to exit, which uploads the Avro providers' windows; dropping
/// the last clone closes it without waiting.
#[derive(Clone)]
pub struct Client {
    inner: Arc<Inner>,
}

impl std::fmt::Debug for Client {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Client")
            .field("bridge_version", &self.inner.bridge_version)
            .field("providers", &self.inner.providers)
            .finish()
    }
}

impl Client {
    /// A builder of a client.
    pub fn builder() -> ClientBuilder {
        ClientBuilder {
            configuration: Vec::new(),
            runtime: None,
            command: None,
            max_heap: "1g".into(),
            java_options: Vec::new(),
        }
    }

    /// The bridge's version, such as `3.2.0`.
    pub fn bridge_version(&self) -> &str {
        &self.inner.bridge_version
    }

    /// The providers the bridge has.
    pub fn providers(&self) -> &[String] {
        &self.inner.providers
    }

    /// A producer of a topic. Only one process writes a topic: a second one fails with
    /// [`ErrorKind::WriterConflict`](crate::ErrorKind::WriterConflict).
    pub fn producer(&self, topic: &str) -> Result<Producer> {
        let handle = handle_of(self.inner.call(Call::OpenProducer(pb::OpenProducer {
            topic: Some(topic.into()),
        }))?)?;
        Ok(Producer {
            client: Arc::clone(&self.inner),
            topic: topic.into(),
            handle,
            closed: AtomicBool::new(false),
        })
    }

    /// A consumer of a topic, from its start, or after (or at, if inclusive) a cursor.
    pub fn consumer(&self, topic: &str, cursor: Option<&Cursor>) -> Result<Consumer> {
        let open = pb::OpenConsumer {
            topic: Some(topic.into()),
            cursor: cursor.map_or(0, |cursor| cursor.handle),
        };
        let handle = handle_of(self.inner.call(Call::OpenConsumer(open))?)?;
        Ok(Consumer {
            client: Arc::clone(&self.inner),
            topic: topic.into(),
            handle,
            closed: AtomicBool::new(false),
            delivered: AtomicU64::new(0),
            turn: Mutex::new(()),
        })
    }

    /// A cursor at a message's id.
    pub fn cursor_at_id(&self, topic: &str, id: Id, inclusive: bool) -> Result<Cursor> {
        let open = pb::OpenCursor {
            topic: Some(topic.into()),
            id: id.as_bytes().to_vec(),
            inclusive,
            ..Default::default()
        };
        self.cursor(open)
    }

    /// A cursor at a position, looked for around a time: from `approx_timestamp_millis - tolerance` to
    /// `approx_timestamp_millis + tolerance`. Fails with [`ErrorKind::NoSuchPosition`](crate::ErrorKind::NoSuchPosition) if it is not found there.
    pub fn cursor_at_position(
        &self,
        topic: &str,
        position: &str,
        inclusive: bool,
        approx_timestamp_millis: i64,
        tolerance: Duration,
    ) -> Result<Cursor> {
        let open = pb::OpenCursor {
            topic: Some(topic.into()),
            position: Some(position.into()),
            inclusive,
            approx_timestamp: approx_timestamp_millis,
            tolerance_seconds: i64::try_from(tolerance.as_secs()).unwrap_or(i64::MAX),
            tolerance_nanos: i32::try_from(tolerance.subsec_nanos()).unwrap_or(0),
            ..Default::default()
        };
        self.cursor(open)
    }

    fn cursor(&self, open: pb::OpenCursor) -> Result<Cursor> {
        let handle = handle_of(self.inner.call(Call::OpenCursor(open))?)?;
        Ok(Cursor {
            client: Arc::clone(&self.inner),
            handle,
        })
    }

    /// The topic's last message, or `None` if it has none.
    pub fn last_message(&self, topic: &str) -> Result<Option<Message>> {
        let (_, messages) = messages_of(self.inner.call(Call::LastMessage(pb::LastMessage {
            topic: Some(topic.into()),
        }))?)?;
        Ok(messages.into_iter().next())
    }

    /// Uploads the topic's open window and waits (Avro providers); nothing to do for the others.
    pub fn flush(&self, topic: &str) -> Result<()> {
        ok(self.inner.call(Call::Flush(pb::Flush {
            topic: Some(topic.into()),
        }))?)
    }

    /// The topic's metadata: named binary values.
    pub fn metadata(&self, topic: &str) -> Metadata {
        Metadata {
            client: Arc::clone(&self.inner),
            topic: topic.into(),
        }
    }

    /// Closes the client (the Avro providers upload their windows, waiting at most `avro-file.close-timeout-seconds`)
    /// and waits for the bridge to exit. Every call after it fails with [`ErrorKind::Closed`](crate::ErrorKind::Closed).
    pub fn close(&self) -> Result<()> {
        self.inner.close()
    }

    /// Whether the client is closed.
    pub fn is_closed(&self) -> bool {
        self.inner.closed.load(Ordering::Acquire)
    }

    /// Kills the bridge at once, as a crash does: for tests of recovery.
    #[doc(hidden)]
    pub fn kill_bridge(&self) {
        self.inner.connection.kill();
    }
}

/// A producer of a topic. Its publishes run in the order they are sent, also when [`Producer::send`] does not wait
/// for each one. Dropping it closes it without waiting.
pub struct Producer {
    client: Arc<Inner>,
    topic: String,
    handle: u64,
    closed: AtomicBool,
}

/// A publish sent and not yet answered.
#[must_use = "a publish is only known to be written when its answer is Ok"]
pub struct Publication {
    pending: Pending,
}

impl Publication {
    /// Waits until the provider has written the publish.
    pub fn wait(self) -> Result<()> {
        ok(self.pending.wait()?)
    }
}

impl Producer {
    /// The topic.
    pub fn topic(&self) -> &str {
        &self.topic
    }

    /// Publishes messages and waits until the provider has written them, as it writes every publish: the Avro
    /// providers write them to the upload window's file, which survives a crash.
    pub fn publish(&self, messages: &[Message]) -> Result<()> {
        self.send(messages)?.wait()
    }

    /// Sends a publish without waiting for it; the publishes of a producer are written in the order sent.
    pub fn send(&self, messages: &[Message]) -> Result<Publication> {
        if self.closed.load(Ordering::Acquire) {
            return Err(Error::closed(&format!("The producer of '{}'", self.topic)));
        }
        let publish = pb::Publish {
            handle: self.handle,
            messages: messages.iter().map(Message::to_pb).collect(),
        };
        Ok(Publication {
            pending: self.client.send(Call::Publish(publish))?,
        })
    }

    /// Closes the producer, after its publishes; the Avro providers close its window.
    pub fn close(&self) -> Result<()> {
        if self.closed.swap(true, Ordering::AcqRel) {
            return Ok(());
        }
        ok(self
            .client
            .call(Call::CloseHandle(pb::CloseHandle { handle: self.handle }))?)
    }
}

impl Drop for Producer {
    fn drop(&mut self) {
        if !self.closed.swap(true, Ordering::AcqRel) {
            self.client.forget(self.handle);
        }
    }
}

/// A consumer of a topic, pulled with [`Consumer::receive`] and [`Consumer::receive_up_to`]. Its receives run one
/// at a time. A batch is acknowledged with the next receive only once it was returned, so a receive that fails
/// on this side loses no message: the bridge answers it again.
pub struct Consumer {
    client: Arc<Inner>,
    topic: String,
    handle: u64,
    closed: AtomicBool,
    delivered: AtomicU64,
    turn: Mutex<()>,
}

impl Consumer {
    /// The topic.
    pub fn topic(&self) -> &str {
        &self.topic
    }

    /// The next message, waiting at most `timeout`; `None` if none came.
    pub fn receive(&self, timeout: Duration) -> Result<Option<Message>> {
        Ok(self.receive_up_to(1, timeout)?.into_iter().next())
    }

    /// Up to `max` messages: waits at most `timeout` for the first, then takes those already there, at most 16 MiB
    /// together or one larger message. Empty if none came.
    pub fn receive_up_to(&self, max: u32, timeout: Duration) -> Result<Vec<Message>> {
        let _turn = self.turn.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        let (batch, messages) = self.fetch(max, timeout, self.delivered.load(Ordering::Acquire))?;
        if !messages.is_empty() {
            self.delivered.store(batch, Ordering::Release);
        }
        Ok(messages)
    }

    /// One `Receive`, acknowledging `ack`; the caller acknowledges the batch with the next one if it delivers it.
    pub(crate) fn fetch(&self, max: u32, timeout: Duration, ack: u64) -> Result<(u64, Vec<Message>)> {
        if self.closed.load(Ordering::Acquire) {
            return Err(Error::closed(&format!("The consumer of '{}'", self.topic)));
        }
        let receive = pb::Receive {
            handle: self.handle,
            max_messages: max.max(1),
            timeout_millis: u64::try_from(timeout.as_millis()).unwrap_or(u64::MAX),
            ack,
        };
        messages_of(self.client.call(Call::Receive(receive))?)
    }

    #[cfg(feature = "tokio")]
    pub(crate) fn delivered(&self) -> &AtomicU64 {
        &self.delivered
    }

    /// Moves the consumer to the first message at or after a time (Unix milliseconds); what was read and not received
    /// is dropped. A receive waiting meanwhile returns empty.
    pub fn seek(&self, timestamp_millis: i64) -> Result<()> {
        if self.closed.load(Ordering::Acquire) {
            return Err(Error::closed(&format!("The consumer of '{}'", self.topic)));
        }
        ok(self.client.call(Call::Seek(pb::Seek {
            handle: self.handle,
            timestamp: timestamp_millis,
        }))?)
    }

    /// Closes the consumer; a receive waiting meanwhile fails with [`ErrorKind::Closed`](crate::ErrorKind::Closed).
    pub fn close(&self) -> Result<()> {
        if self.closed.swap(true, Ordering::AcqRel) {
            return Ok(());
        }
        ok(self
            .client
            .call(Call::CloseHandle(pb::CloseHandle { handle: self.handle }))?)
    }
}

impl Drop for Consumer {
    fn drop(&mut self) {
        if !self.closed.swap(true, Ordering::AcqRel) {
            self.client.forget(self.handle);
        }
    }
}

/// A place in a topic, for [`Client::consumer`]. Dropping it forgets it in the bridge.
pub struct Cursor {
    client: Arc<Inner>,
    handle: u64,
}

impl Drop for Cursor {
    fn drop(&mut self) {
        self.client.forget(self.handle);
    }
}

/// A topic's metadata: named binary values.
pub struct Metadata {
    client: Arc<Inner>,
    topic: String,
}

impl Metadata {
    /// The keys.
    pub fn keys(&self) -> Result<Vec<String>> {
        match self.client.call(Call::MetadataKeys(pb::MetadataKeys {
            topic: Some(self.topic.clone()),
        }))? {
            response::Result::Keys(keys) => Ok(keys.keys),
            other => Err(Error::protocol(format!("Expected Keys, got {other:?}"))),
        }
    }

    /// The value of a key, or `None`.
    pub fn get(&self, key: &str) -> Result<Option<Vec<u8>>> {
        let get = pb::MetadataGet {
            topic: Some(self.topic.clone()),
            key: Some(key.into()),
        };
        match self.client.call(Call::MetadataGet(get))? {
            response::Result::Value(value) => Ok(value.value),
            other => Err(Error::protocol(format!("Expected a Value, got {other:?}"))),
        }
    }

    /// Puts the value of a key. A key is at most 127 bytes in UTF-8.
    pub fn put(&self, key: &str, value: &[u8]) -> Result<()> {
        let put = pb::MetadataPut {
            topic: Some(self.topic.clone()),
            key: Some(key.into()),
            value: Some(value.to_vec()),
        };
        ok(self.client.call(Call::MetadataPut(put))?)
    }

    /// Removes a key.
    pub fn remove(&self, key: &str) -> Result<()> {
        ok(self.client.call(Call::MetadataRemove(pb::MetadataRemove {
            topic: Some(self.topic.clone()),
            key: Some(key.into()),
        }))?)
    }
}

impl std::fmt::Debug for Producer {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Producer")
            .field("topic", &self.topic)
            .field("handle", &self.handle)
            .finish()
    }
}

impl std::fmt::Debug for Consumer {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Consumer")
            .field("topic", &self.topic)
            .field("handle", &self.handle)
            .finish()
    }
}

impl std::fmt::Debug for Cursor {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Cursor").field("handle", &self.handle).finish()
    }
}

impl std::fmt::Debug for Metadata {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Metadata").field("topic", &self.topic).finish()
    }
}

impl std::fmt::Debug for Publication {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Publication").finish_non_exhaustive()
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn the_handles_are_send_and_sync() {
        fn send_sync<T: Send + Sync>() {}
        send_sync::<super::Client>();
        send_sync::<super::Producer>();
        send_sync::<super::Consumer>();
        send_sync::<super::Cursor>();
        send_sync::<super::Metadata>();
    }
}

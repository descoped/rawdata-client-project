//! The async API, on tokio (feature `tokio`). A call takes its place in the connection's line when it is made, and
//! awaits its turn and its answer without a thread: only [`AsyncClient::open`] (which may download the runtime and
//! starts the bridge) and [`AsyncClient::close`] (which waits for the bridge to exit) run on tokio's blocking pool.
//! Every future is cancel-safe:
//!
//! - a call dropped before its turn sends nothing;
//! - a producer, consumer or cursor that the bridge opens for a dropped call is closed when its answer comes;
//! - a receive that is dropped delivers nothing and acknowledges nothing, so the bridge answers its messages again
//!   to the next receive.

use crate::client::{self, Inner, handle_of, keys_of, messages_of, ok, value_of};
use crate::{Client, Consumer, Cursor, Error, Id, Message, Producer, Result};
use std::future::Future;
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

/// How long one request of an async receive waits in the bridge: a receive that is dropped keeps the bridge's
/// consumer at most that long.
const SLICE: Duration = Duration::from_secs(1);

async fn blocking<T: Send + 'static>(call: impl FnOnce() -> Result<T> + Send + 'static) -> Result<T> {
    tokio::task::spawn_blocking(call)
        .await
        .map_err(|e| Error::new(crate::ErrorKind::Internal, format!("A blocking task failed: {e}")))?
}

/// The async face of a [`Client`]. Cheap to clone; every clone is the same client.
#[derive(Clone, Debug)]
pub struct AsyncClient {
    client: Client,
}

impl AsyncClient {
    /// Opens a client from a builder, on tokio's blocking pool: it may download the runtime, and starts the bridge.
    ///
    /// # Errors
    ///
    /// As [`ClientBuilder::open`](crate::ClientBuilder::open).
    pub async fn open(builder: crate::ClientBuilder) -> Result<AsyncClient> {
        Ok(AsyncClient {
            client: blocking(move || builder.open()).await?,
        })
    }

    /// The blocking client: the same client.
    #[must_use]
    pub fn blocking(&self) -> &Client {
        &self.client
    }

    fn inner(&self) -> &Arc<Inner> {
        &self.client.inner
    }

    /// A producer of a topic. Only one process writes a topic.
    ///
    /// # Errors
    ///
    /// [`ErrorKind::WriterConflict`](crate::ErrorKind::WriterConflict) if another process writes the topic, and as
    /// any call.
    pub async fn producer(&self, topic: &str) -> Result<AsyncProducer> {
        let handle = handle_of(self.inner().call_async(&client::open_producer(topic)).await?)?;
        Ok(AsyncProducer {
            producer: Arc::new(Producer::new(self.inner(), topic, handle)),
        })
    }

    /// A consumer of a topic, from its start, or after (or at, if it is inclusive) a cursor.
    ///
    /// # Errors
    ///
    /// As any call.
    pub async fn consumer(&self, topic: &str, cursor: Option<&Cursor>) -> Result<AsyncConsumer> {
        let handle = handle_of(self.inner().call_async(&client::open_consumer(topic, cursor)).await?)?;
        Ok(AsyncConsumer {
            consumer: Arc::new(Consumer::new(self.inner(), topic, handle)),
            turn: Arc::new(tokio::sync::Mutex::new(())),
        })
    }

    /// A cursor at a message's id.
    ///
    /// # Errors
    ///
    /// As any call.
    pub async fn cursor_at_id(&self, topic: &str, id: Id, inclusive: bool) -> Result<Cursor> {
        let handle = handle_of(
            self.inner()
                .call_async(&client::cursor_at_id(topic, id, inclusive))
                .await?,
        )?;
        Ok(Cursor::new(self.inner(), handle))
    }

    /// A cursor at a position, looked for from `approx_timestamp_millis - tolerance` to
    /// `approx_timestamp_millis + tolerance`.
    ///
    /// # Errors
    ///
    /// [`ErrorKind::NoSuchPosition`](crate::ErrorKind::NoSuchPosition) if the position is not found there, and as
    /// any call.
    pub async fn cursor_at_position(
        &self,
        topic: &str,
        position: &str,
        inclusive: bool,
        approx_timestamp_millis: i64,
        tolerance: Duration,
    ) -> Result<Cursor> {
        let open = client::cursor_at_position(topic, position, inclusive, approx_timestamp_millis, tolerance);
        let handle = handle_of(self.inner().call_async(&open).await?)?;
        Ok(Cursor::new(self.inner(), handle))
    }

    /// The topic's last message, or `None` if it has none.
    ///
    /// # Errors
    ///
    /// As any call.
    pub async fn last_message(&self, topic: &str) -> Result<Option<Message>> {
        let (_, messages) = messages_of(self.inner().call_async(&client::last_message(topic)).await?)?;
        Ok(messages.into_iter().next())
    }

    /// Uploads the topic's open window and waits (Avro providers); nothing to do for the others.
    ///
    /// # Errors
    ///
    /// As any call.
    pub async fn flush(&self, topic: &str) -> Result<()> {
        ok(self.inner().call_async(&client::flush(topic)).await?)
    }

    /// The topic's metadata.
    #[must_use]
    pub fn metadata(&self, topic: &str) -> AsyncMetadata {
        AsyncMetadata {
            client: Arc::clone(self.inner()),
            topic: topic.into(),
        }
    }

    /// Closes the client and waits for the bridge to exit, on tokio's blocking pool.
    ///
    /// # Errors
    ///
    /// As [`Client::close`].
    pub async fn close(&self) -> Result<()> {
        let client = self.client.clone();
        blocking(move || client.close()).await
    }
}

/// The async face of a [`Producer`]. Cheap to clone. Dropping the last clone, and the publishes not yet answered,
/// closes it without waiting.
#[derive(Clone, Debug)]
pub struct AsyncProducer {
    producer: Arc<Producer>,
}

impl AsyncProducer {
    /// The topic.
    #[must_use]
    pub fn topic(&self) -> &str {
        self.producer.topic()
    }

    /// Publishes messages and waits until the provider wrote them. The publish takes its place when `publish` is
    /// called, not when its future is first polled: the publishes of a producer are written in the order they were
    /// called, however their futures are awaited or spawned. A dropped future whose publish was not yet queued
    /// publishes nothing; one whose publish was queued does not stop it.
    ///
    /// The messages are encoded on the calling task (a copy of their contents), and written by the connection's own
    /// thread.
    ///
    /// # Errors
    ///
    /// [`ErrorKind::Closed`](crate::ErrorKind::Closed) if the producer or client is closed,
    /// [`ErrorKind::DuplicateId`](crate::ErrorKind::DuplicateId) or
    /// [`ErrorKind::WriterConflict`](crate::ErrorKind::WriterConflict), and as any call.
    pub fn publish(&self, messages: Vec<Message>) -> impl Future<Output = Result<()>> + Send + 'static {
        let producer = Arc::clone(&self.producer);
        let turn = producer.check_open().and_then(|()| {
            let call = producer.publish_call(messages.into_iter().map(Message::into_pb).collect());
            producer.client.send_async(&call)
        });
        async move {
            let answer = turn?.await?.await;
            drop(producer); // held until the publish is answered
            ok(answer?)
        }
    }

    /// Closes the producer, after its publishes.
    ///
    /// # Errors
    ///
    /// As any call.
    pub async fn close(&self) -> Result<()> {
        if self.producer.closed.swap(true, Ordering::AcqRel) {
            return Ok(());
        }
        ok(self.producer.client.call_async(&self.producer.close_call()).await?)
    }
}

/// The async face of a [`Consumer`]. Cheap to clone. Its receives run one at a time.
#[derive(Clone, Debug)]
pub struct AsyncConsumer {
    consumer: Arc<Consumer>,
    turn: Arc<tokio::sync::Mutex<()>>,
}

impl AsyncConsumer {
    /// The topic.
    #[must_use]
    pub fn topic(&self) -> &str {
        self.consumer.topic()
    }

    /// The next message, waiting at most `timeout`; `None` if none came.
    ///
    /// # Errors
    ///
    /// As [`AsyncConsumer::receive_up_to`].
    pub async fn receive(&self, timeout: Duration) -> Result<Option<Message>> {
        Ok(self.receive_up_to(1, timeout).await?.into_iter().next())
    }

    /// Up to `max` messages, waiting at most `timeout` for the first, then taking those already there, at most
    /// 16 MiB together or one larger message. Cancel-safe: a receive whose future is dropped loses no message.
    ///
    /// # Errors
    ///
    /// [`ErrorKind::Closed`](crate::ErrorKind::Closed) if the consumer is closed, and as any call.
    pub async fn receive_up_to(&self, max: u32, timeout: Duration) -> Result<Vec<Message>> {
        let _turn = self.turn.lock().await;
        let deadline = Instant::now() + timeout;
        loop {
            self.consumer.check_open()?;
            let slice = deadline.saturating_duration_since(Instant::now()).min(SLICE);
            let ack = self.consumer.delivered().load(Ordering::Acquire);
            let receive = self.consumer.receive_call(max, slice, ack);
            let (batch, messages) = messages_of(self.consumer.client.call_async(&receive).await?)?;
            if !messages.is_empty() {
                // only here, with the messages in the caller's hands, is the batch delivered
                self.consumer.delivered().store(batch, Ordering::Release);
                return Ok(messages);
            }
            if Instant::now() >= deadline {
                return Ok(messages);
            }
        }
    }

    /// Moves the consumer to the first message at or after a time (Unix milliseconds).
    ///
    /// # Errors
    ///
    /// [`ErrorKind::Closed`](crate::ErrorKind::Closed) if the consumer is closed, and as any call.
    pub async fn seek(&self, timestamp_millis: i64) -> Result<()> {
        self.consumer.check_open()?;
        ok(self
            .consumer
            .client
            .call_async(&self.consumer.seek_call(timestamp_millis))
            .await?)
    }

    /// Closes the consumer.
    ///
    /// # Errors
    ///
    /// As any call.
    pub async fn close(&self) -> Result<()> {
        if self.consumer.closed.swap(true, Ordering::AcqRel) {
            return Ok(());
        }
        ok(self.consumer.client.call_async(&self.consumer.close_call()).await?)
    }
}

/// A topic's metadata, async: named binary values.
pub struct AsyncMetadata {
    client: Arc<Inner>,
    topic: String,
}

impl AsyncMetadata {
    /// The keys.
    ///
    /// # Errors
    ///
    /// As any call.
    pub async fn keys(&self) -> Result<Vec<String>> {
        keys_of(self.client.call_async(&client::metadata_keys(&self.topic)).await?)
    }

    /// The value of a key, or `None`.
    ///
    /// # Errors
    ///
    /// As any call.
    pub async fn get(&self, key: &str) -> Result<Option<Vec<u8>>> {
        value_of(self.client.call_async(&client::metadata_get(&self.topic, key)).await?)
    }

    /// Puts the value of a key. A key is at most 127 bytes in UTF-8.
    ///
    /// # Errors
    ///
    /// [`ErrorKind::InvalidArgument`](crate::ErrorKind::InvalidArgument) for a key that is too long, and as any call.
    pub async fn put(&self, key: &str, value: &[u8]) -> Result<()> {
        ok(self
            .client
            .call_async(&client::metadata_put(&self.topic, key, value))
            .await?)
    }

    /// Removes a key.
    ///
    /// # Errors
    ///
    /// As any call.
    pub async fn remove(&self, key: &str) -> Result<()> {
        ok(self
            .client
            .call_async(&client::metadata_remove(&self.topic, key))
            .await?)
    }
}

impl std::fmt::Debug for AsyncMetadata {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("AsyncMetadata")
            .field("topic", &self.topic)
            .finish_non_exhaustive()
    }
}

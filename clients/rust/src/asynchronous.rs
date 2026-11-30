//! The async API, on tokio (feature `tokio`): each call runs the blocking client on tokio's blocking pool. A receive
//! that is cancelled (its future dropped) delivers nothing and acknowledges nothing, so the bridge answers its
//! messages again to the next receive.

use crate::{Client, Consumer, Cursor, Error, Message, Metadata, Producer, Result};
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

/// How long one request of an async receive waits in the bridge: a cancelled receive holds a blocking thread at most
/// that long.
const SLICE: Duration = Duration::from_secs(1);

async fn blocking<T: Send + 'static>(call: impl FnOnce() -> Result<T> + Send + 'static) -> Result<T> {
    tokio::task::spawn_blocking(call)
        .await
        .map_err(|e| Error::new(crate::ErrorKind::Internal, format!("A blocking task failed: {e}")))?
}

/// The async face of a [`Client`]. Cheap to clone.
#[derive(Clone, Debug)]
pub struct AsyncClient {
    client: Client,
}

impl AsyncClient {
    /// Opens a client from a builder, on the blocking pool.
    pub async fn open(builder: crate::ClientBuilder) -> Result<AsyncClient> {
        Ok(AsyncClient {
            client: blocking(move || builder.open()).await?,
        })
    }

    /// The blocking client.
    pub fn blocking(&self) -> &Client {
        &self.client
    }

    /// A producer of a topic.
    pub async fn producer(&self, topic: &str) -> Result<AsyncProducer> {
        let (client, topic) = (self.client.clone(), topic.to_string());
        Ok(AsyncProducer {
            producer: Arc::new(blocking(move || client.producer(&topic)).await?),
        })
    }

    /// A consumer of a topic, from its start or after a cursor.
    pub async fn consumer(&self, topic: &str, cursor: Option<Arc<Cursor>>) -> Result<AsyncConsumer> {
        let (client, topic) = (self.client.clone(), topic.to_string());
        let consumer = blocking(move || client.consumer(&topic, cursor.as_deref())).await?;
        Ok(AsyncConsumer {
            consumer: Arc::new(consumer),
            turn: Arc::new(tokio::sync::Mutex::new(())),
        })
    }

    /// The topic's last message.
    pub async fn last_message(&self, topic: &str) -> Result<Option<Message>> {
        let (client, topic) = (self.client.clone(), topic.to_string());
        blocking(move || client.last_message(&topic)).await
    }

    /// Uploads the topic's open window and waits.
    pub async fn flush(&self, topic: &str) -> Result<()> {
        let (client, topic) = (self.client.clone(), topic.to_string());
        blocking(move || client.flush(&topic)).await
    }

    /// The topic's metadata, as blocking calls; wrap them in `spawn_blocking` from async code.
    pub fn metadata(&self, topic: &str) -> Metadata {
        self.client.metadata(topic)
    }

    /// Closes the client and waits for the bridge to exit.
    pub async fn close(&self) -> Result<()> {
        let client = self.client.clone();
        blocking(move || client.close()).await
    }
}

/// The async face of a [`Producer`].
#[derive(Clone)]
pub struct AsyncProducer {
    producer: Arc<Producer>,
}

impl AsyncProducer {
    /// Publishes messages and waits until the provider wrote them. The publishes of a producer are written in the
    /// order they are sent, also when several are awaited together: to keep that order, the request is written to the
    /// bridge's input on the calling task, before the first await, so a very large publish (up to 512 MiB) holds
    /// its tokio worker for the write. The wait for the answer runs on the blocking pool.
    pub async fn publish(&self, messages: Vec<Message>) -> Result<()> {
        let publication = self.producer.send(&messages)?; // sent now, in the caller's order
        blocking(move || publication.wait()).await
    }

    /// Closes the producer after its publishes.
    pub async fn close(&self) -> Result<()> {
        let producer = Arc::clone(&self.producer);
        blocking(move || producer.close()).await
    }
}

/// The async face of a [`Consumer`]. Its receives run one at a time.
#[derive(Clone)]
pub struct AsyncConsumer {
    consumer: Arc<Consumer>,
    turn: Arc<tokio::sync::Mutex<()>>,
}

impl AsyncConsumer {
    /// The next message, waiting at most `timeout`.
    pub async fn receive(&self, timeout: Duration) -> Result<Option<Message>> {
        Ok(self.receive_up_to(1, timeout).await?.into_iter().next())
    }

    /// Up to `max` messages, waiting at most `timeout` for the first. Cancel-safe: a receive whose future is dropped
    /// loses no message.
    pub async fn receive_up_to(&self, max: u32, timeout: Duration) -> Result<Vec<Message>> {
        let _turn = self.turn.lock().await;
        let deadline = Instant::now() + timeout;
        loop {
            let slice = deadline.saturating_duration_since(Instant::now()).min(SLICE);
            let consumer = Arc::clone(&self.consumer);
            let ack = consumer.delivered().load(Ordering::Acquire);
            let (batch, messages) = blocking(move || consumer.fetch(max, slice, ack)).await?;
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
    pub async fn seek(&self, timestamp_millis: i64) -> Result<()> {
        let consumer = Arc::clone(&self.consumer);
        blocking(move || consumer.seek(timestamp_millis)).await
    }

    /// Closes the consumer.
    pub async fn close(&self) -> Result<()> {
        let consumer = Arc::clone(&self.consumer);
        blocking(move || consumer.close()).await
    }
}

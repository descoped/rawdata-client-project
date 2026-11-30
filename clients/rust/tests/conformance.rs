//! The conformance scenario every language client runs, against the bridge built from the same commit: the
//! runtime in `RAWDATA_BRIDGE_RUNTIME` (CI builds it with `build-runtime`). Each test runs the filesystem provider in
//! a folder of its own.

use rawdata_client::{Client, ClientBuilder, ErrorKind, Id, Message};
use std::path::Path;
use std::time::{Duration, Instant};

fn runtime() -> String {
    std::env::var(rawdata_client::RUNTIME_ENV).unwrap_or_else(|_| {
        panic!(
            "Set {} to a bridge runtime: java -jar rawdata-bridge-<version>.jar build-runtime",
            rawdata_client::RUNTIME_ENV
        )
    })
}

fn filesystem(folder: &Path, buffer: &str) -> ClientBuilder {
    Client::builder()
        .runtime(runtime())
        .max_heap("256m")
        .provider("filesystem")
        .config("filesystem.storage-folder", folder.join("topics").to_string_lossy())
        .config("local-temp-folder", folder.join(buffer).to_string_lossy())
        .config("avro-file.max.seconds", "1")
        .config("listing.min-interval-seconds", "0")
}

fn positions(messages: &[Message]) -> Vec<&str> {
    messages.iter().map(Message::position).collect()
}

/// Receives until `count` messages came or 30 s passed.
fn receive_all(consumer: &rawdata_client::Consumer, count: usize) -> Vec<Message> {
    let deadline = Instant::now() + Duration::from_secs(30);
    let mut received = Vec::new();
    while received.len() < count && Instant::now() < deadline {
        received.extend(consumer.receive_up_to(100, Duration::from_millis(500)).unwrap());
    }
    received
}

/// The reference flow of the client guide.
#[test]
fn the_reference_flow() {
    let folder = tempfile::tempdir().unwrap();
    let client = filesystem(folder.path(), "buffer").open().unwrap();
    assert!(!client.bridge_version().is_empty());
    for provider in ["discard", "filesystem", "memory"] {
        assert!(
            client.providers().iter().any(|p| p == provider),
            "{:?}",
            client.providers()
        );
    }

    let producer = client.producer("flow").unwrap();
    let sent: Vec<_> = ["a", "b", "c"]
        .iter()
        .map(|p| {
            producer
                .send(&[Message::new(*p).with_data("payload", p.as_bytes())])
                .unwrap()
        })
        .collect();
    for publication in sent {
        publication.wait().unwrap();
    }
    let refused = producer.publish(&[Message::new("bad\0position")]).unwrap_err();
    assert_eq!(refused.kind(), ErrorKind::InvalidArgument, "{refused}");
    producer
        .publish(&[Message::new("d").with_data("payload", *b"d")])
        .unwrap();
    client.flush("flow").unwrap();

    let metadata = client.metadata("flow");
    metadata.put("owner", b"rust").unwrap();
    assert_eq!(metadata.get("owner").unwrap().as_deref(), Some(&b"rust"[..]));
    assert_eq!(metadata.keys().unwrap(), ["owner"]);
    metadata.remove("owner").unwrap();
    assert_eq!(metadata.get("owner").unwrap(), None);

    let consumer = client.consumer("flow", None).unwrap();
    let received = receive_all(&consumer, 4);
    assert_eq!(positions(&received), ["a", "b", "c", "d"]);
    assert_eq!(received[1].get("payload"), Some(&b"b"[..]));
    let ids: Vec<Id> = received.iter().map(|m| m.id().unwrap()).collect();
    assert!(
        ids.windows(2).all(|pair| pair[0] < pair[1]),
        "ids in unsigned order: {ids:?}"
    );
    assert!(ids.iter().all(|id| id.as_bytes()[6] >> 4 == 7), "UUIDv7");
    assert!(
        consumer.receive(Duration::from_millis(200)).unwrap().is_none(),
        "nothing more"
    );

    assert_eq!(client.last_message("flow").unwrap().unwrap().position(), "d");
    assert!(client.last_message("empty").unwrap().is_none());

    producer.close().unwrap();
    let closed = producer.publish(&[Message::new("e")]).unwrap_err();
    assert_eq!(closed.kind(), ErrorKind::Closed);
    client.close().unwrap();
    assert_eq!(client.producer("flow").unwrap_err().kind(), ErrorKind::Closed);
}

/// A cursor at an id, exclusive and inclusive; a seek reads from the start again.
#[test]
fn cursors_and_seek() {
    let folder = tempfile::tempdir().unwrap();
    let client = filesystem(folder.path(), "buffer").open().unwrap();
    let producer = client.producer("cursors").unwrap();
    producer.publish(&["a", "b", "c"].map(Message::new)).unwrap();
    client.flush("cursors").unwrap();
    let all = receive_all(&client.consumer("cursors", None).unwrap(), 3);
    let b = all[1].id().unwrap();

    let after = client.cursor_at_id("cursors", b, false).unwrap();
    assert_eq!(
        positions(&receive_all(&client.consumer("cursors", Some(&after)).unwrap(), 1)),
        ["c"]
    );
    let at = client.cursor_at_id("cursors", b, true).unwrap();
    assert_eq!(
        positions(&receive_all(&client.consumer("cursors", Some(&at)).unwrap(), 2)),
        ["b", "c"]
    );
    let by_position = client
        .cursor_at_position(
            "cursors",
            "b",
            true,
            b.timestamp_millis() as i64,
            Duration::from_secs(60),
        )
        .unwrap();
    assert_eq!(
        positions(&receive_all(
            &client.consumer("cursors", Some(&by_position)).unwrap(),
            2
        )),
        ["b", "c"]
    );
    let missing = client.cursor_at_position(
        "cursors",
        "nowhere",
        true,
        b.timestamp_millis() as i64,
        Duration::from_secs(1),
    );
    assert!(
        matches!(missing.map(|_| ()).unwrap_err().kind(), ErrorKind::NoSuchPosition),
        "a position not in the topic"
    );

    let consumer = client.consumer("cursors", None).unwrap();
    assert_eq!(positions(&receive_all(&consumer, 3)), ["a", "b", "c"]);
    consumer.seek(0).unwrap();
    assert_eq!(
        positions(&receive_all(&consumer, 3)),
        ["a", "b", "c"],
        "read again from the start"
    );
    client.close().unwrap();
}

/// An answer larger than 16 MiB is cut: one 9 MiB message at a time, none lost.
#[test]
fn large_messages_come_one_at_a_time() {
    let folder = tempfile::tempdir().unwrap();
    let client = filesystem(folder.path(), "buffer").max_heap("512m").open().unwrap();
    let producer = client.producer("large").unwrap();
    let payload = vec![7u8; 9 * 1024 * 1024];
    producer
        .publish(&["a", "b", "c"].map(|p| Message::new(p).with_data("payload", payload.clone())))
        .unwrap();
    client.flush("large").unwrap();
    let consumer = client.consumer("large", None).unwrap();
    let mut seen = Vec::new();
    while seen.len() < 3 {
        let batch = consumer.receive_up_to(10, Duration::from_secs(10)).unwrap();
        assert_eq!(batch.len(), 1, "9 + 9 MiB is past 16");
        assert_eq!(batch[0].get("payload").unwrap().len(), payload.len());
        seen.push(batch[0].position().to_string());
    }
    assert_eq!(seen, ["a", "b", "c"]);
    client.close().unwrap();
}

/// The same id again with other content is refused; the same message again is no change.
#[test]
fn ids_are_unique_in_a_topic() {
    let folder = tempfile::tempdir().unwrap();
    let client = filesystem(folder.path(), "buffer").open().unwrap();
    let producer = client.producer("ids").unwrap();
    let id = Id::beginning_of(1_800_000_000_000);
    let message = Message::new("p").with_id(id).with_data("v", *b"1");
    producer.publish(std::slice::from_ref(&message)).unwrap();
    producer.publish(std::slice::from_ref(&message)).unwrap();
    let refused = producer
        .publish(&[Message::new("q").with_id(id).with_data("v", *b"2")])
        .unwrap_err();
    assert_eq!(refused.kind(), ErrorKind::DuplicateId, "{refused}");
    assert_eq!(refused.topic(), Some("ids"));
    assert_eq!(refused.id(), Some(id));
    client.close().unwrap();
}

/// A second process writing the topic is a writer conflict.
#[test]
fn a_second_writer_is_a_conflict() {
    let folder = tempfile::tempdir().unwrap();
    let first = filesystem(folder.path(), "first").open().unwrap();
    let producer = first.producer("shared").unwrap();
    producer.publish(&[Message::new("a")]).unwrap();
    first.flush("shared").unwrap();
    let second = filesystem(folder.path(), "second").open().unwrap();
    let other = second.producer("shared").unwrap();
    other.publish(&[Message::new("b")]).unwrap();
    second.flush("shared").unwrap();
    second.close().unwrap();

    let conflict = producer
        .publish(&[Message::new("c")])
        .and_then(|()| first.flush("shared"))
        .unwrap_err();
    assert_eq!(conflict.kind(), ErrorKind::WriterConflict, "{conflict}");
    assert_eq!(conflict.topic(), Some("shared"));
    let _ = first.close();
}

/// A bridge killed after publishes returned loses none: the next bridge on the same local-temp-folder recovers them
/// at its first producer of the topic. A client whose bridge died fails every call.
#[test]
fn a_crashed_bridge_loses_no_publish() {
    let folder = tempfile::tempdir().unwrap();
    let crashed = filesystem(folder.path(), "buffer")
        .config("avro-file.max.seconds", "3600")
        .open()
        .unwrap();
    let producer = crashed.producer("crash").unwrap();
    producer.publish(&["a", "b"].map(Message::new)).unwrap();
    crashed.kill_bridge();
    let ended = producer.publish(&[Message::new("c")]).unwrap_err();
    assert_eq!(ended.kind(), ErrorKind::BridgeEnded, "{ended}");
    assert_eq!(
        crashed.last_message("crash").unwrap_err().kind(),
        ErrorKind::BridgeEnded
    );
    drop(producer);

    let restarted = filesystem(folder.path(), "buffer").open().unwrap();
    let recovering = restarted.producer("crash").unwrap();
    restarted.flush("crash").unwrap();
    assert_eq!(
        positions(&receive_all(&restarted.consumer("crash", None).unwrap(), 2)),
        ["a", "b"]
    );
    recovering.close().unwrap();
    restarted.close().unwrap();
}

/// A provider the bridge lacks, and a runtime that is not one, are refused with what to do.
#[test]
fn refusals_say_what_to_do() {
    let folder = tempfile::tempdir().unwrap();
    let unknown = Client::builder()
        .runtime(runtime())
        .provider("nowhere")
        .open()
        .unwrap_err();
    assert_eq!(unknown.kind(), ErrorKind::InvalidArgument, "{unknown}");
    assert!(
        unknown.message().contains("memory"),
        "names the providers it has: {unknown}"
    );
    let not_a_runtime = Client::builder()
        .runtime(folder.path())
        .provider("memory")
        .open()
        .unwrap_err();
    assert_eq!(not_a_runtime.kind(), ErrorKind::Runtime);
    let no_command = Client::builder()
        .command(["/nonexistent/java"])
        .provider("memory")
        .open()
        .unwrap_err();
    assert_eq!(no_command.kind(), ErrorKind::Runtime);
}

/// The memory provider through the bridge, and a client dropped without close: the bridge closes itself.
#[test]
fn memory_and_drop() {
    let client = Client::builder()
        .runtime(runtime())
        .max_heap("64m")
        .provider("memory")
        .open()
        .unwrap();
    let producer = client.producer("m").unwrap();
    producer.publish(&[Message::new("x")]).unwrap();
    let consumer = client.consumer("m", None).unwrap();
    assert_eq!(
        consumer.receive(Duration::from_secs(5)).unwrap().unwrap().position(),
        "x"
    );
    drop(consumer);
    drop(producer);
    drop(client);
}

#[cfg(feature = "tokio")]
mod asynchronous {
    use super::*;
    use rawdata_client::AsyncClient;

    /// The async API, and a receive cancelled while it waits loses no message.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_cancelled_receive_loses_nothing() {
        let folder = tempfile::tempdir().unwrap();
        let client = AsyncClient::open(filesystem(folder.path(), "buffer")).await.unwrap();
        let producer = client.producer("async").await.unwrap();
        let consumer = client.consumer("async", None).await.unwrap();
        let cancelled = tokio::time::timeout(
            Duration::from_millis(300),
            consumer.receive_up_to(10, Duration::from_secs(20)),
        )
        .await;
        assert!(cancelled.is_err(), "cancelled while it waited");
        let (a, b) = tokio::join!(
            producer.publish(vec![Message::new("a")]),
            producer.publish(vec![Message::new("b")])
        );
        a.unwrap();
        b.unwrap();
        client.flush("async").await.unwrap();
        let mut received = Vec::new();
        let deadline = Instant::now() + Duration::from_secs(30);
        while received.len() < 2 && Instant::now() < deadline {
            received.extend(consumer.receive_up_to(10, Duration::from_millis(500)).await.unwrap());
        }
        assert_eq!(positions(&received), ["a", "b"], "in the order sent, none lost");
        assert!(client.last_message("async").await.unwrap().is_some());
        consumer.seek(0).await.unwrap();
        assert_eq!(
            consumer
                .receive(Duration::from_secs(10))
                .await
                .unwrap()
                .unwrap()
                .position(),
            "a"
        );
        consumer.close().await.unwrap();
        producer.close().await.unwrap();
        client.close().await.unwrap();
    }
}

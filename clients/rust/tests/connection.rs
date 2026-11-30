//! The connection's own behaviour, against a fake bridge: this test binary, started with `--fake-bridge <mode>`,
//! speaks the protocol on its standard input and output and logs each request it reads on its standard error, which
//! the client forwards to `log`. A test of its own harness (`harness = false`), so that the fake bridge's standard
//! output is the protocol's alone. These tests need no runtime.

use prost::Message as _;
use rawdata_client::{AsyncClient, Client, ClientBuilder, ErrorKind, Message};
use std::io::{BufReader, Read, Write};
use std::sync::Mutex;
use std::time::{Duration, Instant};

#[allow(clippy::all, clippy::pedantic, dead_code)]
mod pb {
    include!("../src/generated/descoped.rawdata.bridge.v1.rs");
}

use pb::{request::Call, response};

/// The fake bridge. It answers every request at once, and by mode: `slow` answers an `OpenProducer` after 300 ms;
/// `stall` reads nothing more after its second `OpenProducer`, so the client's writes fill the pipe; `exit` answers
/// one request after `Open`, closes its input, and exits with status 3 half a second later; `badlog` writes 2 MiB
/// of log lines that are not UTF-8 before it answers `Open`; `slowread` waits 300 ms before it reads each request.
fn fake_bridge(mode: &str) {
    let mut input = BufReader::new(std::io::stdin().lock());
    let mut output = std::io::stdout().lock();
    let (mut handles, mut producers) = (0u64, 0u32);
    loop {
        if mode == "slowread" {
            std::thread::sleep(Duration::from_millis(300));
        }
        let mut length = 0usize;
        for shift in (0..64).step_by(7) {
            let mut byte = [0u8];
            if input.read(&mut byte).unwrap_or(0) == 0 {
                return; // the input ended: the client closed it
            }
            length |= usize::from(byte[0] & 0x7f) << shift;
            if byte[0] & 0x80 == 0 {
                break;
            }
        }
        let mut frame = vec![0u8; length];
        if input.read_exact(&mut frame).is_err() {
            return;
        }
        let request = pb::Request::decode(frame.as_slice()).expect("a Request");
        let call = request.call.expect("a call");
        let result = match &call {
            Call::Open(_) => {
                if mode == "badlog" {
                    let mut log = std::io::stderr().lock();
                    for _ in 0..(2 << 20) / 16 {
                        log.write_all(b"\xff\xfe not utf-8\n").unwrap();
                    }
                }
                response::Result::Opened(pb::Opened {
                    bridge_version: "fake".into(),
                    providers: vec!["memory".into()],
                    ..Default::default()
                })
            }
            Call::OpenProducer(_) | Call::OpenConsumer(_) | Call::OpenCursor(_) => {
                if matches!(call, Call::OpenProducer(_)) {
                    producers += 1;
                    if mode == "slow" {
                        std::thread::sleep(Duration::from_millis(300));
                    }
                }
                handles += 1;
                response::Result::Handle(pb::Handle { handle: handles })
            }
            Call::Publish(publish) => {
                let position = publish
                    .messages
                    .first()
                    .and_then(|m| m.position.clone())
                    .unwrap_or_default();
                eprintln!("fake: publish {position}");
                response::Result::Ok(pb::Ok {})
            }
            Call::CloseHandle(close) => {
                eprintln!("fake: close handle {}", close.handle);
                response::Result::Ok(pb::Ok {})
            }
            Call::Receive(_) | Call::LastMessage(_) => response::Result::Messages(pb::Messages::default()),
            Call::MetadataKeys(_) => response::Result::Keys(pb::Keys::default()),
            Call::MetadataGet(_) => response::Result::Value(pb::Value::default()),
            _ => response::Result::Ok(pb::Ok {}),
        };
        let answer = pb::Response {
            id: request.id,
            result: Some(result),
        };
        output.write_all(&answer.encode_length_delimited_to_vec()).unwrap();
        output.flush().unwrap();
        if mode == "stall" && producers == 2 && matches!(call, Call::OpenProducer(_)) {
            std::thread::sleep(Duration::from_secs(3600)); // killed by the test
        }
        if mode == "exit" && !matches!(call, Call::Open(_)) {
            close_stdin();
            std::thread::sleep(Duration::from_millis(500));
            std::process::exit(3);
        }
    }
}

#[cfg(unix)]
fn close_stdin() {
    use std::os::fd::FromRawFd;
    // SAFETY: fd 0 is this process's standard input, which nothing reads any more: closing it ends the pipe
    drop(unsafe { std::os::fd::OwnedFd::from_raw_fd(0) });
}

#[cfg(not(unix))]
fn close_stdin() {}

/// The bridge's log lines the client forwarded.
static LINES: Mutex<Vec<String>> = Mutex::new(Vec::new());

struct Lines;

impl log::Log for Lines {
    fn enabled(&self, _: &log::Metadata<'_>) -> bool {
        true
    }

    fn log(&self, record: &log::Record<'_>) {
        if record.target() == "rawdata_bridge" {
            LINES.lock().unwrap().push(record.args().to_string());
        }
    }

    fn flush(&self) {}
}

fn lines(prefix: &str) -> Vec<String> {
    LINES
        .lock()
        .unwrap()
        .iter()
        .filter_map(|line| line.strip_prefix(prefix).map(str::to_string))
        .collect()
}

/// Waits until the fake bridge logged a line.
fn await_line(line: &str) {
    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline {
        if !lines(line).is_empty() {
            return;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
    panic!("the bridge never logged {line:?}: {:?}", lines(""));
}

fn fake(mode: &str) -> ClientBuilder {
    let exe = std::env::current_exe().unwrap();
    Client::builder()
        .command([exe.to_string_lossy().into_owned(), "--fake-bridge".into(), mode.into()])
        .provider("memory")
}

fn runtime(flavor: &str) -> tokio::runtime::Runtime {
    match flavor {
        "current" => tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap(),
        _ => tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .unwrap(),
    }
}

fn big() -> Message {
    Message::new("big").with_data("payload", vec![0u8; (64 << 20) + 1])
}

/// While the bridge reads nothing, a task's calls end with their timeouts, other tasks go on (one thread runs them
/// all), and a dropped producer does not block.
fn a_bridge_that_reads_nothing_blocks_no_task_and_no_drop() {
    runtime("current").block_on(async {
        let client = AsyncClient::open(fake("stall")).await.unwrap();
        let other = client.producer("u").await.unwrap();
        let producer = client.producer("t").await.unwrap(); // the bridge reads nothing more
        let stuck = tokio::spawn(producer.publish(vec![big()])); // fills the pipe and the queue
        tokio::task::yield_now().await;
        for call in 0..3 {
            let started = Instant::now();
            let ended = match call {
                0 => tokio::time::timeout(Duration::from_millis(100), client.last_message("t"))
                    .await
                    .is_err(),
                1 => tokio::time::timeout(Duration::from_millis(100), producer.publish(vec![Message::new("a")]))
                    .await
                    .is_err(),
                _ => tokio::time::timeout(Duration::from_millis(100), client.consumer("t", None))
                    .await
                    .is_err(),
            };
            assert!(ended, "call {call} ended with its timeout");
            assert!(
                started.elapsed() < Duration::from_secs(2),
                "call {call} waited {:?}",
                started.elapsed()
            );
        }
        let started = Instant::now();
        drop(other);
        assert!(
            started.elapsed() < Duration::from_millis(500),
            "a drop waited {:?}",
            started.elapsed()
        );
        client.blocking().kill_bridge();
        let ended = stuck.await.unwrap().unwrap_err();
        assert_eq!(ended.kind(), ErrorKind::BridgeEnded, "{ended}");
    });
}

/// Publishes are written in the order `publish` was called, however their futures are spawned.
fn publishes_keep_the_order_they_were_called_in() {
    runtime("multi").block_on(async {
        let client = AsyncClient::open(fake("ok")).await.unwrap();
        let producer = client.producer("t").await.unwrap();
        let publishes: Vec<_> = (0..50)
            .map(|i| producer.publish(vec![Message::new(i.to_string())]))
            .collect();
        let tasks: Vec<_> = publishes.into_iter().rev().map(tokio::spawn).collect();
        for task in tasks {
            task.await.unwrap().unwrap();
        }
        await_line("fake: publish 49");
        let want: Vec<String> = (0..50).map(|i| i.to_string()).collect();
        let written: Vec<String> = lines("fake: publish ").into_iter().filter(|p| p != "last").collect();
        assert_eq!(written[written.len() - 50..], want[..]);
        client.close().await.unwrap();
    });
}

/// A publish waiting for room is queued in its turn even if its future is not polled then: a later call from the same
/// task, awaited first, goes on.
fn a_waiting_publish_never_polled_holds_back_no_call() {
    runtime("current").block_on(async {
        let client = AsyncClient::open(fake("slowread")).await.unwrap();
        let producer = client.producer("t").await.unwrap();
        let first = producer.publish(vec![big()]); // queued at once; written slowly
        let second = producer.publish(vec![Message::new("second")]); // waits for room, not polled
        let flushed = tokio::time::timeout(Duration::from_secs(20), client.flush("t")).await;
        assert!(
            flushed.is_ok(),
            "a call behind a waiting publish that no one polls went on"
        );
        flushed.unwrap().unwrap();
        second.await.unwrap();
        first.await.unwrap();
        assert_eq!(lines("fake: publish "), ["big", "second"], "in the order called");
        client.close().await.unwrap();
    });
}

/// A producer the bridge opens for a call whose future was dropped is closed when its answer comes.
fn a_handle_opened_for_a_dropped_call_is_closed() {
    runtime("multi").block_on(async {
        let client = AsyncClient::open(fake("slow")).await.unwrap();
        let dropped = tokio::time::timeout(Duration::from_millis(50), client.producer("t")).await;
        assert!(dropped.is_err(), "the call was dropped before its answer");
        await_line("fake: close handle 1");
        client.close().await.unwrap();
    });
}

/// After a failed write, the calls say how the bridge ended (its exit status), not that the pipe broke.
fn calls_after_the_bridge_exited_say_how_it_ended() {
    let client = fake("exit").open().unwrap();
    let producer = client.producer("t").unwrap(); // answered; then the bridge closes its input and exits
    let big = Message::new("big").with_data("payload", vec![0u8; 8 << 20]);
    for _ in 0..2 {
        let ended = producer.publish(std::slice::from_ref(&big)).unwrap_err();
        assert_eq!(ended.kind(), ErrorKind::BridgeEnded, "{ended}");
        if cfg!(unix) {
            assert!(ended.message().contains("exit status: 3"), "the exit status: {ended}");
        }
    }
}

/// Log lines that are not UTF-8 are forwarded, so the bridge never blocks on a full pipe.
fn a_log_that_is_not_utf8_never_blocks_the_bridge() {
    let client = fake("badlog").open().unwrap();
    await_line("\u{fffd}"); // forwarded, made valid
    client.close().unwrap();
}

/// `close` writes what is queued before it ends the bridge's input, and a producer is closed once.
fn close_writes_what_is_queued_and_a_producer_is_closed_once() {
    let client = fake("ok").open().unwrap();
    let closed = client.producer("t").unwrap();
    closed.close().unwrap();
    drop(closed);
    drop(client.producer("t").unwrap()); // dropped without a close
    await_line("fake: close handle 2");
    let producer = client.producer("t").unwrap();
    let last = producer.send(&[Message::new("last")]).unwrap();
    client.close().unwrap();
    last.wait().unwrap();
    await_line("fake: publish last");
    assert_eq!(lines("fake: close handle 1").len(), 1, "closed once");
    assert_eq!(
        producer.publish(&[Message::new("after")]).unwrap_err().kind(),
        ErrorKind::Closed
    );
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() == 3 && args[1] == "--fake-bridge" {
        fake_bridge(&args[2]);
        return;
    }
    log::set_logger(&Lines).unwrap();
    log::set_max_level(log::LevelFilter::Info);
    let tests: [(&str, fn()); 7] = [
        (
            "a_bridge_that_reads_nothing_blocks_no_task_and_no_drop",
            a_bridge_that_reads_nothing_blocks_no_task_and_no_drop,
        ),
        (
            "publishes_keep_the_order_they_were_called_in",
            publishes_keep_the_order_they_were_called_in,
        ),
        (
            "a_waiting_publish_never_polled_holds_back_no_call",
            a_waiting_publish_never_polled_holds_back_no_call,
        ),
        (
            "a_handle_opened_for_a_dropped_call_is_closed",
            a_handle_opened_for_a_dropped_call_is_closed,
        ),
        (
            "calls_after_the_bridge_exited_say_how_it_ended",
            calls_after_the_bridge_exited_say_how_it_ended,
        ),
        (
            "a_log_that_is_not_utf8_never_blocks_the_bridge",
            a_log_that_is_not_utf8_never_blocks_the_bridge,
        ),
        (
            "close_writes_what_is_queued_and_a_producer_is_closed_once",
            close_writes_what_is_queued_and_a_producer_is_closed_once,
        ),
    ];
    let filter = args.iter().skip(1).find(|arg| !arg.starts_with('-'));
    let mut failed = 0;
    for (name, test) in tests {
        if filter.is_some_and(|filter| !name.contains(filter.as_str())) {
            continue;
        }
        LINES.lock().unwrap().clear();
        let (done, outcome) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            let passed = std::panic::catch_unwind(test).is_ok();
            let _ = done.send(passed);
        });
        // a test that hangs fails: the old connection blocked for ever where these tests now pass
        let passed = outcome.recv_timeout(Duration::from_secs(30)).unwrap_or(false);
        println!("test {name} ... {}", if passed { "ok" } else { "FAILED" });
        failed += usize::from(!passed);
    }
    println!("test result: {failed} failed");
    std::process::exit(i32::from(failed > 0)); // also with threads of a test that hung
}

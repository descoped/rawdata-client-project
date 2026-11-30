//! The bridge process and its protocol: length-delimited `Request`s on its standard input, `Response`s on its
//! standard output, matched by id since they come in any order.

use crate::pb::{request::Call, response};
use crate::{Error, ErrorKind, Result};
use prost::Message as _;
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Read, Write};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// The largest frame the bridge writes: a receive answers at most 16 MiB or one message of a publish, which is at
/// most 512 MiB.
const MAX_FRAME: u64 = 513 * 1024 * 1024;

type Answer = Result<response::Result>;

#[derive(Default)]
struct Waiting {
    senders: HashMap<u64, Sender<Answer>>,
    ended: Option<String>,
}

/// An answer to come.
pub(crate) struct Pending {
    receiver: Receiver<Answer>,
}

impl Pending {
    /// Waits for the answer.
    pub(crate) fn wait(self) -> Answer {
        self.receiver
            .recv()
            .unwrap_or_else(|_| Err(Error::new(ErrorKind::BridgeEnded, "The bridge ended")))
    }
}

pub(crate) struct Connection {
    stdin: Mutex<Option<ChildStdin>>,
    child: Mutex<Child>,
    next_id: AtomicU64,
    waiting: Arc<Mutex<Waiting>>,
}

impl Connection {
    /// Starts the bridge with this command and reads its answers and its log on threads of their own.
    pub(crate) fn start(mut command: Command) -> Result<Connection> {
        let shown = format!("{command:?}");
        let mut child = command
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|e| Error::runtime(format!("The bridge did not start ({shown}): {e}")))?;
        let stdin = child.stdin.take();
        let stdout = child
            .stdout
            .take()
            .ok_or_else(|| Error::runtime("The bridge has no standard output"))?;
        let stderr = child
            .stderr
            .take()
            .ok_or_else(|| Error::runtime("The bridge has no standard error"))?;
        let waiting = Arc::new(Mutex::new(Waiting::default()));
        let reading = Arc::clone(&waiting);
        let threads = std::thread::Builder::new()
            .name("rawdata-bridge-log".into())
            .spawn(move || forward_log(stderr))
            .map_err(|e| Error::io("Starting the bridge's log", e))
            .and_then(|_| {
                std::thread::Builder::new()
                    .name("rawdata-bridge-reader".into())
                    .spawn(move || read_answers(stdout, &reading))
                    .map_err(|e| Error::io("Starting the bridge's reader", e))
            });
        if let Err(e) = threads {
            let _ = child.kill(); // no bridge left running without its reader
            let _ = child.wait();
            return Err(e);
        }
        Ok(Connection {
            stdin: Mutex::new(stdin),
            child: Mutex::new(child),
            next_id: AtomicU64::new(0),
            waiting,
        })
    }

    /// Sends a request without waiting for its answer.
    pub(crate) fn send(&self, call: Call) -> Result<Pending> {
        let id = self.next_id.fetch_add(1, Ordering::Relaxed) + 1;
        let (sender, receiver) = mpsc::channel();
        {
            let mut waiting = lock(&self.waiting);
            if let Some(reason) = &waiting.ended {
                return Err(Error::new(ErrorKind::BridgeEnded, reason.clone()));
            }
            waiting.senders.insert(id, sender);
        }
        let frame = crate::pb::Request { id, call: Some(call) }.encode_length_delimited_to_vec();
        let written = match lock(&self.stdin).as_mut() {
            Some(stdin) => stdin.write_all(&frame).and_then(|()| stdin.flush()),
            None => Err(std::io::Error::new(
                std::io::ErrorKind::BrokenPipe,
                "the bridge's input is closed",
            )),
        };
        if let Err(e) = written {
            lock(&self.waiting).senders.remove(&id);
            return Err(Error::new(
                ErrorKind::BridgeEnded,
                format!("The bridge took no more requests: {e}"),
            ));
        }
        Ok(Pending { receiver })
    }

    /// Sends a request and waits for its answer.
    pub(crate) fn call(&self, call: Call) -> Answer {
        self.send(call)?.wait()
    }

    /// Ends the bridge's input: a bridge whose input ends closes its client and exits.
    pub(crate) fn close_input(&self) {
        lock(&self.stdin).take();
    }

    /// Waits at most this long for the bridge to exit, then kills it.
    pub(crate) fn wait_for_exit(&self, timeout: Duration) -> Result<()> {
        let deadline = Instant::now() + timeout;
        let mut child = lock(&self.child);
        loop {
            match child.try_wait() {
                Ok(Some(status)) if status.success() => return Ok(()),
                Ok(Some(status)) => {
                    return Err(Error::new(
                        ErrorKind::BridgeEnded,
                        format!("The bridge exited with {status}"),
                    ));
                }
                Ok(None) if Instant::now() >= deadline => {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err(Error::new(
                        ErrorKind::BridgeEnded,
                        format!("The bridge did not exit within {timeout:?}: killed"),
                    ));
                }
                Ok(None) => std::thread::sleep(Duration::from_millis(20)),
                Err(e) => return Err(Error::io("Waiting for the bridge to exit", e)),
            }
        }
    }

    /// Kills the bridge at once, as a crash would.
    pub(crate) fn kill(&self) {
        let mut child = lock(&self.child);
        let _ = child.kill();
        let _ = child.wait();
    }
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// Reads one varint frame length; `None` at the end of the stream before it.
fn read_length(input: &mut impl Read) -> std::io::Result<Option<u64>> {
    let mut length = 0u64;
    for shift in (0..64).step_by(7) {
        let mut byte = [0u8];
        if input.read(&mut byte)? == 0 {
            return if shift == 0 {
                Ok(None)
            } else {
                Err(std::io::ErrorKind::UnexpectedEof.into())
            };
        }
        length |= u64::from(byte[0] & 0x7f) << shift;
        if byte[0] & 0x80 == 0 {
            return Ok(Some(length));
        }
    }
    Err(std::io::Error::new(
        std::io::ErrorKind::InvalidData,
        "a frame length past 64 bits",
    ))
}

fn read_answers(stdout: impl Read, waiting: &Mutex<Waiting>) {
    let mut input = BufReader::with_capacity(64 * 1024, stdout);
    let reason = loop {
        let length = match read_length(&mut input) {
            Ok(Some(length)) if length <= MAX_FRAME => length,
            Ok(Some(length)) => break format!("The bridge wrote a frame of {length} bytes"),
            Ok(None) => break "The bridge ended".to_string(),
            Err(e) => break format!("Reading the bridge's answers failed: {e}"),
        };
        let mut frame = vec![0u8; length as usize];
        if let Err(e) = input.read_exact(&mut frame) {
            break format!("Reading the bridge's answers failed: {e}");
        }
        let response = match crate::pb::Response::decode(frame.as_slice()) {
            Ok(response) => response,
            Err(e) => break format!("The bridge wrote a frame that is not a Response: {e}"),
        };
        let answer = match response.result {
            Some(response::Result::Error(error)) => Err(Error::from_bridge(error)),
            Some(result) => Ok(result),
            None => Err(Error::protocol("An answer without a result")),
        };
        if let Some(sender) = lock(waiting).senders.remove(&response.id) {
            let _ = sender.send(answer); // the caller may have stopped waiting
        }
    };
    let mut waiting = lock(waiting);
    waiting.ended = Some(reason.clone());
    for (_, sender) in waiting.senders.drain() {
        let _ = sender.send(Err(Error::new(ErrorKind::BridgeEnded, reason.clone())));
    }
}

/// The bridge's log lines (warnings and errors of the providers and their libraries) into `log`, at their level.
fn forward_log(stderr: impl Read) {
    for line in BufReader::new(stderr).lines().map_while(std::result::Result::ok) {
        if line.contains(" ERROR ") {
            log::error!(target: "rawdata_bridge", "{line}");
        } else if line.contains(" WARN ") {
            log::warn!(target: "rawdata_bridge", "{line}");
        } else {
            log::info!(target: "rawdata_bridge", "{line}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frame_lengths_are_varints() {
        assert_eq!(read_length(&mut &[0x00][..]).unwrap(), Some(0));
        assert_eq!(read_length(&mut &[0xac, 0x02][..]).unwrap(), Some(300));
        assert_eq!(
            read_length(&mut &[][..]).unwrap(),
            None,
            "the end of the stream between frames"
        );
        assert!(
            read_length(&mut &[0x80][..]).is_err(),
            "the end of the stream inside a length"
        );
        assert!(read_length(&mut &[0xff; 11][..]).is_err());
    }

    #[test]
    fn a_reader_that_ends_fails_every_waiting_request() {
        let waiting = Mutex::new(Waiting::default());
        let (sender, receiver) = mpsc::channel();
        lock(&waiting).senders.insert(1, sender);
        let mut answers = Vec::new();
        crate::pb::Response {
            id: 2,
            result: Some(response::Result::Ok(crate::pb::Ok {})),
        }
        .encode_length_delimited(&mut answers)
        .unwrap();
        read_answers(answers.as_slice(), &waiting);
        let failed = Pending { receiver }.wait().unwrap_err();
        assert_eq!(failed.kind(), ErrorKind::BridgeEnded);
        assert!(lock(&waiting).ended.is_some());
    }

    #[test]
    fn errors_carry_the_bridges_code_topic_and_id() {
        let waiting = Mutex::new(Waiting::default());
        let (sender, receiver) = mpsc::channel();
        lock(&waiting).senders.insert(7, sender);
        let mut answers = Vec::new();
        let error = crate::pb::Error {
            code: crate::pb::error::Code::DuplicateId as i32,
            message: "taken".into(),
            topic: "t".into(),
            id: vec![1; 16],
        };
        crate::pb::Response {
            id: 7,
            result: Some(response::Result::Error(error)),
        }
        .encode_length_delimited(&mut answers)
        .unwrap();
        read_answers(answers.as_slice(), &waiting);
        let failed = Pending { receiver }.wait().unwrap_err();
        assert_eq!(failed.kind(), ErrorKind::DuplicateId);
        assert_eq!(failed.topic(), Some("t"));
        assert_eq!(failed.id(), crate::Id::from_slice(&[1; 16]));
        assert_eq!(failed.message(), "taken");
    }
}

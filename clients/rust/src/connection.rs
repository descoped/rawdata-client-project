//! The bridge process and its protocol: length-delimited `Request`s on its standard input, written in the order they
//! were sent by a thread of the connection's own, and `Response`s on its standard output, matched by id since they
//! come in any order. No call writes to the bridge itself: a call takes its place in a line, waits for room in the
//! queue (64 MiB) if it must, and its answer is a [`Pending`] that a thread can wait for and a task can await.

use crate::pb::{request::Call, response};
use crate::{Error, ErrorKind, Result};
use prost::Message as _;
use std::collections::{HashMap, VecDeque};
use std::future::Future;
use std::io::{BufRead, BufReader, Read, Write};
use std::pin::Pin;
use std::process::{Child, ChildStdin, Command, ExitStatus, Stdio};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError, Weak};
use std::task::{Context, Poll, Waker};
use std::time::{Duration, Instant};

/// The largest frame the bridge writes: a receive answers at most 16 MiB or one message of a publish, which is at
/// most 512 MiB.
const MAX_FRAME: u64 = 513 * 1024 * 1024;

/// How many bytes of requests wait for the bridge's input at most. A larger request goes alone, when nothing else
/// waits.
const MAX_QUEUED: usize = 64 * 1024 * 1024;

type Answer = Result<response::Result>;

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

/// A request encoded for the bridge's input: `head` is the frame's length and the id, `body` the call, encoded
/// before the request took its place (the id is given when it does).
struct Request {
    head: Vec<u8>,
    body: Vec<u8>,
}

impl Request {
    fn size(&self) -> usize {
        self.head.len() + self.body.len()
    }
}

/// The call, encoded once, before the request waits for its place.
pub(crate) struct Encoded {
    body: Vec<u8>,
}

impl Encoded {
    pub(crate) fn new(call: &Call) -> Encoded {
        let mut body = Vec::with_capacity(call.encoded_len());
        call.encode(&mut body);
        Encoded { body }
    }

    /// The most the request takes in the queue: the body, and at most 21 bytes of framing and id.
    fn size(&self) -> usize {
        self.body.len() + 21
    }
}

/// A one-time signal a thread can wait for and a task can await: the turn of a send waiting for room.
#[derive(Default)]
struct Signal {
    state: Mutex<(bool, Option<Waker>)>,
    fired: Condvar,
}

impl Signal {
    fn fire(&self) {
        let mut state = lock(&self.state);
        state.0 = true;
        if let Some(waker) = state.1.take() {
            waker.wake();
        }
        self.fired.notify_all();
    }

    fn wait(&self) {
        let mut state = lock(&self.state);
        while !state.0 {
            state = self.fired.wait(state).unwrap_or_else(PoisonError::into_inner);
        }
        state.0 = false;
    }

    #[cfg(feature = "tokio")]
    fn poll(&self, cx: &Context<'_>) -> Poll<()> {
        let mut state = lock(&self.state);
        if state.0 {
            state.0 = false;
            Poll::Ready(())
        } else {
            state.1 = Some(cx.waker().clone());
            Poll::Pending
        }
    }
}

/// An answer to come, kept for its [`Pending`].
#[derive(Default)]
struct Slot {
    state: Mutex<SlotState>,
    answered: Condvar,
}

#[derive(Default)]
struct SlotState {
    answer: Option<Answer>,
    waker: Option<Waker>,
    /// The `Pending` was dropped before its answer came: a handle it opens is closed when it does.
    abandoned: bool,
}

/// The state of the connection, under one lock that is never held across I/O.
struct State {
    queue: VecDeque<Request>,
    /// Bytes in the queue and in the request being written.
    queued: usize,
    /// The sends waiting for room, in the order they came: only the first is told when room is made, and it takes it
    /// before any later send, so a large request is never passed over for good.
    line: VecDeque<Arc<Signal>>,
    waiting: HashMap<u64, Arc<Slot>>,
    next_id: u64,
    /// The input takes requests: closing it writes what is queued, then ends the bridge's input.
    input_open: bool,
    /// Why the connection ended; every send after it fails with it.
    ended: Option<String>,
    /// The bridge is gone, and how it exited, if that could be read.
    gone: bool,
    exit: Option<ExitStatus>,
}

impl State {
    /// Queues a request with the next id, and returns the id.
    fn queue(&mut self, body: Vec<u8>) -> u64 {
        self.next_id += 1;
        let id = self.next_id;
        let mut fields = vec![0x08]; // field 1, the id, a varint
        put_varint(&mut fields, id);
        let mut head = Vec::with_capacity(fields.len() + 10);
        put_varint(&mut head, (fields.len() + body.len()) as u64);
        head.extend_from_slice(&fields);
        let request = Request { head, body };
        self.queued += request.size();
        self.queue.push_back(request);
        id
    }
}

struct Shared {
    state: Mutex<State>,
    /// The writer's signal: a request queued, or the input closed or ended.
    to_write: Condvar,
    /// The bridge has exited and its status is known.
    exited: Condvar,
    child: Mutex<Child>,
}

/// What a send's look at the line found.
enum Turn {
    Sent(Pending),
    Wait(Arc<Signal>),
}

impl Shared {
    fn state(&self) -> MutexGuard<'_, State> {
        lock(&self.state)
    }

    /// Takes a place in the queue for an encoded request, if it is the send's turn and there is room; else a place in
    /// the line. `me` is the send's place in the line, if it has one; `wait` is false for a small request that must
    /// not wait (a close from a `Drop`), which takes its place at once.
    fn take_turn(
        self: &Arc<Self>,
        encoded: &mut Option<Encoded>,
        me: Option<&Arc<Signal>>,
        wait: bool,
    ) -> Result<Turn> {
        let mut state = self.state();
        if let Some(reason) = refusal(&state) {
            drop(state);
            if let Some(me) = me {
                self.leave(me);
            }
            return Err(reason);
        }
        let size = encoded.as_ref().map_or(0, Encoded::size);
        let first = match (me, state.line.front()) {
            (Some(me), Some(front)) => Arc::ptr_eq(me, front),
            (None, front) => front.is_none(),
            (Some(_), None) => true,
        };
        let fits = state.queued == 0 || state.queued + size <= MAX_QUEUED;
        if wait && !(first && fits) {
            if let Some(me) = me {
                return Ok(Turn::Wait(Arc::clone(me)));
            }
            let me = Arc::new(Signal::default());
            state.line.push_back(Arc::clone(&me));
            return Ok(Turn::Wait(me));
        }
        if let Some(me) = me {
            state.line.retain(|other| !Arc::ptr_eq(other, me));
        }
        let Some(Encoded { body }) = encoded.take() else {
            return Err(Error::new(ErrorKind::Internal, "A request sent twice"));
        };
        let id = state.queue(body);
        let slot = Arc::new(Slot::default());
        state.waiting.insert(id, Arc::clone(&slot));
        if let Some(next) = state.line.front() {
            next.fire(); // the next one may fit too
        }
        drop(state);
        self.to_write.notify_one();
        Ok(Turn::Sent(Pending {
            slot,
            connection: Arc::downgrade(self),
            taken: false,
        }))
    }

    /// Takes a send out of the line, and tells the next first one to look.
    fn leave(&self, me: &Arc<Signal>) {
        let mut state = self.state();
        state.line.retain(|other| !Arc::ptr_eq(other, me));
        if let Some(next) = state.line.front() {
            next.fire();
        }
    }

    /// Queues a request that does not wait for room: a close of a handle or of the client, from a `Drop` or for a
    /// handle no one holds. It fails only if the connection no longer takes requests, which then closes everything.
    fn post(self: &Arc<Self>, call: &Call) {
        if let Ok(Turn::Sent(pending)) = self.take_turn(&mut Some(Encoded::new(call)), None, false) {
            pending.forget();
        }
    }

    /// Ends the connection: every request not answered, and every send after it, fails with the reason.
    fn end(&self, reason: &str) {
        let unanswered: Vec<Arc<Slot>> = {
            let mut state = self.state();
            if state.ended.is_some() {
                return;
            }
            state.ended = Some(reason.to_string());
            for waiting in &state.line {
                waiting.fire();
            }
            state.waiting.drain().map(|(_, slot)| slot).collect()
        };
        self.to_write.notify_all();
        for slot in unanswered {
            self.settle(&slot, Err(Error::new(ErrorKind::BridgeEnded, reason)));
        }
    }

    /// Gives a slot its answer; if no one waits for it any more and it opened a handle, the handle is closed.
    fn settle(&self, slot: &Slot, answer: Answer) {
        let orphan = {
            let mut state = lock(&slot.state);
            if state.abandoned {
                Some(answer)
            } else {
                state.answer = Some(answer);
                if let Some(waker) = state.waker.take() {
                    waker.wake();
                }
                slot.answered.notify_all();
                None
            }
        };
        if let Some(Ok(response::Result::Handle(handle))) = orphan {
            let call = Call::CloseHandle(crate::pb::CloseHandle { handle: handle.handle });
            let mut state = self.state();
            if refusal(&state).is_none() {
                state.queue(Encoded::new(&call).body); // its answer is not waited for
                drop(state);
                self.to_write.notify_one();
            }
        }
    }
}

fn refusal(state: &State) -> Option<Error> {
    if let Some(reason) = &state.ended {
        Some(Error::new(ErrorKind::BridgeEnded, reason.clone()))
    } else if !state.input_open {
        Some(Error::new(ErrorKind::BridgeEnded, "The bridge's input is closed"))
    } else {
        None
    }
}

fn put_varint(out: &mut Vec<u8>, mut value: u64) {
    while value > 0x7f {
        out.push((value & 0x7f) as u8 | 0x80);
        value >>= 7;
    }
    out.push((value & 0x7f) as u8);
}

/// An answer to come. A thread waits for it with [`Pending::wait`]; a task awaits it. Dropped before its answer came,
/// a handle the answer opens is closed in the bridge.
pub(crate) struct Pending {
    slot: Arc<Slot>,
    connection: Weak<Shared>,
    taken: bool,
}

impl Pending {
    /// Waits for the answer.
    pub(crate) fn wait(mut self) -> Answer {
        let mut state = lock(&self.slot.state);
        loop {
            if let Some(answer) = state.answer.take() {
                self.taken = true;
                return answer;
            }
            state = self.slot.answered.wait(state).unwrap_or_else(PoisonError::into_inner);
        }
    }

    /// Lets the answer go: for a request whose answer no one needs.
    fn forget(mut self) {
        self.taken = true;
    }
}

impl Future for Pending {
    type Output = Answer;

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Answer> {
        let mut state = lock(&self.slot.state);
        if let Some(answer) = state.answer.take() {
            drop(state);
            self.taken = true;
            Poll::Ready(answer)
        } else {
            state.waker = Some(cx.waker().clone());
            Poll::Pending
        }
    }
}

impl Drop for Pending {
    fn drop(&mut self) {
        if self.taken {
            return;
        }
        let arrived = {
            let mut state = lock(&self.slot.state);
            state.abandoned = true;
            state.answer.take()
        };
        if let (Some(Ok(response::Result::Handle(handle))), Some(connection)) = (arrived, self.connection.upgrade()) {
            connection.post(&Call::CloseHandle(crate::pb::CloseHandle { handle: handle.handle }));
        }
    }
}

#[cfg(feature = "tokio")]
/// A send that waits for its turn as a task: it took its place in the line when it was made, so sends keep the order
/// they were made in, whenever they are awaited. Dropped before its turn, it leaves the line and sends nothing.
pub(crate) struct SendTurn {
    connection: Arc<Shared>,
    encoded: Option<Encoded>,
    turn: std::result::Result<Option<Pending>, Option<Error>>,
    me: Option<Arc<Signal>>,
}

#[cfg(feature = "tokio")]
impl Future for SendTurn {
    type Output = Result<Pending>;

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Result<Pending>> {
        let this = &mut *self;
        loop {
            match &mut this.turn {
                Ok(Some(_)) => {
                    if let Ok(Some(pending)) = std::mem::replace(&mut this.turn, Ok(None)) {
                        return Poll::Ready(Ok(pending));
                    }
                }
                Err(error) => {
                    let error = error
                        .take()
                        .unwrap_or_else(|| Error::new(ErrorKind::Internal, "Polled again"));
                    return Poll::Ready(Err(error));
                }
                Ok(None) => {}
            }
            let Some(me) = this.me.clone() else {
                return Poll::Ready(Err(Error::new(ErrorKind::Internal, "Polled again")));
            };
            if me.poll(cx).is_pending() {
                return Poll::Pending;
            }
            match this.connection.take_turn(&mut this.encoded, Some(&me), true) {
                Ok(Turn::Sent(pending)) => {
                    this.me = None;
                    this.turn = Ok(Some(pending));
                }
                Ok(Turn::Wait(_)) => {}
                Err(error) => {
                    this.me = None;
                    this.turn = Err(Some(error));
                }
            }
        }
    }
}

#[cfg(feature = "tokio")]
impl Drop for SendTurn {
    fn drop(&mut self) {
        if let Some(me) = self.me.take() {
            self.connection.leave(&me);
        }
    }
}

/// The bridge process and its protocol.
pub(crate) struct Connection {
    shared: Arc<Shared>,
}

impl Connection {
    /// Starts the bridge with this command; its input is written, and its answers and log read, by threads of their
    /// own.
    pub(crate) fn start(mut command: Command) -> Result<Connection> {
        let shown = format!("{command:?}");
        let mut child = command
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|e| Error::runtime(format!("The bridge did not start ({shown}): {e}")))?;
        let (Some(stdin), Some(stdout), Some(stderr)) = (child.stdin.take(), child.stdout.take(), child.stderr.take())
        else {
            let _ = child.kill();
            let _ = child.wait();
            return Err(Error::runtime("The bridge has no standard input, output or error"));
        };
        let shared = Arc::new(Shared {
            state: Mutex::new(State {
                queue: VecDeque::new(),
                queued: 0,
                line: VecDeque::new(),
                waiting: HashMap::new(),
                next_id: 0,
                input_open: true,
                ended: None,
                gone: false,
                exit: None,
            }),
            to_write: Condvar::new(),
            exited: Condvar::new(),
            child: Mutex::new(child),
        });
        let spawn = |name: &str, work: Box<dyn FnOnce() + Send>| {
            std::thread::Builder::new()
                .name(name.into())
                .spawn(work)
                .map(|_| ())
                .map_err(|e| Error::io(format!("Starting the thread {name}"), e))
        };
        let (reading, writing) = (Arc::clone(&shared), Arc::clone(&shared));
        let started = spawn("rawdata-bridge-log", Box::new(move || forward_log(stderr)))
            .and_then(|()| {
                spawn(
                    "rawdata-bridge-writer",
                    Box::new(move || write_requests(stdin, &writing)),
                )
            })
            .and_then(|()| {
                spawn(
                    "rawdata-bridge-reader",
                    Box::new(move || read_answers(stdout, &reading)),
                )
            });
        if let Err(e) = started {
            let mut child = lock(&shared.child);
            let _ = child.kill(); // no bridge left running without its threads
            let _ = child.wait();
            drop(child);
            shared.end(e.message());
            return Err(e);
        }
        Ok(Connection { shared })
    }

    /// Sends a request; while the queue is full it waits for its turn. The answer is to come.
    pub(crate) fn send(&self, call: &Call) -> Result<Pending> {
        let mut encoded = Some(Encoded::new(call));
        let mut me = None;
        loop {
            match self.shared.take_turn(&mut encoded, me.as_ref(), true)? {
                Turn::Sent(pending) => return Ok(pending),
                Turn::Wait(signal) => {
                    signal.wait();
                    me = Some(signal);
                }
            }
        }
    }

    #[cfg(feature = "tokio")]
    /// A send for a task: it takes its place in the line now, and its future gives the answer to come once it was
    /// queued.
    pub(crate) fn send_async(&self, call: &Call) -> SendTurn {
        let mut encoded = Some(Encoded::new(call));
        let (turn, me) = match self.shared.take_turn(&mut encoded, None, true) {
            Ok(Turn::Sent(pending)) => (Ok(Some(pending)), None),
            Ok(Turn::Wait(me)) => (Ok(None), Some(me)),
            Err(error) => (Err(Some(error)), None),
        };
        SendTurn {
            connection: Arc::clone(&self.shared),
            encoded,
            turn,
            me,
        }
    }

    /// Sends a request and waits for its answer.
    pub(crate) fn call(&self, call: &Call) -> Answer {
        self.send(call)?.wait()
    }

    /// Queues a small request without waiting for room or for its answer: for a `Drop`, which must not block.
    pub(crate) fn post(&self, call: &Call) {
        self.shared.post(call);
    }

    /// Ends the bridge's input once what is queued is written: a bridge whose input ends closes its client and
    /// exits. It never blocks.
    pub(crate) fn close_input(&self) {
        let mut state = self.shared.state();
        if state.input_open {
            state.input_open = false;
            for waiting in &state.line {
                waiting.fire();
            }
            drop(state);
            self.shared.to_write.notify_all();
        }
    }

    /// Waits at most this long for the bridge to exit, then kills it.
    pub(crate) fn wait_for_exit(&self, timeout: Duration) -> Result<()> {
        let deadline = Instant::now() + timeout;
        let mut state = self.shared.state();
        while !state.gone {
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                drop(state);
                self.kill();
                return Err(Error::new(
                    ErrorKind::BridgeEnded,
                    format!("The bridge did not exit within {timeout:?}: killed"),
                ));
            }
            state = self
                .shared
                .exited
                .wait_timeout(state, left)
                .unwrap_or_else(PoisonError::into_inner)
                .0;
        }
        match state.exit {
            Some(status) if status.success() => Ok(()),
            Some(status) => Err(Error::new(
                ErrorKind::BridgeEnded,
                format!("The bridge exited with {status}"),
            )),
            None => Err(Error::new(
                ErrorKind::BridgeEnded,
                "The bridge's exit status could not be read",
            )),
        }
    }

    /// Kills the bridge at once, as a crash would, and waits until it is gone.
    pub(crate) fn kill(&self) {
        let _ = lock(&self.shared.child).kill();
        let mut state = self.shared.state();
        while !state.gone {
            state = self.shared.exited.wait(state).unwrap_or_else(PoisonError::into_inner);
        }
    }
}

/// Writes the queued requests to the bridge's input, in order, until the input is closed or the connection ends;
/// then ends the input. A failed write closes the input and leaves the end to the reader, which reads the answers
/// the bridge gave and knows how it exited.
fn write_requests(mut stdin: ChildStdin, shared: &Shared) {
    loop {
        let request = {
            let mut state = shared.state();
            while state.queue.is_empty() && state.input_open && state.ended.is_none() {
                state = shared.to_write.wait(state).unwrap_or_else(PoisonError::into_inner);
            }
            match state.queue.pop_front() {
                Some(request) if state.ended.is_none() => request,
                _ => return, // stdin is dropped: the bridge's input ends
            }
        };
        let written = stdin
            .write_all(&request.head)
            .and_then(|()| stdin.write_all(&request.body))
            .and_then(|()| stdin.flush());
        let mut state = shared.state();
        state.queued -= request.size();
        if written.is_err() {
            state.input_open = false;
            state.queue.clear();
            state.queued = 0;
            for waiting in &state.line {
                waiting.fire();
            }
            return;
        }
        if let Some(next) = state.line.front() {
            next.fire();
        }
    }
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

/// Reads one answer; `Ok(None)` at the end of the stream, `Err` with the reason the protocol broke.
fn read_answer(input: &mut impl Read) -> std::result::Result<Option<(u64, Answer)>, String> {
    let length = match read_length(input) {
        Ok(Some(length)) if length <= MAX_FRAME => length,
        Ok(Some(length)) => return Err(format!("The bridge wrote a frame of {length} bytes")),
        Ok(None) => return Ok(None),
        Err(e) => return Err(format!("Reading the bridge's answers failed: {e}")),
    };
    let mut frame = vec![0u8; usize::try_from(length).map_err(|e| e.to_string())?];
    input
        .read_exact(&mut frame)
        .map_err(|e| format!("Reading the bridge's answers failed: {e}"))?;
    let response = crate::pb::Response::decode(frame.as_slice())
        .map_err(|e| format!("The bridge wrote a frame that is not a Response: {e}"))?;
    let answer = match response.result {
        Some(response::Result::Error(error)) => Err(Error::from_bridge(error)),
        Some(result) => Ok(result),
        None => Err(Error::protocol("An answer without a result")),
    };
    Ok(Some((response.id, answer)))
}

/// Reads the answers until the bridge's output ends, then waits for the bridge to exit (so no process is left behind)
/// and ends the connection with how it ended.
fn read_answers(stdout: impl Read, shared: &Shared) {
    let mut input = BufReader::with_capacity(64 * 1024, stdout);
    let broken = loop {
        match read_answer(&mut input) {
            Ok(Some((id, answer))) => {
                let slot = shared.state().waiting.remove(&id);
                if let Some(slot) = slot {
                    shared.settle(&slot, answer);
                }
            }
            Ok(None) => break None,
            Err(reason) => {
                let _ = lock(&shared.child).kill();
                break Some(reason);
            }
        }
    };
    let status = loop {
        let mut child = lock(&shared.child);
        match child.try_wait() {
            Ok(Some(status)) => break Some(status),
            Ok(None) => {
                drop(child);
                std::thread::sleep(Duration::from_millis(10));
            }
            Err(_) => break None,
        }
    };
    let reason = broken.unwrap_or_else(|| match status {
        Some(status) => format!("The bridge exited with {status}"),
        None => "The bridge ended".to_string(),
    });
    shared.end(&reason);
    let mut state = shared.state();
    state.exit = status;
    state.gone = true;
    drop(state);
    shared.exited.notify_all();
}

/// The bridge's log lines (warnings and errors of the providers and their libraries) into `log`, at their level. It
/// reads to the end whatever the lines hold, so the bridge never blocks on a full pipe.
fn forward_log(stderr: impl Read) {
    let mut input = BufReader::new(stderr);
    let mut bytes = Vec::new();
    loop {
        bytes.clear();
        match input.read_until(b'\n', &mut bytes) {
            Ok(0) | Err(_) => return,
            Ok(_) => {}
        }
        let line = String::from_utf8_lossy(&bytes);
        let line = line.trim_end_matches(['\r', '\n']);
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
    fn the_head_and_body_are_the_request_prost_writes() {
        let call = Call::Flush(crate::pb::Flush {
            topic: Some("t".into()),
        });
        let encoded = Encoded::new(&call);
        let mut fields = vec![0x08];
        put_varint(&mut fields, 300);
        let mut frame = Vec::new();
        put_varint(&mut frame, (fields.len() + encoded.body.len()) as u64);
        frame.extend_from_slice(&fields);
        frame.extend_from_slice(&encoded.body);
        let expected = crate::pb::Request {
            id: 300,
            call: Some(call),
        }
        .encode_length_delimited_to_vec();
        assert_eq!(frame, expected);
        assert!(frame.len() <= encoded.size());
    }

    #[test]
    fn errors_carry_the_bridges_code_topic_and_id() {
        let error = crate::pb::Error {
            code: crate::pb::error::Code::DuplicateId as i32,
            message: "taken".into(),
            topic: "t".into(),
            id: vec![1; 16],
        };
        let mut answers = Vec::new();
        crate::pb::Response {
            id: 7,
            result: Some(response::Result::Error(error)),
        }
        .encode_length_delimited(&mut answers)
        .unwrap();
        let (id, answer) = read_answer(&mut answers.as_slice()).unwrap().unwrap();
        assert_eq!(id, 7);
        let failed = answer.unwrap_err();
        assert_eq!(failed.kind(), ErrorKind::DuplicateId);
        assert_eq!(failed.topic(), Some("t"));
        assert_eq!(failed.id(), crate::Id::from_slice(&[1; 16]));
        assert_eq!(failed.message(), "taken");
        assert_eq!(read_answer(&mut &[][..]).unwrap().map(|(id, _)| id), None);
    }
}

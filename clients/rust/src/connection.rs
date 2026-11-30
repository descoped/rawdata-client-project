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

/// The most framing a request takes besides its call: the frame's length (a varint of at most 10 bytes), the id's
/// tag (1 byte) and the id (a varint of at most 10 bytes).
const FRAMING: usize = 21;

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
}

fn fits(queued: usize, size: usize) -> bool {
    queued == 0 || queued + size <= MAX_QUEUED
}

/// A send's place in the line. The connection fills it when the send's turn comes: whoever makes room (the writer, a
/// send that leaves the line) queues the first requests of the line itself, so a send never waits for one before it
/// to be polled. It has one waiter (a thread, or one future), whose waker is the only one kept.
#[derive(Default)]
struct Ticket {
    state: Mutex<TicketState>,
    filled: Condvar,
}

#[derive(Default)]
struct TicketState {
    /// The queued request's answer to come, or why it was not queued.
    outcome: Option<Result<Arc<Slot>>>,
    waker: Option<Waker>,
    /// The waiter left after its request was queued: the answer is abandoned.
    abandoned: bool,
}

/// A request waiting in the line for room in the queue.
struct Waiter {
    ticket: Arc<Ticket>,
    body: Vec<u8>,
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
    /// The requests waiting for room, in the order they were sent: they are queued in that order, before any later
    /// send, so a large request is never passed over for good.
    line: VecDeque<Waiter>,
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

/// Tickets to fill once the state's lock is let go.
type Filled = Vec<(Arc<Ticket>, Result<Arc<Slot>>)>;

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

    /// Queues a request, and keeps a slot for its answer.
    fn send(&mut self, body: Vec<u8>) -> Arc<Slot> {
        let id = self.queue(body);
        let slot = Arc::new(Slot::default());
        self.waiting.insert(id, Arc::clone(&slot));
        slot
    }

    /// Queues the first requests of the line, as many as there is room for.
    fn admit(&mut self) -> Filled {
        let mut filled = Vec::new();
        while self
            .line
            .front()
            .is_some_and(|first| fits(self.queued, first.body.len() + FRAMING))
        {
            if let Some(waiter) = self.line.pop_front() {
                let slot = self.send(waiter.body);
                filled.push((waiter.ticket, Ok(slot)));
            }
        }
        filled
    }

    /// Refuses every request of the line: the connection takes no more.
    fn refuse_line(&mut self, reason: &Error) -> Filled {
        self.line
            .drain(..)
            .map(|waiter| {
                let refused = Error::new(reason.kind(), reason.message());
                (waiter.ticket, Err(refused))
            })
            .collect()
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

/// What a send found.
enum Turn {
    Sent(Pending),
    Wait(Arc<Ticket>),
}

impl Shared {
    fn state(&self) -> MutexGuard<'_, State> {
        lock(&self.state)
    }

    fn pending(self: &Arc<Self>, slot: Arc<Slot>) -> Pending {
        Pending {
            slot,
            connection: Arc::downgrade(self),
            taken: false,
        }
    }

    /// Queues an encoded request if nothing waits before it and there is room; else it joins the end of the line.
    /// `wait` is false for a small request that must not wait (a close from a `Drop`), which is queued at once.
    fn enter(self: &Arc<Self>, encoded: Encoded, wait: bool) -> Result<Turn> {
        let mut state = self.state();
        if let Some(reason) = refusal(&state) {
            return Err(reason);
        }
        if !wait || (state.line.is_empty() && fits(state.queued, encoded.body.len() + FRAMING)) {
            let slot = state.send(encoded.body);
            drop(state);
            self.to_write.notify_one();
            return Ok(Turn::Sent(self.pending(slot)));
        }
        let ticket = Arc::new(Ticket::default());
        state.line.push_back(Waiter {
            ticket: Arc::clone(&ticket),
            body: encoded.body,
        });
        Ok(Turn::Wait(ticket))
    }

    /// Fills tickets, once the state's lock is let go; a ticket whose waiter left abandons its answer.
    fn fill(self: &Arc<Self>, filled: Filled) {
        if filled.iter().any(|(_, outcome)| outcome.is_ok()) {
            self.to_write.notify_one();
        }
        for (ticket, outcome) in filled {
            let mut state = lock(&ticket.state);
            if state.abandoned {
                drop(state);
                if let Ok(slot) = outcome {
                    drop(self.pending(slot)); // abandoned: a handle it opens is closed
                }
            } else {
                state.outcome = Some(outcome);
                if let Some(waker) = state.waker.take() {
                    waker.wake();
                }
                ticket.filled.notify_all();
            }
        }
    }

    /// A waiter leaves: out of the line if its request was not queued (which may make the turn of the next ones),
    /// else its answer is abandoned.
    #[cfg(feature = "tokio")]
    fn leave(self: &Arc<Self>, ticket: &Arc<Ticket>) {
        let mut state = self.state();
        if let Some(at) = state.line.iter().position(|waiter| Arc::ptr_eq(&waiter.ticket, ticket)) {
            state.line.remove(at);
            let filled = state.admit();
            drop(state);
            self.fill(filled);
            return;
        }
        drop(state);
        let outcome = {
            let mut state = lock(&ticket.state);
            state.abandoned = true;
            state.outcome.take()
        };
        if let Some(Ok(slot)) = outcome {
            drop(self.pending(slot));
        }
    }

    /// Queues a request that does not wait for room: a close of a handle or of the client, from a `Drop` or for a
    /// handle no one holds. It fails only if the connection no longer takes requests, which then closes everything.
    fn post(self: &Arc<Self>, call: &Call) {
        if let Ok(Turn::Sent(pending)) = self.enter(Encoded::new(call), false) {
            pending.forget();
        }
    }

    /// Ends the connection: every request not answered, and every send after it, fails with the reason.
    fn end(self: &Arc<Self>, reason: &str) {
        let (unanswered, refused): (Vec<Arc<Slot>>, Filled) = {
            let mut state = self.state();
            if state.ended.is_some() {
                return;
            }
            state.ended = Some(reason.to_string());
            let refused = state.refuse_line(&Error::new(ErrorKind::BridgeEnded, reason));
            (state.waiting.drain().map(|(_, slot)| slot).collect(), refused)
        };
        self.to_write.notify_all();
        self.fill(refused);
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

    /// Closes the input: what is queued is written, then the bridge's input ends; the line is refused.
    fn close_input(self: &Arc<Self>, reason: &str) {
        let refused = {
            let mut state = self.state();
            if !state.input_open {
                return;
            }
            state.input_open = false;
            state.refuse_line(&Error::new(ErrorKind::BridgeEnded, reason))
        };
        self.to_write.notify_all();
        self.fill(refused);
    }
}

fn refusal(state: &State) -> Option<Error> {
    if let Some(reason) = &state.ended {
        Some(Error::new(ErrorKind::BridgeEnded, reason.clone()))
    } else if !state.input_open {
        Some(Error::new(
            ErrorKind::BridgeEnded,
            "The bridge's input is closed: the client was closed, or the bridge is ending",
        ))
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

/// A send for a task. It took its place when it was made, so sends keep the order they were made in, whenever they
/// are awaited; its request is queued in its turn whether or not the future is polled then. Dropped before its turn,
/// it leaves the line and sends nothing; dropped after, its answer is abandoned.
#[cfg(feature = "tokio")]
pub(crate) struct SendTurn {
    connection: Arc<Shared>,
    turn: Option<std::result::Result<Pending, Error>>,
    ticket: Option<Arc<Ticket>>,
}

#[cfg(feature = "tokio")]
impl Future for SendTurn {
    type Output = Result<Pending>;

    fn poll(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Result<Pending>> {
        let this = &mut *self;
        if let Some(turn) = this.turn.take() {
            return Poll::Ready(turn);
        }
        let Some(ticket) = this.ticket.clone() else {
            return Poll::Ready(Err(Error::new(ErrorKind::Internal, "Polled again")));
        };
        let mut state = lock(&ticket.state);
        if let Some(outcome) = state.outcome.take() {
            drop(state);
            this.ticket = None;
            Poll::Ready(outcome.map(|slot| this.connection.pending(slot)))
        } else {
            state.waker = Some(cx.waker().clone());
            Poll::Pending
        }
    }
}

#[cfg(feature = "tokio")]
impl Drop for SendTurn {
    fn drop(&mut self) {
        if let Some(ticket) = self.ticket.take() {
            self.connection.leave(&ticket);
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

    /// Sends a request; while the queue is full it waits in the line for its turn. The answer is to come.
    pub(crate) fn send(&self, call: &Call) -> Result<Pending> {
        match self.shared.enter(Encoded::new(call), true)? {
            Turn::Sent(pending) => Ok(pending),
            Turn::Wait(ticket) => {
                let mut state = lock(&ticket.state);
                loop {
                    if let Some(outcome) = state.outcome.take() {
                        return outcome.map(|slot| self.shared.pending(slot));
                    }
                    state = ticket.filled.wait(state).unwrap_or_else(PoisonError::into_inner);
                }
            }
        }
    }

    /// A send for a task: it takes its place now, and its future gives the answer to come once it was queued.
    #[cfg(feature = "tokio")]
    pub(crate) fn send_async(&self, call: &Call) -> SendTurn {
        let (turn, ticket) = match self.shared.enter(Encoded::new(call), true) {
            Ok(Turn::Sent(pending)) => (Some(Ok(pending)), None),
            Ok(Turn::Wait(ticket)) => (None, Some(ticket)),
            Err(error) => (Some(Err(error)), None),
        };
        SendTurn {
            connection: Arc::clone(&self.shared),
            turn,
            ticket,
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
        self.shared.close_input("The client is closed");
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
/// then ends the input. After each write it queues the first requests of the line that now have room. A failed
/// write closes the input and leaves the end to the reader, which reads the answers the bridge gave and knows how it
/// exited.
fn write_requests(mut stdin: ChildStdin, shared: &Arc<Shared>) {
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
        let filled = {
            let mut state = shared.state();
            state.queued -= request.size();
            if written.is_ok() {
                state.admit()
            } else {
                state.input_open = false;
                state.queue.clear();
                state.queued = 0;
                state.refuse_line(&Error::new(
                    ErrorKind::BridgeEnded,
                    "The bridge took no more requests: it is ending",
                ))
            }
        };
        shared.fill(filled);
        if written.is_err() {
            return;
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
/// and ends the connection with how it ended. A bridge that closed its output and runs on more than 5 seconds ends
/// the connection at once; it is still waited for.
fn read_answers(stdout: impl Read, shared: &Arc<Shared>) {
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
    let patience = Instant::now() + Duration::from_secs(5);
    let status = loop {
        let mut child = lock(&shared.child);
        match child.try_wait() {
            Ok(Some(status)) => break Some(status),
            Ok(None) => {
                drop(child);
                if Instant::now() >= patience {
                    let reason = broken.clone();
                    shared.end(&reason.unwrap_or_else(|| "The bridge closed its output and runs on".to_string()));
                }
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
        assert!(frame.len() <= encoded.body.len() + FRAMING);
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

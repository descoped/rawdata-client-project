use crate::message::Id;
use std::fmt;

/// What a failure of the rawdata client means, as the bridge names the Java API's exceptions.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[non_exhaustive]
pub enum ErrorKind {
    /// A failure without a kind of its own: a bug, or a library's failure in the bridge.
    Internal,
    /// An argument the API refuses: a limit, a topic name, a NUL or an unpaired surrogate, a provider the bridge lacks.
    InvalidArgument,
    /// The store failed, does not exist, or refused the credentials.
    Rawdata,
    /// The client, producer or consumer is closed.
    Closed,
    /// Another process writes the topic: only one process writes a topic.
    WriterConflict,
    /// The id is taken by another message of the topic.
    DuplicateId,
    /// A cursor's position is not in the topic.
    NoSuchPosition,
    /// A required argument is absent.
    NullArgument,
    /// A call the client's state does not allow.
    IllegalState,
    /// A call the provider does not support, or a protocol version the bridge does not speak.
    Unsupported,
    /// The handle of a producer, consumer or cursor is not open in the bridge.
    NoSuchHandle,
    /// The bridge process ended: it exited, crashed or was killed. Every call after it fails.
    BridgeEnded,
    /// The bridge's runtime could not be found, downloaded or started.
    Runtime,
    /// The bridge answered something this client does not understand.
    Protocol,
    /// Reading or writing the bridge's pipes, or a file, failed.
    Io,
}

/// A failure of the rawdata client, with the topic and the id where the bridge names them.
#[derive(Debug)]
pub struct Error {
    kind: ErrorKind,
    message: String,
    topic: Option<String>,
    id: Option<Id>,
    source: Option<Box<dyn std::error::Error + Send + Sync>>,
}

impl Error {
    pub(crate) fn new(kind: ErrorKind, message: impl Into<String>) -> Error {
        Error {
            kind,
            message: message.into(),
            topic: None,
            id: None,
            source: None,
        }
    }

    pub(crate) fn io(context: impl Into<String>, source: std::io::Error) -> Error {
        let context = context.into();
        Error {
            kind: ErrorKind::Io,
            message: format!("{context}: {source}"),
            topic: None,
            id: None,
            source: Some(Box::new(source)),
        }
    }

    pub(crate) fn runtime(message: impl Into<String>) -> Error {
        Error::new(ErrorKind::Runtime, message)
    }

    pub(crate) fn protocol(message: impl Into<String>) -> Error {
        Error::new(ErrorKind::Protocol, message)
    }

    pub(crate) fn closed(what: &str) -> Error {
        Error::new(ErrorKind::Closed, format!("{what} is closed"))
    }

    pub(crate) fn from_bridge(error: crate::pb::Error) -> Error {
        use crate::pb::error::Code;
        let kind = match Code::try_from(error.code).unwrap_or(Code::Internal) {
            Code::Internal => ErrorKind::Internal,
            Code::InvalidArgument => ErrorKind::InvalidArgument,
            Code::Rawdata => ErrorKind::Rawdata,
            Code::Closed => ErrorKind::Closed,
            Code::WriterConflict => ErrorKind::WriterConflict,
            Code::DuplicateId => ErrorKind::DuplicateId,
            Code::NoSuchPosition => ErrorKind::NoSuchPosition,
            Code::NullArgument => ErrorKind::NullArgument,
            Code::IllegalState => ErrorKind::IllegalState,
            Code::Unsupported => ErrorKind::Unsupported,
            Code::NoSuchHandle => ErrorKind::NoSuchHandle,
        };
        Error {
            kind,
            message: error.message,
            topic: (!error.topic.is_empty()).then_some(error.topic),
            id: Id::from_slice(&error.id),
            source: None,
        }
    }

    /// What the failure means.
    #[must_use]
    pub fn kind(&self) -> ErrorKind {
        self.kind
    }

    /// The message, as the bridge or this client wrote it.
    #[must_use]
    pub fn message(&self) -> &str {
        &self.message
    }

    /// The topic, for a writer conflict or a duplicate id.
    #[must_use]
    pub fn topic(&self) -> Option<&str> {
        self.topic.as_deref()
    }

    /// The id, for a duplicate id.
    #[must_use]
    pub fn id(&self) -> Option<Id> {
        self.id
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{:?}: {}", self.kind, self.message)
    }
}

impl std::error::Error for Error {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        self.source
            .as_deref()
            .map(|source| source as &(dyn std::error::Error + 'static))
    }
}

/// The result of a call of the rawdata client.
pub type Result<T> = std::result::Result<T, Error>;

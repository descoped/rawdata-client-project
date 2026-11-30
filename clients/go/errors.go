package rawdata

import (
	"errors"
	"fmt"
)

// Kind is the kind of an [Error]: one for each error code of the bridge, and the client's own.
type Kind int

// The kinds, numbered as the bridge's error codes in rawdata_bridge.proto; the client's own come after them.
const (
	Internal        Kind = 0   // a failure of the bridge itself
	InvalidArgument Kind = 1   // an argument the API refuses: a limit, a topic name, a NUL, a provider the bridge lacks
	Store           Kind = 2   // the store failed, does not exist, or refused the credentials
	Closed          Kind = 3   // the client, producer or consumer is closed
	WriterConflict  Kind = 4   // another process writes the topic: only one process writes a topic
	DuplicateID     Kind = 5   // the id is taken by another message of the topic
	NoSuchPosition  Kind = 6   // a cursor's position is not in the topic
	NullArgument    Kind = 7   // a required argument is absent
	IllegalState    Kind = 8   // a call the client's state does not allow
	Unsupported     Kind = 9   // a call the provider does not support, or a protocol version the bridge does not speak
	NoSuchHandle    Kind = 10  // the handle of a producer, consumer or cursor is not open in the bridge
	BridgeEnded     Kind = 100 // the bridge process ended: every call after it fails
	RuntimeMissing  Kind = 101 // the bridge's runtime could not be found or started
	Protocol        Kind = 102 // the bridge answered something this client does not understand
)

var kindNames = map[Kind]string{
	Internal: "internal", InvalidArgument: "invalid argument", Store: "store", Closed: "closed",
	WriterConflict: "writer conflict", DuplicateID: "duplicate id", NoSuchPosition: "no such position",
	NullArgument: "null argument", IllegalState: "illegal state", Unsupported: "unsupported",
	NoSuchHandle: "no such handle", BridgeEnded: "bridge ended", RuntimeMissing: "runtime", Protocol: "protocol",
}

func (k Kind) String() string {
	if name, ok := kindNames[k]; ok {
		return name
	}
	return fmt.Sprintf("kind %d", int(k))
}

// Error is a failure of the rawdata client, with the topic and the id where the bridge names them.
type Error struct {
	Kind    Kind
	Message string
	Topic   string // empty if none
	ID      *ID    // nil if none
	cause   error
}

func (e *Error) Error() string {
	return fmt.Sprintf("rawdata: %s: %s", e.Kind, e.Message)
}

func (e *Error) Unwrap() error {
	return e.cause
}

// Is makes errors.Is(err, &rawdata.Error{Kind: rawdata.WriterConflict}) match any error of that kind.
func (e *Error) Is(target error) bool {
	other, ok := errors.AsType[*Error](target)
	return ok && other.Message == "" && other.Kind == e.Kind
}

// KindOf is the kind of an error of this package, and false for any other error.
func KindOf(err error) (Kind, bool) {
	if e, ok := errors.AsType[*Error](err); ok {
		return e.Kind, true
	}
	return 0, false
}

func newError(kind Kind, message string) *Error {
	return &Error{Kind: kind, Message: message}
}

func protocolError(message string) *Error {
	return newError(Protocol, message)
}

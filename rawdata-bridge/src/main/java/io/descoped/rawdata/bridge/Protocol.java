package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataDuplicateIdException;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataNoSuchPositionException;
import io.descoped.rawdata.api.RawdataWriterConflictException;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The field numbers of {@code rawdata_bridge.proto}, and what both sides of the bridge encode and decode alike:
 * messages, ids and errors. {@code ProtocolTest} checks the numbers against the {@code .proto} file.
 */
final class Protocol {

    // Request
    static final int REQUEST_ID = 1;
    static final int OPEN = 2;
    static final int CLOSE = 3;
    static final int OPEN_PRODUCER = 4;
    static final int PUBLISH = 5;
    static final int OPEN_CURSOR = 6;
    static final int OPEN_CONSUMER = 7;
    static final int RECEIVE = 8;
    static final int SEEK = 9;
    static final int CLOSE_HANDLE = 10;
    static final int LAST_MESSAGE = 11;
    static final int FLUSH = 12;
    static final int METADATA_KEYS = 13;
    static final int METADATA_GET = 14;
    static final int METADATA_PUT = 15;
    static final int METADATA_REMOVE = 16;

    // Open: map<string, string> configuration = 1, whose entries are key = 1, value = 2
    static final int CONFIGURATION = 1;
    static final int OPEN_PROTOCOL_VERSION = 2;
    static final int MAP_KEY = 1;
    static final int MAP_VALUE = 2;

    // The fields of the calls: a topic is always 1, a handle always 1
    static final int TOPIC = 1;
    static final int HANDLE = 1;
    static final int PUBLISH_MESSAGES = 2;
    static final int CURSOR_ID = 2;
    static final int CURSOR_POSITION = 3;
    static final int CURSOR_INCLUSIVE = 4;
    static final int CURSOR_APPROX_TIMESTAMP = 5;
    static final int CURSOR_TOLERANCE_SECONDS = 6;
    static final int CURSOR_TOLERANCE_NANOS = 7;
    static final int CONSUMER_CURSOR = 2;
    static final int RECEIVE_MAX_MESSAGES = 2;
    static final int RECEIVE_TIMEOUT_MILLIS = 3;
    static final int RECEIVE_ACK = 4;
    static final int SEEK_TIMESTAMP = 2;
    static final int METADATA_KEY = 2;
    static final int METADATA_VALUE = 3;

    // Message and Entry
    static final int MESSAGE_ID = 1;
    static final int MESSAGE_ORDERING_GROUP = 2;
    static final int MESSAGE_SEQUENCE_NUMBER = 3;
    static final int MESSAGE_POSITION = 4;
    static final int MESSAGE_DATA = 5;
    static final int ENTRY_KEY = 1;
    static final int ENTRY_VALUE = 2;

    // Response
    static final int RESPONSE_ID = 1;
    static final int OK = 2;
    static final int HANDLE_RESULT = 3;
    static final int MESSAGES_RESULT = 4;
    static final int KEYS_RESULT = 5;
    static final int VALUE_RESULT = 6;
    static final int ERROR = 7;
    static final int OPENED = 8;
    static final int OPENED_PROTOCOL_VERSION = 1;
    static final int OPENED_BRIDGE_VERSION = 2;
    static final int OPENED_PROVIDERS = 3;
    static final int MESSAGES = 1;
    static final int MESSAGES_BATCH = 2;
    static final int KEYS = 1;
    static final int VALUE = 1;

    // Error
    static final int ERROR_CODE = 1;
    static final int ERROR_MESSAGE = 2;
    static final int ERROR_TOPIC = 3;
    static final int ERROR_ID = 4;

    /**
     * Error.Code, in the order of its numbers.
     */
    enum Code {
        INTERNAL, INVALID_ARGUMENT, RAWDATA, CLOSED, WRITER_CONFLICT, DUPLICATE_ID, NO_SUCH_POSITION, NULL_ARGUMENT,
        ILLEGAL_STATE, UNSUPPORTED, NO_SUCH_HANDLE;

        static Code of(long number) {
            return number >= 0 && number < values().length ? values()[(int) number] : INTERNAL;
        }
    }

    private Protocol() {
    }

    /**
     * An id as 16 bytes, big endian; null as no bytes (an absent id).
     */
    static byte[] bytes(UUID id) {
        if (id == null) {
            return new byte[0];
        }
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    /**
     * An id from 16 bytes; null if empty.
     *
     * @throws ProtocolException if it is neither empty nor 16 bytes
     */
    static UUID id(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        if (bytes.length != 16) {
            throw new ProtocolException("An id is 16 bytes, not " + bytes.length);
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    /**
     * A message as a {@code Message}.
     */
    static ProtoWriter message(RawdataMessage message) {
        ProtoWriter writer = new ProtoWriter()
                .bytes(MESSAGE_ID, message.id() == null ? null : bytes(message.id()))
                .string(MESSAGE_ORDERING_GROUP, message.orderingGroup())
                .number(MESSAGE_SEQUENCE_NUMBER, message.sequenceNumber())
                .string(MESSAGE_POSITION, message.position());
        for (String key : message.keys()) {
            writer.message(MESSAGE_DATA, new ProtoWriter().string(ENTRY_KEY, key).bytes(ENTRY_VALUE, message.get(key)));
        }
        return writer;
    }

    /**
     * A message from a {@code Message}, built and checked as the API builds every message.
     */
    static RawdataMessage message(ProtoReader reader) {
        RawdataMessage.Builder builder = RawdataMessage.builder();
        while (reader.next()) {
            switch (reader.field()) {
                case MESSAGE_ID:
                    builder.id(id(reader.bytes()));
                    break;
                case MESSAGE_ORDERING_GROUP:
                    builder.orderingGroup(reader.string());
                    break;
                case MESSAGE_SEQUENCE_NUMBER:
                    builder.sequenceNumber(reader.number());
                    break;
                case MESSAGE_POSITION:
                    builder.position(reader.string());
                    break;
                case MESSAGE_DATA:
                    entry(reader.message(), builder);
                    break;
                default:
                    reader.skip();
            }
        }
        return builder.build();
    }

    private static void entry(ProtoReader reader, RawdataMessage.Builder builder) {
        String key = "";
        byte[] value = new byte[0];
        while (reader.next()) {
            if (reader.field() == ENTRY_KEY) {
                key = reader.string();
            } else if (reader.field() == ENTRY_VALUE) {
                value = reader.bytes();
            } else {
                reader.skip();
            }
        }
        builder.put(key, value);
    }

    /**
     * The messages of a {@code Messages}.
     */
    static List<RawdataMessage> readMessages(ProtoReader reader) {
        List<RawdataMessage> messages = new ArrayList<>();
        while (reader.next()) {
            if (reader.field() == MESSAGES) {
                messages.add(message(reader.message()));
            } else {
                reader.skip();
            }
        }
        return messages;
    }

    /**
     * A failure as an {@code Error}, keeping what the host needs to throw the same exception.
     */
    static ProtoWriter errorOf(Throwable failure) {
        Code code;
        String topic = null;
        byte[] id = null;
        if (failure instanceof RawdataWriterConflictException conflict) {
            code = Code.WRITER_CONFLICT;
            topic = conflict.topic();
        } else if (failure instanceof RawdataDuplicateIdException duplicate) {
            code = Code.DUPLICATE_ID;
            topic = duplicate.topic();
            id = bytes(duplicate.id());
        } else if (failure instanceof RawdataClosedException) {
            code = Code.CLOSED;
        } else if (failure instanceof RawdataNoSuchPositionException) {
            code = Code.NO_SUCH_POSITION;
        } else if (failure instanceof RawdataException) {
            code = Code.RAWDATA;
        } else if (failure instanceof NullPointerException) {
            code = Code.NULL_ARGUMENT;
        } else if (failure instanceof IllegalArgumentException || failure instanceof ProtocolException) {
            code = Code.INVALID_ARGUMENT;
        } else if (failure instanceof IllegalStateException) {
            code = Code.ILLEGAL_STATE;
        } else if (failure instanceof UnsupportedOperationException) {
            code = Code.UNSUPPORTED;
        } else if (failure instanceof NoSuchHandleException) {
            code = Code.NO_SUCH_HANDLE;
        } else {
            code = Code.INTERNAL;
        }
        String message = failure.getMessage() == null ? failure.getClass().getName() : failure.getMessage();
        return new ProtoWriter().number(ERROR_CODE, code.ordinal()).string(ERROR_MESSAGE, message)
                .string(ERROR_TOPIC, topic).bytes(ERROR_ID, id);
    }

    /**
     * The exception an {@code Error} stands for, of the type the bridge's client threw.
     */
    static RuntimeException exception(ProtoReader reader) {
        Code code = Code.INTERNAL;
        String message = "";
        String topic = "";
        UUID id = null;
        while (reader.next()) {
            switch (reader.field()) {
                case ERROR_CODE:
                    code = Code.of(reader.number());
                    break;
                case ERROR_MESSAGE:
                    message = reader.string();
                    break;
                case ERROR_TOPIC:
                    topic = reader.string();
                    break;
                case ERROR_ID:
                    id = id(reader.bytes());
                    break;
                default:
                    reader.skip();
            }
        }
        switch (code) {
            case WRITER_CONFLICT:
                return new RawdataWriterConflictException(topic);
            case DUPLICATE_ID:
                return new RawdataDuplicateIdException(topic, id);
            case CLOSED:
                return new RawdataClosedException(message);
            case NO_SUCH_POSITION:
                return new RawdataNoSuchPositionException(message);
            case RAWDATA:
                return new RawdataException(message);
            case NULL_ARGUMENT:
                return new NullPointerException(message);
            case INVALID_ARGUMENT:
                return new IllegalArgumentException(message);
            case ILLEGAL_STATE:
                return new IllegalStateException(message);
            case UNSUPPORTED:
                return new UnsupportedOperationException(message);
            case NO_SUCH_HANDLE:
                return new RawdataClosedException(message);
            default:
                return new RawdataException("The rawdata bridge failed: " + message);
        }
    }

    /**
     * A handle that is not open in the bridge (closed, or never opened).
     */
    static final class NoSuchHandleException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        NoSuchHandleException(long handle) {
            super("No producer, consumer or cursor " + handle + " is open in the bridge");
        }
    }
}

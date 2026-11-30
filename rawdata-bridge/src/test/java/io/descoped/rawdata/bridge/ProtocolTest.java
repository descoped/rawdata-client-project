package io.descoped.rawdata.bridge;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.WireFormat;
import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataDuplicateIdException;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataNoSuchPositionException;
import io.descoped.rawdata.api.RawdataWriterConflictException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bridge's own protobuf codec against Google's (protobuf-java, test scope only), the field numbers against
 * {@code rawdata_bridge.proto}, the framing, and the errors.
 */
class ProtocolTest {

    private static final long[] NUMBERS = {0, 1, 127, 128, 300, 16_383, 16_384, Integer.MAX_VALUE, Long.MAX_VALUE, -1,
            Long.MIN_VALUE, Integer.MIN_VALUE};

    /**
     * What the bridge writes, protobuf-java reads, field by field.
     */
    @Test
    void protobufReadsWhatTheBridgeWrites() throws IOException {
        ProtoWriter writer = new ProtoWriter();
        for (int i = 0; i < NUMBERS.length; i++) {
            writer.number(i + 1, NUMBERS[i]);
        }
        writer.bool(20, true).bool(21, false).string(22, "blåbær ✓").bytes(23, new byte[]{0, -1, 7}).string(24, "")
                .string(25, null).message(26, new ProtoWriter().string(1, "inner")).message(27, new ProtoWriter());
        CodedInputStream in = CodedInputStream.newInstance(writer.toByteArray());
        Map<Integer, Object> read = new HashMap<>();
        for (int tag; (tag = in.readTag()) != 0; ) {
            int field = WireFormat.getTagFieldNumber(tag);
            if (WireFormat.getTagWireType(tag) == WireFormat.WIRETYPE_VARINT) {
                read.put(field, in.readInt64());
            } else {
                read.put(field, in.readBytes().toByteArray());
            }
        }
        for (int i = 0; i < NUMBERS.length; i++) {
            assertEquals(NUMBERS[i] == 0 ? null : NUMBERS[i], read.get(i + 1), "a 0 is left out, as proto3 does");
        }
        assertEquals(1L, read.get(20));
        assertFalse(read.containsKey(21));
        assertEquals("blåbær ✓", new String((byte[]) read.get(22), StandardCharsets.UTF_8));
        assertArrayEquals(new byte[]{0, -1, 7}, (byte[]) read.get(23));
        assertArrayEquals(new byte[0], (byte[]) read.get(24), "an empty string keeps its presence");
        assertFalse(read.containsKey(25), "null is absent");
        CodedInputStream inner = CodedInputStream.newInstance((byte[]) read.get(26));
        assertEquals(1 << 3 | 2, inner.readTag());
        assertEquals("inner", inner.readString());
        assertArrayEquals(new byte[0], (byte[]) read.get(27), "an empty message is written");
    }

    /**
     * What protobuf-java writes, the bridge reads, and skips the wire types the protocol does not use.
     */
    @Test
    void theBridgeReadsWhatProtobufWrites() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        for (int i = 0; i < NUMBERS.length; i++) {
            out.writeInt64(i + 1, NUMBERS[i]);
        }
        out.writeFixed64(30, 42);
        out.writeFixed32(31, 7);
        out.writeString(32, "blåbær ✓");
        out.writeByteArray(33, new byte[]{9, 8});
        out.writeBool(34, true);
        out.flush();
        ProtoReader reader = new ProtoReader(bytes.toByteArray());
        Map<Integer, Object> read = new HashMap<>();
        while (reader.next()) {
            if (reader.field() == 30 || reader.field() == 31) {
                reader.skip();
            } else if (reader.field() == 34) {
                read.put(34, reader.bool());
            } else if (reader.field() == 32) {
                read.put(32, reader.string());
            } else {
                read.put(reader.field(), reader.raw());
            }
        }
        for (int i = 0; i < NUMBERS.length; i++) {
            assertEquals(NUMBERS[i], read.get(i + 1));
        }
        assertEquals("blåbær ✓", read.get(32));
        assertArrayEquals(new byte[]{9, 8}, (byte[]) read.get(33));
        assertEquals(true, read.get(34));
        ProtoReader fixed = new ProtoReader(bytes.toByteArray());
        while (fixed.next()) {
            if (fixed.field() == 30) {
                assertNull(fixed.raw(), "a fixed field is skipped");
            } else {
                fixed.skip();
            }
        }
    }

    /**
     * A string field must be valid UTF-8, as proto3 requires: bytes that are not (a surrogate encoded on its own, a
     * byte no UTF-8 has, a sequence cut short) are a protocol violation, answered INVALID_ARGUMENT, never decoded as
     * U+FFFD, a different string. A surrogate pair, a 4-byte sequence, is read as written.
     */
    @Test
    void aStringFieldThatIsNotUtf8IsAProtocolViolation() {
        for (byte[] invalid : new byte[][]{{(byte) 0xED, (byte) 0xA0, (byte) 0x80}, {'a', (byte) 0xFF}, {'a', (byte) 0xC3}}) {
            byte[] field = new byte[2 + invalid.length];
            field[0] = (byte) (1 << 3 | 2);
            field[1] = (byte) invalid.length;
            System.arraycopy(invalid, 0, field, 2, invalid.length);
            ProtoReader reader = new ProtoReader(field);
            reader.next();
            assertThrows(ProtocolException.class, reader::string, java.util.Arrays.toString(invalid));
        }
        String pair = "\u00fc\uD83D\uDE00";
        ProtoReader valid = new ProtoReader(new ProtoWriter().string(1, pair).toByteArray());
        valid.next();
        assertEquals(pair, valid.string());
    }

    /**
     * A malformed message fails with ProtocolException, never with an index error.
     */
    @Test
    void aMalformedMessageIsAProtocolViolation() {
        ProtoReader fieldZero = new ProtoReader(new byte[]{0x00});
        assertThrows(ProtocolException.class, fieldZero::next, "field 0");
        ProtoReader groups = new ProtoReader(new byte[]{(byte) (1 << 3 | 3)});
        groups.next();
        assertThrows(ProtocolException.class, groups::skip, "wire type 3 (a group)");
        ProtoReader pastEnd = new ProtoReader(new byte[]{(byte) (1 << 3 | 2), 5, 1});
        pastEnd.next();
        assertThrows(ProtocolException.class, pastEnd::bytes);
        ProtoReader wrongType = new ProtoReader(new byte[]{(byte) (1 << 3 | 2), 0});
        wrongType.next();
        assertThrows(ProtocolException.class, wrongType::number);
        byte[] tooLong = new byte[12];
        tooLong[0] = 1 << 3;
        java.util.Arrays.fill(tooLong, 1, 12, (byte) 0x80);
        ProtoReader varint = new ProtoReader(tooLong);
        varint.next();
        assertThrows(ProtocolException.class, varint::number);
        ProtoReader cut = new ProtoReader(new byte[]{1 << 3, (byte) 0x80});
        cut.next();
        assertThrows(ProtocolException.class, cut::number);
        ProtoReader fixedCut = new ProtoReader(new byte[]{(byte) (1 << 3 | 1), 1, 2});
        fixedCut.next();
        assertThrows(ProtocolException.class, fixedCut::skip);
        assertThrows(ProtocolException.class, () -> Protocol.id(new byte[15]));
    }

    /**
     * A message keeps every field, its keys in order, and an absent ordering group; an id is 16 bytes big endian.
     */
    @Test
    void aMessageRoundTrips() {
        UUID id = UUID.fromString("019a1b2c-3d4e-7f01-8a2b-3c4d5e6f7081");
        RawdataMessage message = RawdataMessage.builder().id(id).sequenceNumber(3_000_000_000L).position("pos-ø")
                .put("z", new byte[]{1}).put("a", new byte[0]).put("m", "mid".getBytes(StandardCharsets.UTF_8)).build();
        RawdataMessage read = Protocol.message(new ProtoReader(Protocol.message(message).toByteArray()));
        assertEquals(id, read.id());
        assertNull(read.orderingGroup());
        assertEquals(3_000_000_000L, read.sequenceNumber());
        assertEquals("pos-ø", read.position());
        assertEquals(List.of("z", "a", "m"), List.copyOf(read.keys()));
        assertArrayEquals(new byte[0], read.get("a"));
        assertArrayEquals(new byte[]{0x01, (byte) 0x9a, 0x1b, 0x2c}, java.util.Arrays.copyOf(Protocol.bytes(id), 4));
        RawdataMessage grouped = Protocol.message(new ProtoReader(new ProtoWriter().string(Protocol.MESSAGE_ORDERING_GROUP, "g")
                .string(Protocol.MESSAGE_POSITION, "p").number(99, 1)
                .message(Protocol.MESSAGE_DATA, new ProtoWriter().number(9, 1)).toByteArray()));
        assertEquals("g", grouped.orderingGroup());
        assertNull(grouped.id(), "no id: the provider gives one");
        assertArrayEquals(new byte[0], grouped.get(""), "an entry with no key or value, and an unknown field");
        assertEquals(List.of(), Protocol.readMessages(new ProtoReader(new ProtoWriter().number(9, 1).toByteArray())));
    }

    /**
     * Every exception a host can get crosses the bridge as the same type, with what it carries.
     */
    @Test
    void exceptionsKeepTheirType() {
        UUID id = UUID.randomUUID();
        assertEquals("t", roundTrip(new RawdataWriterConflictException("t"), RawdataWriterConflictException.class).topic());
        RawdataDuplicateIdException duplicate = roundTrip(new RawdataDuplicateIdException("t", id), RawdataDuplicateIdException.class);
        assertEquals(id, duplicate.id());
        assertEquals("t", duplicate.topic());
        assertEquals("closed", roundTrip(new RawdataClosedException("closed"), RawdataClosedException.class).getMessage());
        roundTrip(new RawdataNoSuchPositionException("p"), RawdataNoSuchPositionException.class);
        assertEquals("store", roundTrip(new RawdataException("store"), RawdataException.class).getMessage());
        roundTrip(new NullPointerException("n"), NullPointerException.class);
        roundTrip(new IllegalArgumentException("a"), IllegalArgumentException.class);
        roundTrip(new IllegalStateException("s"), IllegalStateException.class);
        roundTrip(new UnsupportedOperationException("u"), UnsupportedOperationException.class);
        roundTrip(new Protocol.NoSuchHandleException(7), RawdataClosedException.class);
        roundTrip(new ProtocolException("a 15-byte id"), IllegalArgumentException.class);
        RawdataException internal = roundTrip(new ArithmeticException(), RawdataException.class);
        assertTrue(internal.getMessage().contains(ArithmeticException.class.getName()), internal.getMessage());
        assertEquals(Protocol.Code.INTERNAL, Protocol.Code.of(99));
        assertEquals(Protocol.Code.INTERNAL, Protocol.Code.of(-1));
        assertInstanceOf(RawdataException.class, Protocol.exception(new ProtoReader(new ProtoWriter().number(9, 1).toByteArray())));
    }

    private static <T extends RuntimeException> T roundTrip(RuntimeException failure, Class<T> type) {
        return assertInstanceOf(type, Protocol.exception(new ProtoReader(Protocol.errorOf(failure).toByteArray())));
    }

    /**
     * Frames: delimited as protobuf's writeDelimitedTo; the end of the stream between frames, inside one, and a frame
     * too large.
     */
    @Test
    void framesAreDelimitedAsProtobufDelimitsThem() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] large = new byte[300];
        Frames.write(out, large);
        Frames.write(out, new byte[0]);
        CodedInputStream coded = CodedInputStream.newInstance(out.toByteArray());
        assertEquals(300, coded.readRawVarint32(), "the length as protobuf reads it");
        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertArrayEquals(large, Frames.read(in).orElseThrow());
        assertArrayEquals(new byte[0], Frames.read(in).orElseThrow());
        assertTrue(Frames.read(in).isEmpty(), "the end between frames");
        ByteArrayInputStream cutLength = new ByteArrayInputStream(new byte[]{(byte) 0x80});
        assertThrows(EOFException.class, () -> Frames.read(cutLength));
        ByteArrayInputStream cutFrame = new ByteArrayInputStream(new byte[]{5, 1, 2});
        assertThrows(EOFException.class, () -> Frames.read(cutFrame));
        ByteArrayOutputStream huge = new ByteArrayOutputStream();
        ProtoWriter.varint(huge, Frames.MAX_BYTES + 1L);
        ByteArrayInputStream tooLarge = new ByteArrayInputStream(huge.toByteArray());
        assertThrows(ProtocolException.class, () -> Frames.read(tooLarge));
        ByteArrayInputStream sixBytes = new ByteArrayInputStream(new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 1});
        assertThrows(ProtocolException.class, () -> Frames.read(sixBytes));
    }

    /**
     * Every field number of {@link Protocol} is the one rawdata_bridge.proto gives the field it names, so a host that
     * generates its code from the file speaks the same protocol.
     */
    @Test
    void theFieldNumbersAreTheProtoFiles() throws IOException, IllegalAccessException {
        String proto = Files.readString(Path.of("src/main/proto/rawdata_bridge.proto"));
        Map<String, Integer> declared = new HashMap<>();
        Pattern message = Pattern.compile("message (\\w+) \\{(.*?)\\n}", Pattern.DOTALL);
        Pattern field = Pattern.compile("(?m)^ +(?:optional |repeated )?(?:map<\\w+, \\w+>|[\\w.]+) (\\w+) = (\\d+);");
        for (Matcher m = message.matcher(proto); m.find(); ) {
            for (Matcher f = field.matcher(m.group(2)); f.find(); ) {
                declared.put(m.group(1) + "." + f.group(1), Integer.parseInt(f.group(2)));
            }
        }
        Map<String, String> names = Map.ofEntries(
                Map.entry("REQUEST_ID", "Request.id"), Map.entry("OPEN", "Request.open"), Map.entry("CLOSE", "Request.close"),
                Map.entry("OPEN_PRODUCER", "Request.open_producer"), Map.entry("PUBLISH", "Request.publish"),
                Map.entry("OPEN_CURSOR", "Request.open_cursor"), Map.entry("OPEN_CONSUMER", "Request.open_consumer"),
                Map.entry("RECEIVE", "Request.receive"), Map.entry("SEEK", "Request.seek"),
                Map.entry("CLOSE_HANDLE", "Request.close_handle"), Map.entry("LAST_MESSAGE", "Request.last_message"),
                Map.entry("FLUSH", "Request.flush"), Map.entry("METADATA_KEYS", "Request.metadata_keys"),
                Map.entry("METADATA_GET", "Request.metadata_get"), Map.entry("METADATA_PUT", "Request.metadata_put"),
                Map.entry("METADATA_REMOVE", "Request.metadata_remove"), Map.entry("CONFIGURATION", "Open.configuration"),
                Map.entry("TOPIC", "OpenProducer.topic"), Map.entry("HANDLE", "Publish.handle"),
                Map.entry("PUBLISH_MESSAGES", "Publish.messages"), Map.entry("CURSOR_ID", "OpenCursor.id"),
                Map.entry("CURSOR_POSITION", "OpenCursor.position"), Map.entry("CURSOR_INCLUSIVE", "OpenCursor.inclusive"),
                Map.entry("CURSOR_APPROX_TIMESTAMP", "OpenCursor.approx_timestamp"),
                Map.entry("CURSOR_TOLERANCE_SECONDS", "OpenCursor.tolerance_seconds"),
                Map.entry("CURSOR_TOLERANCE_NANOS", "OpenCursor.tolerance_nanos"),
                Map.entry("CONSUMER_CURSOR", "OpenConsumer.cursor"), Map.entry("RECEIVE_MAX_MESSAGES", "Receive.max_messages"),
                Map.entry("RECEIVE_TIMEOUT_MILLIS", "Receive.timeout_millis"), Map.entry("RECEIVE_ACK", "Receive.ack"),
                Map.entry("OPEN_PROTOCOL_VERSION", "Open.protocol_version"), Map.entry("OPENED", "Response.opened"),
                Map.entry("OPENED_PROTOCOL_VERSION", "Opened.protocol_version"),
                Map.entry("OPENED_BRIDGE_VERSION", "Opened.bridge_version"), Map.entry("OPENED_PROVIDERS", "Opened.providers"),
                Map.entry("MESSAGES_BATCH", "Messages.batch"), Map.entry("SEEK_TIMESTAMP", "Seek.timestamp"),
                Map.entry("METADATA_KEY", "MetadataPut.key"), Map.entry("METADATA_VALUE", "MetadataPut.value"),
                Map.entry("MESSAGE_ID", "Message.id"), Map.entry("MESSAGE_ORDERING_GROUP", "Message.ordering_group"),
                Map.entry("MESSAGE_SEQUENCE_NUMBER", "Message.sequence_number"), Map.entry("MESSAGE_POSITION", "Message.position"),
                Map.entry("MESSAGE_DATA", "Message.data"), Map.entry("ENTRY_KEY", "Entry.key"), Map.entry("ENTRY_VALUE", "Entry.value"),
                Map.entry("RESPONSE_ID", "Response.id"), Map.entry("OK", "Response.ok"), Map.entry("HANDLE_RESULT", "Response.handle"),
                Map.entry("MESSAGES_RESULT", "Response.messages"), Map.entry("KEYS_RESULT", "Response.keys"),
                Map.entry("VALUE_RESULT", "Response.value"), Map.entry("ERROR", "Response.error"),
                Map.entry("MESSAGES", "Messages.messages"), Map.entry("KEYS", "Keys.keys"), Map.entry("VALUE", "Value.value"),
                Map.entry("ERROR_CODE", "Error.code"), Map.entry("ERROR_MESSAGE", "Error.message"),
                Map.entry("ERROR_TOPIC", "Error.topic"), Map.entry("ERROR_ID", "Error.id"));
        int checked = 0;
        for (Field constant : Protocol.class.getDeclaredFields()) {
            if (Modifier.isStatic(constant.getModifiers()) && constant.getType() == int.class && !constant.getName().startsWith("MAP_")) {
                String name = names.get(constant.getName());
                assertNotNull(name, "a name in the .proto for " + constant.getName());
                assertEquals(declared.get(name), constant.getInt(null), constant.getName() + " is " + name);
                checked++;
            }
        }
        assertEquals(names.size(), checked);
        for (Protocol.Code code : Protocol.Code.values()) {
            assertTrue(proto.contains(code.name() + " = " + code.ordinal() + ";"), code + " is numbered as in the .proto");
        }
        for (String topicFirst : List.of("OpenConsumer", "LastMessage", "Flush", "MetadataKeys", "MetadataGet", "MetadataRemove")) {
            assertEquals(Protocol.TOPIC, declared.get(topicFirst + ".topic"), topicFirst);
        }
        for (String handleFirst : List.of("Receive", "Seek", "CloseHandle")) {
            assertEquals(Protocol.HANDLE, declared.get(handleFirst + ".handle"), handleFirst);
        }
        assertEquals(Protocol.METADATA_KEY, declared.get("MetadataGet.key"));
        assertEquals(Protocol.METADATA_KEY, declared.get("MetadataRemove.key"));
    }
}

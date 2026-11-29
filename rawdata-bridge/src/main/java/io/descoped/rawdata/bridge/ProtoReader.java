package io.descoped.rawdata.bridge;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Reads one protobuf message in the wire format, field by field. Fields of wire types the protocol does not use
 * (fixed 64 and 32 bits) and fields a reader does not know are skipped, so a newer peer may add fields. A malformed
 * message fails with {@link ProtocolException}. Not thread-safe.
 */
final class ProtoReader {

    private final byte[] buffer;
    private int position;
    private final int end;
    private int field;
    private int wireType;

    ProtoReader(byte[] buffer) {
        this(buffer, 0, buffer.length);
    }

    private ProtoReader(byte[] buffer, int offset, int end) {
        this.buffer = buffer;
        this.position = offset;
        this.end = end;
    }

    /**
     * Moves to the next field.
     *
     * @return false at the end of the message
     */
    boolean next() {
        if (position >= end) {
            return false;
        }
        long tag = varint();
        field = (int) (tag >>> 3);
        wireType = (int) (tag & 7);
        if (field < 1) {
            throw new ProtocolException("A field number must be 1 or more: " + field);
        }
        return true;
    }

    /**
     * The current field's number.
     */
    int field() {
        return field;
    }

    /**
     * The current field as a number (a varint).
     */
    long number() {
        expect(0);
        return varint();
    }

    /**
     * The current field as a {@code bool}.
     */
    boolean bool() {
        return number() != 0;
    }

    /**
     * The current field as a string in UTF-8.
     */
    String string() {
        return new String(bytes(), StandardCharsets.UTF_8);
    }

    /**
     * The current field as bytes.
     */
    byte[] bytes() {
        int length = length();
        byte[] value = Arrays.copyOfRange(buffer, position, position + length);
        position += length;
        return value;
    }

    /**
     * The current field as a message, read by the returned reader.
     */
    ProtoReader message() {
        int length = length();
        ProtoReader message = new ProtoReader(buffer, position, position + length);
        position += length;
        return message;
    }

    /**
     * The current field's value: a {@code Long} for a varint, {@code byte[]} for a length-delimited field; a field of
     * another wire type is skipped and gives null.
     */
    Object raw() {
        if (wireType == 0) {
            return varint();
        }
        if (wireType == 2) {
            return bytes();
        }
        skip();
        return null;
    }

    /**
     * A reader of the rest of this message from where this one is, which leaves this one where it is.
     */
    ProtoReader copy() {
        return new ProtoReader(buffer, position, end);
    }

    /**
     * Skips the current field.
     */
    void skip() {
        switch (wireType) {
            case 0:
                varint();
                break;
            case 1:
                advance(8);
                break;
            case 2:
                advance(length());
                break;
            case 5:
                advance(4);
                break;
            default:
                throw new ProtocolException("Field " + field + " has the unsupported wire type " + wireType);
        }
    }

    private int length() {
        expect(2);
        long length = varint();
        if (length < 0 || length > end - position) {
            throw new ProtocolException("Field " + field + " has a length past the end of its message: " + length);
        }
        return (int) length;
    }

    private void advance(int bytes) {
        if (bytes > end - position) {
            throw new ProtocolException("Field " + field + " ends past the end of its message");
        }
        position += bytes;
    }

    private void expect(int type) {
        if (wireType != type) {
            throw new ProtocolException("Field " + field + " has wire type " + wireType + ", not " + type);
        }
    }

    private long varint() {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (position >= end) {
                throw new ProtocolException("A varint ends past the end of its message");
            }
            byte b = buffer[position++];
            value |= (long) (b & 0x7F) << shift;
            if (b >= 0) {
                return value;
            }
        }
        throw new ProtocolException("A varint is longer than ten bytes");
    }
}

package io.descoped.rawdata.bridge;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Writes one protobuf message in the wire format: varints (wire type 0) and length-delimited fields (wire type 2),
 * which is all the bridge protocol uses. Numbers equal to 0 and false are left out, as proto3 leaves out a default; a
 * string or bytes field is written whenever it is not null, so that an {@code optional} field keeps its presence. Not
 * thread-safe.
 */
final class ProtoWriter {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    /**
     * A varint field ({@code uint64}, {@code uint32}, {@code int64}, an enum), left out if 0. A negative
     * {@code int64} takes ten bytes, as in protobuf.
     */
    ProtoWriter number(int field, long value) {
        if (value != 0) {
            tag(field, 0);
            varint(out, value);
        }
        return this;
    }

    /**
     * A {@code bool} field, left out if false.
     */
    ProtoWriter bool(int field, boolean value) {
        return number(field, value ? 1 : 0);
    }

    /**
     * A {@code string} field in UTF-8, left out if null.
     */
    ProtoWriter string(int field, String value) {
        return value == null ? this : bytes(field, value.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * A {@code bytes} field, left out if null.
     */
    ProtoWriter bytes(int field, byte[] value) {
        if (value != null) {
            tag(field, 2);
            varint(out, value.length);
            out.writeBytes(value);
        }
        return this;
    }

    /**
     * A message field, written even if empty (a {@code oneof} case such as {@code Ok} is told by its presence).
     */
    ProtoWriter message(int field, ProtoWriter message) {
        tag(field, 2);
        varint(out, message.out.size());
        out.writeBytes(message.out.toByteArray());
        return this;
    }

    /**
     * The message's bytes.
     */
    byte[] toByteArray() {
        return out.toByteArray();
    }

    private void tag(int field, int wireType) {
        varint(out, ((long) field << 3) | wireType);
    }

    /**
     * Writes a varint: seven bits a byte, low bits first.
     */
    static void varint(ByteArrayOutputStream out, long value) {
        long rest = value;
        while ((rest & ~0x7FL) != 0) {
            out.write((int) ((rest & 0x7F) | 0x80));
            rest >>>= 7;
        }
        out.write((int) rest);
    }
}

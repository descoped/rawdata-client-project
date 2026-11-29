package io.descoped.rawdata.bridge;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Optional;

/**
 * Length-delimited frames on a stream: a varint byte count, then the message, as protobuf's delimited form.
 */
final class Frames {

    /**
     * The largest frame: a publish of the API's largest size (512 MiB) and its envelope.
     */
    static final int MAX_BYTES = 513 * 1024 * 1024;

    private Frames() {
    }

    /**
     * Reads the next frame.
     *
     * @param in the stream
     * @return the message's bytes, or empty if the stream ended between frames
     * @throws IOException       if the stream fails
     * @throws EOFException      if it ends inside a frame
     * @throws ProtocolException if the length is malformed or larger than {@link #MAX_BYTES}
     */
    static Optional<byte[]> read(InputStream in) throws IOException {
        long length = 0;
        for (int shift = 0; ; shift += 7) {
            int b = in.read();
            if (b < 0) {
                if (shift == 0) {
                    return Optional.empty();
                }
                throw new EOFException("The stream ended inside a frame's length");
            }
            if (shift > 28) {
                throw new ProtocolException("A frame's length is longer than five bytes");
            }
            length |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
        }
        if (length > MAX_BYTES) {
            throw new ProtocolException("A frame of " + length + " bytes is larger than " + MAX_BYTES);
        }
        byte[] frame = in.readNBytes((int) length);
        if (frame.length < length) {
            throw new EOFException("The stream ended inside a frame of " + length + " bytes");
        }
        return Optional.of(frame);
    }

    /**
     * Writes a frame; the caller flushes.
     *
     * @param out     the stream
     * @param message the message's bytes
     * @throws IOException if the stream fails
     */
    static void write(OutputStream out, byte[] message) throws IOException {
        ByteArrayOutputStream length = new ByteArrayOutputStream(5);
        ProtoWriter.varint(length, message.length);
        length.writeTo(out);
        out.write(message);
    }
}

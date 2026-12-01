package io.descoped.rawdata.provider.avro;

import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataWriterConflictException;

import org.jspecify.annotations.Nullable;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Recovers a topic's buffer folder when its writer starts, under the folder's lock and the topic's publish lock: the
 * windows a crash left are uploaded right after the topic's end (a sealed one unchanged, an open one cut back to its
 * complete blocks), removed if the store already has them, or set aside as {@code .invalid}. A window that holds
 * messages is never deleted unread: a sealed one that cannot be read whole, or an open one whose header cannot be read
 * though it is longer than a header, is damaged, and is set aside with every window after it. Runs once, before the
 * writer takes publishes, and uses nothing of the open window. Its uploads go through the client's circuit breaker
 * and upload limiter, as the writer's do.
 */
final class AvroRecovery {

    private static final System.Logger LOG = System.getLogger(AvroRecovery.class.getName());

    private final AvroRawdataClient client;
    private final AvroStore store;
    private final String topic;
    private final Path folder;
    private final int syncInterval;
    private AvroRawdataClient.Tail tail; // the topic's end, as far as recovery has come

    AvroRecovery(AvroRawdataClient client, String topic, Path folder, int syncInterval) {
        this.client = client;
        this.store = client.store();
        this.topic = topic;
        this.folder = folder;
        this.syncInterval = syncInterval;
        this.tail = client.tail(topic); // created and run at once by the writer: the topic's end before recovery
    }

    /**
     * Uploads or sets aside what a crash left in the folder.
     *
     * @return the topic's end after it: where the writer starts
     * @throws IOException                     if the disk or the store fails
     * @throws RawdataWriterConflictException if a leftover does not follow the topic's end
     */
    AvroRawdataClient.Tail recover() throws IOException {
        try (Stream<Path> files = Files.list(folder)) {
            for (Path file : files.filter(file -> file.getFileName().toString().endsWith(AvroTopicWriter.RESEAL_SUFFIX)).toList()) {
                Files.delete(file); // a reseal cut short: the window it was made from is still there
            }
        }
        List<Path> leftovers;
        try (Stream<Path> files = Files.list(folder)) {
            leftovers = files.filter(file -> {
                String name = file.getFileName().toString();
                return name.endsWith(AvroTopicWriter.OPEN_SUFFIX) || name.endsWith(AvroTopicWriter.SEALED_SUFFIX);
            }).sorted().toList(); // the name starts with the segment number in 19 digits
        }
        Outcome stopped = Outcome.RECOVERED;
        for (Path file : leftovers) {
            if (stopped != Outcome.RECOVERED) {
                AvroTopicWriter.invalidate(file); // it cannot follow a window set aside
            } else {
                stopped = recover(file);
            }
        }
        if (stopped == Outcome.CONFLICT) {
            throw new RawdataWriterConflictException(topic);
        }
        if (stopped == Outcome.DAMAGED) {
            throw new IOException("A window that a crash left cannot be read: it and the windows after it are set aside as *"
                    + AvroTopicWriter.INVALID_SUFFIX + " in " + folder);
        }
        return tail;
    }

    private enum Outcome {
        /** Uploaded, found in the store already, or removed as empty. */
        RECOVERED,
        /** It does not follow the topic's end: another process wrote the topic. Set aside. */
        CONFLICT,
        /** It cannot be read, though it may hold messages. Set aside. */
        DAMAGED
    }

    /**
     * Uploads, removes or sets aside one leftover window.
     */
    private Outcome recover(Path file) throws IOException {
        boolean sealed = file.getFileName().toString().endsWith(AvroTopicWriter.SEALED_SUFFIX);
        AvroSegments.@Nullable Leftover leftover = AvroSegments.readLeftover(file);
        if (damaged(file, sealed, leftover)) {
            LOG.log(System.Logger.Level.ERROR, "The window " + file + AvroTopicWriter.OF_TOPIC + topic + " that a crash left cannot be "
                    + "read; it is set aside as " + file.getFileName() + AvroTopicWriter.INVALID_SUFFIX);
            AvroTopicWriter.invalidate(file);
            return Outcome.DAMAGED;
        }
        if (leftover == null || leftover.messages().isEmpty()) {
            Files.delete(file); // nothing was appended, or nothing of it reached the disk
            return Outcome.RECOVERED;
        }
        boolean unchanged = sealed && leftover.complete();
        byte[] content = unchanged
                ? Files.readAllBytes(file)
                : AvroSegments.encode(leftover.messages(), leftover.segment(), leftover.previousId(), syncInterval);
        boolean follows = leftover.segment() == tail.segment() + 1 && leftover.previousId().equals(tail.lastId());
        if (follows && !unchanged) {
            // Kept as the sealed window before it is uploaded: after a crash between the upload and the file's removal,
            // the next start finds these bytes in the store and only removes the file. A window that does not follow
            // keeps its own bytes; one whose segment turns out taken is kept as resealed.
            file = reseal(file, leftover.segment(), content);
            sealed = true;
        }
        if (leftover.segment() <= tail.segment()) {
            if (sealed && storedAlready(leftover.segment(), content)) {
                Files.delete(file); // uploaded before the crash; only its removal was lost
                return Outcome.RECOVERED;
            }
        } else if (follows && upload(leftover.segment(), content)) {
            recovered(file, leftover);
            return Outcome.RECOVERED;
        }
        LOG.log(System.Logger.Level.ERROR, "The window " + file + AvroTopicWriter.OF_TOPIC + topic + " that a crash left does not "
                + "follow the topic's end (another process wrote the topic); it is kept as " + file.getFileName() + AvroTopicWriter.INVALID_SUFFIX);
        AvroTopicWriter.invalidate(file);
        return Outcome.CONFLICT;
    }

    /**
     * Whether a leftover window is damaged rather than cut short by a crash. A sealed window was forced to disk whole
     * before it was sealed, and an open one's header before its first publish: either cut short there is damage, and
     * may hold publishes that returned.
     *
     * @param leftover what was read of it, or null if its header could not be read
     */
    private static boolean damaged(Path file, boolean sealed, AvroSegments.@Nullable Leftover leftover)
            throws IOException {
        if (leftover == null) {
            return sealed || longerThanAHeader(file);
        }
        return sealed && !leftover.complete();
    }

    /**
     * Whether an open window whose header cannot be read is longer than its header: then it was written past a header
     * forced to disk, and its header is damaged. A window cut short in its header held nothing.
     */
    private static boolean longerThanAHeader(Path file) throws IOException {
        String name = file.getFileName().toString();
        long segment;
        try {
            segment = Long.parseLong(name.substring(0, name.indexOf('.')));
        } catch (NumberFormatException | IndexOutOfBoundsException e) {
            return true; // not a name this writer gives: kept, never deleted
        }
        return Files.size(file) > AvroSegments.windowHeaderBytes(segment);
    }

    /**
     * Uploads a leftover window as any window is uploaded: if the client's circuit breaker lets it, as one of the
     * client's uploads at once ({@link AvroUploadLimiter}), telling the breaker how it went. While the breaker is
     * open, or another upload is its half-open trial, the writer does not start; the window stays in the folder for
     * the topic's next producer. An interrupt flag of the caller's thread does not end the wait for a place.
     *
     * @return false if the segment was taken
     */
    private boolean upload(long segment, byte[] content) throws IOException {
        AvroCircuitBreaker breaker = client.breaker();
        if (!breaker.tryStart()) {
            throw new IOException("the store is unavailable: the circuit breaker is open after uploads failed, or trying one"
                    + " upload. The window of segment " + segment + " stays in " + folder + " and is uploaded when the topic's"
                    + " next producer starts");
        }
        boolean reported = false;
        try {
            boolean created = client.limiter().createUninterruptibly(store, topic, segment, content);
            breaker.succeeded(); // the store answered, also for a segment another writer took
            reported = true;
            return created;
        } catch (IOException e) {
            if (!(e instanceof InterruptedIOException)) {
                breaker.failed(e); // the store's retries are spent
                reported = true;
            }
            throw e;
        } finally {
            if (!reported) {
                breaker.abandoned(); // no outcome: another upload may be the trial
            }
        }
    }

    /**
     * Whether the store holds the segment with these bytes, compared in ranges as a consumer reads it, never read
     * whole: a window may be as large as 1 GiB, and its own bytes are in memory already.
     */
    private boolean storedAlready(long segment, byte[] content) throws IOException {
        Optional<AvroStore.Segment> opened = store.open(topic, segment);
        if (opened.isEmpty() || opened.get().size() != content.length) {
            return false;
        }
        for (int offset = 0; offset < content.length; offset += AvroSegmentReader.STREAM_RANGE) {
            int length = Math.min(AvroSegmentReader.STREAM_RANGE, content.length - offset);
            if (!Arrays.equals(opened.get().read(offset, length), 0, length, content, offset, offset + length)) {
                return false;
            }
        }
        return true;
    }

    /**
     * A leftover window is uploaded as the topic's next segment: its file is removed and the tail moves to it.
     */
    private void recovered(Path file, AvroSegments.Leftover leftover) throws IOException {
        LOG.log(System.Logger.Level.INFO, "Uploaded segment " + leftover.segment() + AvroTopicWriter.OF_TOPIC + topic
                + " that a crash left in " + file + " (" + leftover.messages().size() + " messages"
                + (leftover.complete() ? "" : ", a torn last block left out") + ")");
        Files.delete(file);
        UUID lastId = leftover.previousId();
        for (RawdataMessage message : leftover.messages()) {
            lastId = AvroSegments.greatest(lastId, message.id());
        }
        tail = new AvroRawdataClient.Tail(leftover.segment(), lastId);
        client.uploaded(topic, tail);
    }

    /**
     * Replaces a leftover window with the given bytes, sealed, forced to disk. Each step is an atomic rename, so the
     * folder holds the old window or the new, never both and never a part.
     */
    private Path reseal(Path file, long segment, byte[] content) throws IOException {
        Path temporary = folder.resolve(AvroTopicWriter.name(segment) + AvroTopicWriter.RESEAL_SUFFIX);
        try (FileOutputStream out = new FileOutputStream(temporary.toFile())) {
            out.write(content);
            out.getFD().sync();
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE); // replaces the window
        Path sealed = folder.resolve(AvroTopicWriter.name(segment) + AvroTopicWriter.SEALED_SUFFIX);
        if (!sealed.equals(file)) {
            Files.move(file, sealed, StandardCopyOption.ATOMIC_MOVE);
        }
        return sealed;
    }
}

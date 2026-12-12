package io.descoped.rawdata.provider.avro;

import io.descoped.rawdata.api.RawdataDuplicateIdException;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataWriterConflictException;
import io.descoped.rawdata.api.spi.RawdataDuplicates;
import org.apache.avro.file.DataFileWriter;
import org.apache.avro.generic.GenericRecord;

import org.jspecify.annotations.Nullable;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * The writer of one topic in one client: the upload window. Publishes append to the open window, a file in the
 * topic's folder under {@code local-temp-folder}. The window closes when it is {@code avro-file.max.seconds} old (a
 * timer closes it, so a quiet producer still uploads) or larger than {@code avro-file.max.bytes}, or when a producer
 * of the topic closes. A closed window is forced to disk and sealed (renamed {@code <segment>.sealed.avro}), then
 * uploaded in the background as the topic's next segment while publishes go on in a new window. Uploads of a topic run
 * one at a time, in segment order; a publish waits while {@code avro-file.max.pending-uploads} sealed windows wait.
 * <p>
 * <b>Whole calls.</b> An Avro block ends only between publish calls, and is then written to the file, so a crash
 * leaves whole calls in the file, never part of one. Every call ends its block, so a call that returned survives a
 * crash of the process. The file is forced to disk every {@code avro-file.sync.interval} bytes, so a crash of the
 * machine loses the calls written since: about that much, more after a larger call. A write that fails in the
 * middle of a call leaves the window as a crash would: its complete blocks in the file, for recovery.
 * <p>
 * <b>One writer.</b> The writer starts from the topic's end. A segment number that is taken when a window opens or
 * uploads means another process wrote the topic: the writer fails with {@link RawdataWriterConflictException}, its
 * windows are set aside ({@code .invalid}, never deleted) and every later publish fails.
 * <p>
 * <b>Unique ids.</b> A given id at or below the topic's greatest id is looked up before the call is written: in the
 * open window and the windows waiting for upload, and in the uploaded segments ({@link AvroTakenIds}). The windows
 * keep their ids until uploaded, with a digest only for a message given with its id; a generated id has none, as no
 * one can repeat it before it is seen. The same message again is left out; a different one is refused.
 * <p>
 * <b>Failures.</b> An upload that fails after the store's retries is counted by the client's {@link AvroCircuitBreaker}
 * and tried again later; the window stays sealed on disk, and while the breaker is open, or the topic's own uploads
 * failed {@code avro-file.upload.circuit-breaker.failures} times in a row, a publish over
 * {@code avro-file.max.pending-uploads} fails fast. A topic held back by its own failures no longer counts toward the
 * client's breaker and tries again once per {@code avro-file.upload.circuit-breaker.open-seconds}, so it never holds
 * back the topics whose uploads work. A disk failure, an {@code Error} or another process writing the
 * topic fails the writer: every later publish, flush and close throws, and the windows stay on disk. The client's
 * next producer of the topic replaces a writer that failed for any reason but another process writing the topic
 * ({@link #replaceable}): the failed writer is closed, and the new one recovers its windows as at a start.
 * <p>
 * <b>Recovery</b> ({@link AvroRecovery}). When the writer starts (when the client's first producer of the topic is
 * created), it takes a lock file in the topic's folder (one process per folder) and looks for windows a crash left
 * behind. A sealed window is
 * uploaded unchanged, or, if the store already has it with the same bytes, removed. An open window is cut back to its
 * complete blocks and uploaded. A leftover is uploaded only where it belongs: right after the topic's end, after the id
 * it was written after. Otherwise it is set aside as {@code .invalid}, as 2.x left its temporary files, and the writer
 * fails fast with {@link RawdataWriterConflictException}; the next writer starts from the topic's end.
 */
final class AvroTopicWriter {

    private static final System.Logger LOG = System.getLogger(AvroTopicWriter.class.getName());
    static final String OPEN_SUFFIX = ".window.avro";
    static final String SEALED_SUFFIX = ".sealed.avro";
    static final String INVALID_SUFFIX = ".invalid";
    static final String RESEAL_SUFFIX = ".reseal.tmp";
    private static final String LOCK_FILE = ".lock";
    static final String OF_TOPIC = " of topic ";
    private static final String CLOSING = "Closing the upload window" + OF_TOPIC;
    /** Waiting for every upload, as close does, not only for the windows sealed until a flush. */
    private static final long ALL = Long.MAX_VALUE;
    private static final String FAILED = " failed";
    /**
     * The digest kept for a generated id: none. A generated id is seen by no one before its segment is uploaded, so
     * a message given that id meanwhile is another message; it compares unequal to every digest.
     */
    private static final byte[] NOT_SEEN = new byte[0];

    private final AvroRawdataClient client;
    private final AvroStore store;
    private final String topic;
    private final AvroUploadWindow settings;
    private final Path folder;
    private final FileChannel lockChannel;
    private final FileLock folderLock;
    private final ReentrantLock appendLock; // the topic's publish lock in the client

    // guarded by appendLock
    private AvroRawdataClient.@Nullable Tail tail; // the last segment this writer created or sealed
    private @Nullable Window current;
    private final AvroTakenIds takenIds;

    // guarded by this
    private final Deque<Sealed> pending = new ArrayDeque<>();
    private long uploadedThrough = -1; // the last segment uploaded
    private boolean uploading;
    private int failedInARow; // guarded by this: this topic's uploads that failed in a row, after the store's retries
    private @Nullable RuntimeException failure;
    private boolean failureReported;
    private boolean released; // the folder lock
    private boolean keptWindow; // guarded by appendLock: a closed writer kept its open window, with messages, on disk

    private static final class Window {
        final Path file;
        final long segment;
        final FileOutputStream out;
        final DataFileWriter<GenericRecord> writer;
        final long openedNanos = System.nanoTime();
        UUID lastId;
        int count;
        long blockBytes;
        @Nullable UUID firstId;
        long headerBytes; // where the first block starts
        long blockStart; // where the block being filled starts
        long previousBlockStart; // where the block before it starts
        long forcedThrough; // how much of the file is forced to disk
        boolean torn; // a write failed in the middle of a call: only the written blocks may be kept
        @Nullable ScheduledFuture<?> timer;
        final Map<UUID, byte[]> digests = new HashMap<>(); // the window's ids, for the unique-id check (see NOT_SEEN)

        Window(Path file, long segment, UUID previousId, FileOutputStream out, DataFileWriter<GenericRecord> writer) {
            this.file = file;
            this.segment = segment;
            this.lastId = previousId;
            this.out = out;
            this.writer = writer;
        }
    }

    private record Sealed(Path file, long segment, UUID lastId, Map<UUID, byte[]> digests) {
    }

    private AvroTopicWriter(AvroRawdataClient client, String topic, AvroUploadWindow settings, Path folder,
                            FileChannel lockChannel, FileLock folderLock) {
        this.client = client;
        this.store = client.store();
        this.topic = topic;
        this.settings = settings;
        this.folder = folder;
        this.lockChannel = lockChannel;
        this.folderLock = folderLock;
        this.appendLock = client.publishLock(topic);
        this.takenIds = new AvroTakenIds(client, topic);
    }

    /**
     * Starts the writer of a topic: takes the folder's lock and recovers what a crash left. Called with the topic's
     * publish lock held.
     */
    static AvroTopicWriter start(AvroRawdataClient client, String topic, AvroUploadWindow settings) {
        Path folder = settings.localTempFolder().resolve(AvroTopicFolders.folderName(topic));
        FileChannel channel;
        try {
            Files.createDirectories(folder);
            channel = FileChannel.open(folder.resolve(LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw storeFailure("Opening the buffer folder " + folder + OF_TOPIC + topic, e);
        }
        AvroTopicWriter writer;
        try {
            writer = new AvroTopicWriter(client, topic, settings, folder, channel, lock(channel, folder, topic));
        } catch (RuntimeException e) {
            closeQuietly(channel);
            throw e;
        }
        try {
            writer.recovered(new AvroRecovery(client, topic, folder, settings.syncInterval()).recover());
            return writer;
        } catch (IOException e) {
            writer.release();
            throw storeFailure("Recovering the buffer" + OF_TOPIC + topic + " in " + folder, e);
        } catch (RuntimeException e) {
            writer.release();
            throw e;
        }
    }

    private static FileLock lock(FileChannel channel, Path folder, String topic) {
        @Nullable FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            lock = null; // another client in this JVM
        } catch (IOException e) {
            throw storeFailure("Locking the buffer folder " + folder, e);
        }
        if (lock == null) {
            throw new RawdataException("The buffer folder " + folder + OF_TOPIC + "'" + topic
                    + "' is in use by another client: only one process may write a topic");
        }
        return lock;
    }

    // ---- publishing

    /**
     * Appends a call's messages to the open window, opening one if there is none. The call ends its block and writes
     * it to the file before it returns, so a block holds one call and a call that returned survives a crash of the
     * process.
     *
     * @param withIds gives the messages without an id an id after the given greatest id
     * @param given   the digests of the messages given with an id, by identity, computed before the lock
     */
    void publish(Function<UUID, List<RawdataMessage>> withIds, Map<RawdataMessage, byte[]> given) {
        appendLock.lock();
        @Nullable Window writing = null; // the window while the call is written to it
        try {
            throwIfFailed();
            throwIfUnavailable();
            if (current != null && ageSeconds(current) >= settings.maxSeconds()) {
                sealOrFail(true);
            }
            if (current == null) {
                openWindow();
            }
            Window window = current;
            List<RawdataMessage> stored = notTaken(withIds.apply(window.lastId), given, window);
            writing = window;
            append(window, stored);
            for (RawdataMessage message : stored) {
                UUID id = Objects.requireNonNull(message.id(), "id"); // withIds gave every message one
                window.firstId = window.firstId == null ? id : AvroSegments.lowest(window.firstId, id);
                window.lastId = AvroSegments.greatest(window.lastId, id);
                window.digests.put(id, given.getOrDefault(message, NOT_SEEN));
            }
            window.count += stored.size();
            if (window.blockBytes > 0) {
                endBlock(window); // a call that returns is written to the file
            }
            writing = null;
            if (window.blockStart >= settings.maxBytes()) {
                sealOrFail(true);
            }
        } catch (IOException e) {
            tear(writing);
            throw fail(storeFailure("Writing the upload window" + OF_TOPIC + topic, e));
        } catch (RuntimeException e) {
            if (writing == null) {
                throw e; // nothing of the call is written: a refused id, a failed writer
            }
            tear(writing);
            throw fail(e);
        } catch (Error e) { // NOSONAR: an Error fails the writer, so no one waits for it, and is rethrown
            // Also before anything of the call is written (an out of memory while ids are given, say): unlike a
            // refused id, an Error leaves the writer in no known state.
            if (writing != null) {
                tear(writing);
            }
            throw failed(e);
        } finally {
            appendLock.unlock();
        }
    }

    /**
     * Leaves out the messages already in the topic: an id is unique within a topic, so the same message again is not
     * written twice, also within the call, and a different message under a taken id is refused, writing nothing. Only
     * an id at or below the topic's greatest id can be taken; it is looked up in the open window, the windows waiting
     * for upload and the uploaded segments.
     *
     * @throws RawdataDuplicateIdException if a message differs from the one under its id
     */
    private List<RawdataMessage> notTaken(List<RawdataMessage> messages, Map<RawdataMessage, byte[]> given, Window window) {
        Map<UUID, RawdataMessage> fresh = RawdataDuplicates.distinct(topic, messages);
        Iterator<RawdataMessage> each = fresh.values().iterator();
        while (each.hasNext()) {
            RawdataMessage message = each.next();
            UUID id = Objects.requireNonNull(message.id(), "id"); // withIds gave every message one
            if (RawdataIds.ORDER.compare(id, window.lastId) > 0) {
                continue; // after the topic's greatest id: not taken
            }
            Optional<byte[]> taken = takenDigest(id, window);
            if (taken.isPresent()) {
                if (!Arrays.equals(taken.get(), given.get(message))) { // only a given id can be at or below the greatest
                    throw new RawdataDuplicateIdException(topic, id);
                }
                each.remove(); // written before
            }
        }
        return fresh.size() == messages.size() ? messages : new ArrayList<>(fresh.values());
    }

    /**
     * The digest of the message under an id in the topic, if it is taken. A window is in {@code pending} until its
     * segment is uploaded, so a window that uploads meanwhile is found in one or the other. A generated id in a
     * waiting window may already be seen if its segment was uploaded just now: then the segment's digest counts.
     */
    private Optional<byte[]> takenDigest(UUID id, Window window) {
        byte @Nullable [] digest = window.digests.get(id);
        if (digest != null) {
            return Optional.of(digest); // the open window is never seen
        }
        List<Sealed> waiting;
        long uploaded;
        synchronized (this) {
            waiting = new ArrayList<>(pending);
            uploaded = uploadedThrough;
        }
        for (Sealed sealed : waiting) {
            digest = sealed.digests().get(id);
            if (digest == NOT_SEEN) {
                return Optional.of(takenIds.findIn(sealed.segment(), id).orElse(NOT_SEEN));
            }
            if (digest != null) {
                return Optional.of(digest);
            }
        }
        return takenIds.find(id, uploaded);
    }

    private static void append(Window window, List<RawdataMessage> stored) throws IOException {
        for (RawdataMessage message : stored) {
            window.writer.append(AvroSegments.toRecord(message));
            window.blockBytes += AvroSegments.estimatedSize(message);
        }
    }

    /**
     * Marks a window that a call failed to write: part of the call may be in Avro's block buffer or the file. Nothing
     * more is written to it, and only its blocks written before are kept.
     */
    private static void tear(@Nullable Window window) {
        if (window != null) {
            window.torn = true;
        }
    }

    /**
     * Closes the open window and waits until every window sealed until now is uploaded; windows sealed afterwards, by
     * producers still publishing, are not waited for.
     *
     * @throws RawdataException if an upload failed, or another process writes the topic
     */
    void flush() {
        flush(Long.MAX_VALUE);
    }

    /**
     * Closes the open window and waits, at most the given time, until every window sealed until now is uploaded.
     * Uploads go on after a timeout.
     *
     * @param timeoutNanos the longest to wait, {@code Long.MAX_VALUE} for no limit
     * @throws RawdataException if an upload failed, another process writes the topic, or the time ran out
     */
    void flush(long timeoutNanos) {
        flush(timeoutNanos, false);
    }

    /**
     * @param all true to wait until no upload is left, as close does, false for the windows sealed until now only:
     *            other producers of the topic may go on publishing, and their windows are not waited for
     */
    private void flush(long timeoutNanos, boolean all) {
        long end = System.nanoTime() + Math.min(timeoutNanos, Long.MAX_VALUE / 2);
        boolean locked = Boolean.TRUE.equals(AvroCallerStore.call(() -> lockWithin(end)));
        if (!locked) {
            // a publish holds the lock, waiting for room in the upload queue
            throw new RawdataException("Waiting for the publish lock" + OF_TOPIC + topic + " timed out ("
                    + AvroUploadWindow.CLOSE_TIMEOUT_SECONDS + " = " + settings.closeTimeoutSeconds()
                    + " s): a publish holds it while it waits for room among the uploads; the windows not uploaded stay in "
                    + folder);
        }
        long through; // the windows sealed until now: later ones, of producers still publishing, are not waited for
        try {
            throwIfFailed();
            if (current != null) {
                sealOrFail(false);
            }
            through = all ? ALL : sealedThrough();
        } catch (IOException e) {
            throw fail(storeFailure(CLOSING + topic, e));
        } finally {
            appendLock.unlock();
        }
        boolean uploaded = Boolean.TRUE.equals(AvroCallerStore.call(() -> awaitUploads(through, end)));
        throwIfFailed();
        if (!uploaded) {
            throw timedOut();
        }
    }

    /**
     * The last segment sealed, or -1. Called with the publish lock held.
     */
    private long sealedThrough() {
        return tail == null ? -1 : tail.segment();
    }

    /**
     * Whether an upload is still to wait for: any, for {@link #ALL}, else one of a segment up to the given one.
     * Called holding this writer's monitor.
     */
    private boolean waitsFor(long through) {
        return through == ALL ? uploading || !pending.isEmpty() : uploadedThrough < through;
    }

    /**
     * Takes the publish lock unless the time runs out first, as when a publish holds it and waits for room.
     */
    private boolean lockWithin(long end) {
        try {
            return appendLock.tryLock(end - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RawdataException("Interrupted while waiting to flush" + OF_TOPIC + topic);
        }
    }

    private RawdataException timedOut() {
        return new RawdataException("Waiting for the uploads" + OF_TOPIC + topic + " timed out ("
                + AvroUploadWindow.CLOSE_TIMEOUT_SECONDS + " = " + settings.closeTimeoutSeconds()
                + " s); the windows not uploaded stay in " + folder);
    }

    /**
     * @return false if the time ran out first
     */
    private synchronized boolean awaitUploads(long through, long end) {
        while (waitsFor(through) && failure == null) {
            boolean open = client.breaker().state() == AvroCircuitBreaker.State.OPEN;
            if (open || failedInARow >= settings.breakerFailures()) {
                throw new RawdataException("The store is unavailable: " + heldBack(open, failedInARow) + "; "
                        + pending.size() + " windows wait in " + folder + " and are uploaded once uploads succeed");
            }
            long left = end - System.nanoTime();
            if (left <= 0) {
                return false;
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, Math.min(left, AvroCircuitBreaker.TRIAL_POLL_NANOS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RawdataException("Interrupted while waiting for the upload" + OF_TOPIC + topic);
            }
        }
        return true;
    }

    /**
     * Uploads what is buffered, waits at most the given time, and releases the folder. The writer cannot be used
     * afterwards; when the time runs out, it stops uploading.
     *
     * @param timeoutNanos the longest to wait for the uploads
     * @throws RawdataException if an upload failed or the time ran out; the windows not uploaded stay on disk
     */
    void close(long timeoutNanos) {
        boolean reportedBefore;
        synchronized (this) {
            reportedBefore = failureReported;
        }
        try {
            flush(timeoutNanos, true);
        } catch (RawdataException e) {
            if (failureOrNull() == null) {
                fail(e); // timed out or interrupted: no further upload starts; the windows stay for the next writer
            }
            // A failure is thrown at close if it was never reported, or if data is left that was not uploaded.
            if (!reportedBefore || hasPending() || leavesData()) {
                throw e;
            }
        } finally {
            appendLock.lock();
            try {
                if (current != null) {
                    abandonOpenWindow(failureOrNull() instanceof RawdataWriterConflictException);
                }
            } finally {
                appendLock.unlock();
                release();
            }
        }
    }

    /**
     * Whether a new writer may take this one's place: it failed, and not because another process writes the topic,
     * which stays failed for the life of the client.
     */
    synchronized boolean replaceable() {
        return failure != null && !(failure instanceof RawdataWriterConflictException);
    }

    /**
     * Closes a failed writer that a new one replaces, without throwing its failure again: its windows stay on disk
     * for the new writer, and its folder is released. An upload still running finds the writer failed and leaves its
     * window to the new writer's recovery. Called with the publish lock held.
     *
     * @param timeoutNanos the longest to wait for the publish lock
     */
    void closeFailed(long timeoutNanos) {
        String closing;
        try {
            close(timeoutNanos);
            closing = "";
        } catch (RawdataException e) { // its own failure: reported to its producers, and logged when it failed
            closing = " (closing it: " + e.getMessage() + ")";
        }
        LOG.log(closing.isEmpty() ? System.Logger.Level.INFO : System.Logger.Level.WARNING, "The failed writer" + OF_TOPIC
                + topic + " is closed" + closing + "; a new writer starts and uploads the windows left in " + folder);
    }

    private synchronized boolean hasPending() {
        return !pending.isEmpty();
    }

    /**
     * Whether messages of the open window, or of one a close before kept, are on disk, not uploaded.
     */
    private boolean leavesData() {
        appendLock.lock();
        try {
            return keptWindow || current != null && current.count > 0;
        } finally {
            appendLock.unlock();
        }
    }

    private void openWindow() throws IOException {
        long segment = tail.segment() + 1;
        if (store.exists(topic, segment)) {
            throw fail(new RawdataWriterConflictException(topic)); // another process created it
        }
        Path file = folder.resolve(name(segment) + OPEN_SUFFIX);
        FileOutputStream out = new FileOutputStream(file.toFile());
        DataFileWriter<GenericRecord> writer = AvroSegments.writer(segment, tail.lastId());
        try {
            writer.setFlushOnEveryBlock(true);
            AvroSegments.create(writer, out, settings.syncInterval()); // Avro never ends a block by itself; endBlock does
            out.getFD().sync(); // the header, so a crash right after leaves a readable window
        } catch (IOException | RuntimeException e) {
            out.close();
            Files.deleteIfExists(file);
            throw e;
        }
        Window window = new Window(file, segment, tail.lastId(), out, writer);
        window.blockStart = writer.sync(); // the end of the header
        window.headerBytes = window.blockStart;
        window.forcedThrough = window.blockStart;
        current = window;
        // The timer hands the close to the executor: a topic whose uploads are slow never holds up another's timer.
        window.timer = client.scheduler().schedule(() -> client.executor().execute(() -> closeIfStill(window)),
                settings.maxSeconds(), TimeUnit.SECONDS);
    }

    /**
     * The timer: closes the window when its time is up, if it is still the open one.
     */
    private void closeIfStill(Window window) {
        appendLock.lock();
        try {
            if (current == window && failureOrNull() == null && !window.torn) {
                sealOrFail(true);
            }
        } catch (IOException e) {
            fail(storeFailure(CLOSING + topic, e));
        } catch (RuntimeException e) {
            // sealOrFail failed the writer and logged it
        } finally {
            appendLock.unlock();
        }
    }

    /**
     * Writes the block being filled to the file, so the calls in it survive a crash of the process, and forces the file
     * to disk once {@code syncInterval} bytes are written since it was last forced, so a crash of the machine loses the
     * calls written since: about that much, more after a larger call. Never through the file's channel: an
     * interrupted caller would close it.
     */
    private void endBlock(Window window) throws IOException {
        window.previousBlockStart = window.blockStart;
        window.blockStart = window.writer.sync(); // the file's length: every block is written whole
        window.blockBytes = 0;
        if (window.blockStart - window.forcedThrough >= settings.syncInterval()) {
            window.out.getFD().sync();
            window.forcedThrough = window.blockStart;
        }
    }

    /**
     * Writes the last block, closes the file and fills in its summary in the header, forcing it to disk: the window
     * as it is uploaded.
     */
    private static void finish(Window window) throws IOException {
        long lastBlock = window.blockBytes > 0 ? window.blockStart : window.previousBlockStart;
        window.writer.close(); // writes the block being filled
        if (window.count > 0) {
            AvroSegments.fillSummary(window.file,
                    new AvroSegments.Summary(window.firstId, window.lastId, window.count, lastBlock), window.headerBytes);
        }
    }

    /**
     * Seals the open window, failing the writer if that fails in any way: the window is no longer the open one, and
     * the next must not open in its place.
     */
    private void sealOrFail(boolean waitForRoom) throws IOException {
        try {
            seal(waitForRoom);
        } catch (RuntimeException e) {
            throw fail(e);
        } catch (Error e) { // NOSONAR: an Error fails the writer, so no one waits for it, and is rethrown
            throw failed(e);
        }
    }

    /**
     * Closes the open window: forces it to disk, seals it and queues it for upload; an empty one is removed.
     * Called with the publish lock held.
     *
     * @param waitForRoom true to wait while too many windows wait for upload, which holds publishes back; a flush
     *                    queues at once, and then waits for the uploads within its own time
     */
    private void seal(boolean waitForRoom) throws IOException {
        Window window = current;
        current = null;
        if (window.timer != null) {
            window.timer.cancel(false);
        }
        finish(window);
        if (window.count == 0) {
            Files.deleteIfExists(window.file);
            return;
        }
        Path sealed = folder.resolve(name(window.segment) + SEALED_SUFFIX);
        Files.move(window.file, sealed, StandardCopyOption.ATOMIC_MOVE);
        tail = new AvroRawdataClient.Tail(window.segment, window.lastId);
        Sealed next = new Sealed(sealed, window.segment, window.lastId, window.digests);
        AvroCallerStore.call(() -> {
            enqueue(next, waitForRoom);
            return null;
        });
    }

    private synchronized void enqueue(Sealed sealed, boolean waitForRoom) {
        // While uploads fail the window is queued at once: it is on disk, and publishes fail fast instead. Once the
        // client closes it is queued at once too, so that close is not held up behind a publish waiting for room.
        while (waitForRoom && pending.size() >= settings.maxPendingUploads() && failure == null
                && !client.breaker().isOpen() && failedInARow < settings.breakerFailures() && !client.isClosed()) {
            try {
                TimeUnit.NANOSECONDS.timedWait(this, AvroCircuitBreaker.TRIAL_POLL_NANOS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break; // queued anyway: the window is sealed on disk and must not be lost
            }
        }
        if (failure instanceof RawdataWriterConflictException) {
            invalidate(sealed.file()); // sealed after another writer was found: set aside like the rest
            return;
        }
        pending.addLast(sealed); // kept even when the writer failed, so it stays on disk for recovery
        if (failure == null && !uploading) {
            uploading = true;
            client.executor().execute(this::drain);
        }
    }

    /**
     * Uploads the sealed windows one at a time, in order, until none is left, the circuit breaker holds them back, or
     * one fails.
     */
    private void drain() {
        @Nullable Sealed next;
        while ((next = nextToUpload()) != null && uploadOne(next)) {
            // the next window
        }
    }

    private synchronized @Nullable Sealed nextToUpload() {
        if (pending.isEmpty() || failure != null) {
            uploading = false;
            notifyAll();
            return null;
        }
        return pending.peekFirst();
    }

    /**
     * Uploads one window, if the circuit breaker lets it.
     *
     * @return true to go on with the next window
     */
    private boolean uploadOne(Sealed next) {
        AvroCircuitBreaker breaker = client.breaker();
        if (!breaker.tryStart()) {
            drainLater(breaker.retryInNanos()); // the breaker is open: the windows wait on disk, in order
            return false;
        }
        byte[] content;
        try {
            content = Files.readAllBytes(next.file());
        } catch (IOException e) { // the local disk, not the store: it fails the writer
            breaker.abandoned();
            fail(storeFailure("Reading the window of segment " + next.segment() + OF_TOPIC + topic, e));
            return false;
        } catch (Error e) { // NOSONAR: the task's entry point; the waiters are woken and the Error rethrown
            breaker.abandoned();
            throw failed(e);
        }
        Created created = create(next, content, breaker);
        return created != Created.LATER && uploaded(next, created == Created.YES);
    }

    /** What a create came to: the segment created, taken by another writer, or failed and tried again later. */
    private enum Created { YES, TAKEN, LATER }

    /**
     * Creates the segment, and tells the breaker how it went.
     *
     * @return what it came to
     */
    private Created create(Sealed next, byte[] content, AvroCircuitBreaker breaker) {
        try {
            boolean created = upload(next, content);
            breaker.succeeded(); // the store answered, also for a segment another writer took
            synchronized (this) {
                failedInARow = 0;
            }
            return created ? Created.YES : Created.TAKEN;
        } catch (InterruptedIOException e) {
            breaker.abandoned();
            fail(storeFailure("Uploading segment " + next.segment() + OF_TOPIC + topic, e));
        } catch (IOException e) {
            // the store's retries are spent: the window is uploaded again later
            int failures;
            synchronized (this) {
                failures = failedInARow + 1;
            }
            boolean heldBack = failures > settings.breakerFailures();
            if (heldBack) {
                // the topic is held back by its own failures: they say nothing more about the store, so they do not
                // move the client's breaker, which would hold back topics whose uploads work; it tries again after
                // the breaker's pause
                breaker.abandoned();
            } else {
                breaker.failed(e);
            }
            synchronized (this) {
                failedInARow = failures; // only this drain changes it, one upload at a time
                notifyAll(); // a flush or close waiting for the uploads sees the failures, and the breaker as they left it
            }
            LOG.log(System.Logger.Level.WARNING, "Uploading segment " + next.segment() + OF_TOPIC + topic + FAILED
                    + " (" + failures + " in a row); it stays in " + folder + " and is tried again: " + e);
            drainLater(heldBack ? TimeUnit.SECONDS.toNanos(settings.breakerOpenSeconds()) : breaker.retryInNanos());
        } catch (RuntimeException e) {
            breaker.abandoned();
            fail(e);
        } catch (Error e) { // NOSONAR: the task's entry point; the waiters are woken and the Error rethrown
            breaker.abandoned();
            throw failed(e);
        }
        return Created.LATER;
    }

    /**
     * Finishes an upload the store answered: removes the window, or fails the writer if the segment was taken.
     *
     * @return true to go on with the next window
     */
    private boolean uploaded(Sealed next, boolean created) {
        try {
            if (!created) {
                fail(new RawdataWriterConflictException(topic));
                return false;
            }
            // under the monitor: a close that times out fails the writer under it, before it releases the folder
            synchronized (this) {
                if (failure != null) {
                    // The upload outlived a close that timed out, and the folder may have a new writer: leave the
                    // file to its recovery, which finds the segment stored with the same bytes and removes it.
                    return false;
                }
                Files.delete(next.file());
                pending.pollFirst();
                uploadedThrough = next.segment();
                notifyAll();
            }
        } catch (IOException e) {
            fail(storeFailure("Removing the uploaded window of segment " + next.segment() + OF_TOPIC + topic, e));
            return false;
        } catch (RuntimeException e) {
            fail(e);
            return false;
        } catch (Error e) { // NOSONAR: the task's entry point; the waiters are woken and the Error rethrown
            throw failed(e);
        }
        client.uploaded(topic, new AvroRawdataClient.Tail(next.segment(), next.lastId()));
        return true;
    }

    /**
     * Runs the drain again after a delay, while the circuit breaker holds uploads back. {@code uploading} stays true,
     * so no other drain starts meanwhile and the topic's uploads stay one at a time, in order.
     */
    private void drainLater(long delayNanos) {
        try {
            client.scheduler().schedule(() -> client.executor().execute(this::drain), delayNanos, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) { // the client is closing: the windows stay on disk for the next writer
            synchronized (this) {
                uploading = false;
                notifyAll();
            }
        }
    }

    private String heldBack(boolean open, int failures) {
        return open ? "uploads" + OF_TOPIC + topic + " are held back by the circuit breaker"
                : failures + " uploads" + OF_TOPIC + topic + " failed in a row";
    }

    /**
     * Fails a publish fast while the circuit breaker is open and the topic's waiting windows are as many as may wait:
     * nothing is written, and the windows already waiting stay on disk.
     */
    private void throwIfUnavailable() {
        boolean open = client.breaker().isOpen();
        int waiting;
        int failures;
        synchronized (this) {
            waiting = pending.size();
            failures = failedInARow;
        }
        if ((open || failures >= settings.breakerFailures()) && waiting >= settings.maxPendingUploads()) {
            throw new RawdataException("The store is unavailable: " + heldBack(open, failures) + ", and " + waiting
                    + " windows wait in " + folder + " (" + AvroUploadWindow.MAX_PENDING_UPLOADS + " = "
                    + settings.maxPendingUploads() + "); nothing of this publish is written. Publish again once uploads"
                    + " succeed");
        }
    }

    /**
     * Creates a sealed window's segment, as one of the client's uploads at once ({@link AvroUploadLimiter}).
     *
     * @return false if the segment was taken
     */
    private boolean upload(Sealed sealed, byte[] content) throws IOException {
        return client.limiter().create(store, topic, sealed.segment(), content);
    }

    /**
     * Fails the writer: every later call throws. On a conflict the windows not uploaded are set aside, before anyone
     * waiting is woken, so a flush or close that returns sees them set aside.
     */
    private RuntimeException fail(RuntimeException cause) {
        boolean first;
        synchronized (this) {
            first = failure == null;
            if (first) {
                failure = cause;
                if (cause instanceof RawdataWriterConflictException) {
                    for (Sealed sealed : pending) {
                        invalidate(sealed.file());
                    }
                    pending.clear();
                }
            }
            uploading = false;
            notifyAll();
        }
        if (!first) {
            return cause; // logged when the writer failed
        }
        if (cause instanceof RawdataWriterConflictException) {
            LOG.log(System.Logger.Level.ERROR, "Another process writes topic " + topic
                    + "; this client stops writing it. Windows not uploaded are kept as *" + INVALID_SUFFIX + " in " + folder);
        } else {
            LOG.log(System.Logger.Level.ERROR, "The writer" + OF_TOPIC + topic + FAILED + "; windows not uploaded stay in "
                    + folder + " and are uploaded when a writer of the topic starts again", cause);
        }
        return cause;
    }

    /**
     * Fails the writer with an {@link Error} (out of memory, for example), so that no one waits for it, and returns
     * the error for the caller to rethrow.
     */
    private Error failed(Error error) {
        fail(new RawdataException(String.valueOf(error), error)); // reported as "The writer of topic … failed: <error>"
        return error;
    }

    /**
     * A store or disk failure, with its cause, also while the client closes.
     */
    private static RawdataException storeFailure(String what, IOException e) {
        return new RawdataException(what + FAILED + ": " + e.getMessage(), e);
    }

    private synchronized @Nullable RuntimeException failureOrNull() {
        return failure;
    }

    private void throwIfFailed() {
        @Nullable RuntimeException cause;
        synchronized (this) {
            cause = failure;
            if (cause != null) {
                failureReported = true;
            }
        }
        if (cause instanceof RawdataWriterConflictException) {
            throw new RawdataWriterConflictException(topic);
        }
        if (cause != null) {
            throw new RawdataException("The writer" + OF_TOPIC + topic + FAILED + ": " + cause.getMessage(), cause);
        }
    }

    /**
     * Closes the open window of a failed writer. On a conflict it is set aside. A window torn by a failed write is
     * left as a crash leaves it, its written blocks on disk, for recovery to cut back. Otherwise it is forced to disk
     * and sealed, for the next writer to upload.
     */
    private void abandonOpenWindow(boolean conflict) {
        Window window = current;
        current = null;
        if (window.timer != null) {
            window.timer.cancel(false);
        }
        keptWindow |= window.count > 0;
        try {
            if (window.torn) {
                window.out.close(); // drops Avro's unwritten block: only whole calls stay on disk
            } else {
                finish(window);
            }
            if (window.count == 0 && !window.torn) {
                Files.deleteIfExists(window.file);
            } else if (conflict) {
                invalidate(window.file);
            } else if (!window.torn) {
                Files.move(window.file, folder.resolve(name(window.segment) + SEALED_SUFFIX), StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Closing the window file " + window.file + FAILED, e);
        }
    }

    /**
     * Releases the folder, once: a writer started while the client closes may be closed by two threads.
     */
    private synchronized void release() {
        if (released) {
            return;
        }
        released = true;
        try {
            if (folderLock.isValid()) {
                folderLock.release();
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Releasing the lock of " + folder + FAILED, e);
        }
        closeQuietly(lockChannel);
    }

    /**
     * The writer starts after the topic's end, as recovery left it.
     */
    private void recovered(AvroRawdataClient.Tail end) {
        tail = end;
        synchronized (this) {
            uploadedThrough = end.segment();
        }
    }

    /**
     * Sets a window aside, never to be uploaded or deleted.
     */
    static void invalidate(Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + INVALID_SUFFIX), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Setting aside " + file + FAILED, e);
        }
    }

    // ---- helpers

    private static long ageSeconds(Window window) {
        return TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - window.openedNanos);
    }

    static String name(long segment) {
        return String.format("%019d", segment);
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException e) {
            // nothing more to do
        }
    }

    @Override
    public String toString() {
        return "AvroTopicWriter{topic=" + topic + ", folder=" + folder + '}';
    }
}

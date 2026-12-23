package io.descoped.rawdata.memory;

import io.descoped.rawdata.api.RawdataDuplicateIdException;
import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.spi.RawdataDuplicates;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * One topic: messages by id and the metadata entries. The messages are guarded by the lock; consumers wait on the
 * condition, which producers and closing signal.
 */
final class MemoryRawdataTopic {

    final String name;
    final Map<String, byte[]> metadata = new ConcurrentHashMap<>(); // own copies
    private final NavigableMap<UUID, RawdataMessage> messages = new TreeMap<>(RawdataIds.ORDER);
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition published = lock.newCondition();

    MemoryRawdataTopic(String name) {
        this.name = name;
    }

    /**
     * Writes messages under one lock, so a batch is atomic and generated ids follow the topic's greatest id. A given id
     * is kept as it is, in any order. An id is unique: the same message again is not written twice, and a different
     * message under a taken id is refused, writing nothing.
     */
    void publish(RawdataMessage[] batch) {
        lock.lock();
        try {
            UUID greatest = messages.isEmpty() ? RawdataIds.beginningOfTime() : messages.lastKey();
            RawdataMessage[] stored = new RawdataMessage[batch.length];
            for (int i = 0; i < batch.length; i++) {
                RawdataMessage message = batch[i];
                UUID id = message.id();
                if (id == null) {
                    id = RawdataIds.next(greatest);
                    stored[i] = message.copy().id(id).build();
                } else {
                    stored[i] = message;
                }
                if (RawdataIds.ORDER.compare(id, greatest) > 0) {
                    greatest = id;
                }
            }
            Map<UUID, RawdataMessage> fresh = new LinkedHashMap<>();
            for (Map.Entry<UUID, RawdataMessage> entry : RawdataDuplicates.distinct(name, Arrays.asList(stored)).entrySet()) {
                UUID id = entry.getKey();
                RawdataMessage message = entry.getValue();
                RawdataMessage taken = messages.get(id);
                if (taken == null) {
                    fresh.put(id, message);
                } else if (!RawdataDuplicates.same(taken, message)) {
                    throw new RawdataDuplicateIdException(name, id);
                }
            }
            messages.putAll(fresh);
            published.signalAll();
        } finally {
            lock.unlock();
        }
    }

    RawdataMessage lastMessage() {
        lock.lock();
        try {
            return messages.isEmpty() ? null : messages.lastEntry().getValue();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the first message after the cursor, waiting up to the timeout. Returns null on timeout or when the
     * closed check says so (the caller then throws).
     */
    RawdataMessage next(MemoryCursor cursor, long timeoutNanos, BooleanSupplier closed) throws InterruptedException {
        return next(() -> cursor, timeoutNanos, closed);
    }

    /**
     * As {@link #next(MemoryCursor, long, BooleanSupplier)}, after the cursor as it is each time the wait wakes: a
     * consumer that seeks wakes it, and it looks after the new position.
     */
    RawdataMessage next(Supplier<MemoryCursor> position, long timeoutNanos, BooleanSupplier closed) throws InterruptedException {
        long remaining = timeoutNanos;
        lock.lockInterruptibly();
        try {
            for (; ; ) {
                if (closed.getAsBoolean()) {
                    return null;
                }
                MemoryCursor cursor = position.get();
                Map.Entry<UUID, RawdataMessage> entry = cursor.inclusive
                        ? messages.ceilingEntry(cursor.startKey)
                        : messages.higherEntry(cursor.startKey);
                if (entry != null) {
                    return entry.getValue();
                }
                if (remaining <= 0) {
                    return null;
                }
                remaining = published.awaitNanos(remaining);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Wakes every waiting consumer, so a closed one can notice.
     */
    void wakeUp() {
        lock.lock();
        try {
            published.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * The id of the first message with the position in {@code [lowerBound, upperBound)}, or null.
     */
    UUID idOf(String position, UUID lowerBound, UUID upperBound) {
        lock.lock();
        try {
            for (Map.Entry<UUID, RawdataMessage> entry : messages.subMap(lowerBound, true, upperBound, false).entrySet()) {
                if (position.equals(entry.getValue().position())) {
                    return entry.getKey();
                }
            }
            return null;
        } finally {
            lock.unlock();
        }
    }
}

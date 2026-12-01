package io.descoped.rawdata.api;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The message the builder creates. Immutable: it holds its own copies of the content and hands out copies.
 */
final class RawdataDefaultMessage implements RawdataMessage {

    private final @Nullable UUID id;
    private final @Nullable String orderingGroup;
    private final long sequenceNumber;
    private final String position;
    private final Map<String, byte[]> data; // own copies, never handed out

    private RawdataDefaultMessage(Builder builder) {
        if (builder.position == null) {
            throw new IllegalArgumentException("position cannot be null");
        }
        this.id = builder.id;
        this.orderingGroup = builder.orderingGroup;
        this.sequenceNumber = builder.sequenceNumber;
        this.position = requireStorable(builder.position, "The position");
        requireStorable(builder.orderingGroup, "The ordering group");
        Map<String, byte[]> copy = new LinkedHashMap<>();
        builder.data.forEach((key, value) -> copy.put(key, value.clone()));
        this.data = Collections.unmodifiableMap(copy);
    }

    /**
     * Refuses what a store cannot keep as it is, so that every provider takes the same strings: the NUL character,
     * which a PostgreSQL text column cannot hold, and an unpaired surrogate, which has no UTF-8 form and which every
     * store but memory would write as {@code ?}, making two different strings one.
     */
    static @Nullable String requireStorable(@Nullable String value, String what) {
        if (value == null) {
            return null;
        }
        int i = 0;
        while (i < value.length()) {
            int codePoint = value.codePointAt(i); // a surrogate pair is one code point; an unpaired surrogate is itself
            if (codePoint == 0) {
                throw new IllegalArgumentException(what + " must not contain the NUL character (U+0000)");
            }
            if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) {
                throw new IllegalArgumentException(String.format("%s must not contain an unpaired surrogate (U+%04X at index %d),"
                        + " which has no UTF-8 form", what, codePoint, i));
            }
            i += Character.charCount(codePoint);
        }
        return value;
    }

    @Override
    public RawdataMessage.Builder copy() {
        return new Builder(this);
    }

    @Override
    public @Nullable UUID id() {
        return id;
    }

    @Override
    public @Nullable String orderingGroup() {
        return orderingGroup;
    }

    @Override
    public long sequenceNumber() {
        return sequenceNumber;
    }

    @Override
    public String position() {
        return position;
    }

    @Override
    public Set<String> keys() {
        return data.keySet();
    }

    @Override
    public byte @Nullable [] get(String key) {
        byte @Nullable [] value = data.get(key);
        return value == null ? null : value.clone();
    }

    @Override
    public int length(String key) {
        byte @Nullable [] value = data.get(key);
        return value == null ? -1 : value.length;
    }

    @Override
    public boolean equals(@Nullable Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof RawdataDefaultMessage)) {
            return false;
        }
        RawdataDefaultMessage that = (RawdataDefaultMessage) o;
        if (sequenceNumber != that.sequenceNumber
                || !Objects.equals(id, that.id)
                || !Objects.equals(orderingGroup, that.orderingGroup)
                || !position.equals(that.position)
                || !data.keySet().equals(that.data.keySet())) {
            return false;
        }
        for (Map.Entry<String, byte[]> entry : data.entrySet()) {
            if (!Arrays.equals(entry.getValue(), that.data.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        int content = 0; // a sum, so the order of the keys does not count, as in equals
        for (Map.Entry<String, byte[]> entry : data.entrySet()) {
            content += entry.getKey().hashCode() ^ Arrays.hashCode(entry.getValue());
        }
        return 31 * Objects.hash(id, orderingGroup, sequenceNumber, position) + content;
    }

    @Override
    public String toString() {
        return "RawdataMessage{id=" + id
                + ", orderingGroup='" + orderingGroup + '\''
                + ", sequenceNumber=" + sequenceNumber
                + ", position='" + position + '\''
                + ", keys=" + data.keySet()
                + '}';
    }

    static final class Builder implements RawdataMessage.Builder {
        private @Nullable String orderingGroup;
        private @Nullable UUID id;
        private long sequenceNumber;
        private @Nullable String position;
        private final Map<String, byte[]> data = new LinkedHashMap<>(); // own copies

        Builder() {
        }

        private Builder(RawdataDefaultMessage source) {
            orderingGroup = source.orderingGroup;
            id = source.id;
            sequenceNumber = source.sequenceNumber;
            position = source.position;
            data.putAll(source.data); // the message's arrays are never changed, so sharing them here is safe
        }

        @Override
        public RawdataMessage.Builder id(@Nullable UUID id) {
            this.id = id == null ? null : RawdataIds.requireValid(id);
            return this;
        }

        @Override
        public @Nullable UUID id() {
            return id;
        }

        @Override
        public RawdataMessage.Builder orderingGroup(@Nullable String orderingGroup) {
            this.orderingGroup = orderingGroup;
            return this;
        }

        @Override
        public @Nullable String orderingGroup() {
            return orderingGroup;
        }

        @Override
        public RawdataMessage.Builder sequenceNumber(long sequenceNumber) {
            if (sequenceNumber < 0) {
                throw new IllegalArgumentException("sequenceNumber must be 0 or greater: " + sequenceNumber);
            }
            this.sequenceNumber = sequenceNumber;
            return this;
        }

        @Override
        public long sequenceNumber() {
            return sequenceNumber;
        }

        @Override
        public RawdataMessage.Builder position(String position) {
            this.position = position;
            return this;
        }

        @Override
        public @Nullable String position() {
            return position;
        }

        @Override
        public RawdataMessage.Builder put(String key, byte[] payload) {
            requireStorable(Objects.requireNonNull(key, "key"), "A content key");
            Objects.requireNonNull(payload, "payload");
            data.put(key, payload.clone());
            return this;
        }

        @Override
        public Map<String, byte[]> data() {
            Map<String, byte[]> copy = new LinkedHashMap<>();
            data.forEach((key, value) -> copy.put(key, value.clone()));
            return copy;
        }

        @Override
        public Set<String> keys() {
            return Collections.unmodifiableSet(new LinkedHashSet<>(data.keySet()));
        }

        @Override
        public byte @Nullable [] get(String key) {
            byte @Nullable [] value = data.get(key);
            return value == null ? null : value.clone();
        }

        @Override
        public RawdataMessage build() {
            return new RawdataDefaultMessage(this);
        }
    }
}

/**
 * The Avro engine that the filesystem, gcs and s3 providers share: {@link io.descoped.rawdata.provider.avro.AvroRawdataClient}
 * on an {@link io.descoped.rawdata.provider.avro.AvroStore}.
 * <p>
 * Nothing in it is null unless it is marked {@code @Nullable} (JSpecify), so Kotlin sees which values may be null.
 */
@NullMarked
package io.descoped.rawdata.provider.avro;

import org.jspecify.annotations.NullMarked;

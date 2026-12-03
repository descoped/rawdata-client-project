/**
 * The contract tests every rawdata provider must pass: extend
 * {@link io.descoped.rawdata.tck.RawdataClientContractTest} in the provider's tests and give it the provider's
 * configuration. A provider built on the Avro engine extends
 * {@link io.descoped.rawdata.tck.avro.AvroClientContractTest} instead, which adds the upload window's tests, and
 * {@link io.descoped.rawdata.tck.avro.AvroStoreContractTest} with its store. Open, so that JUnit can run the
 * inherited tests.
 */
open module io.descoped.rawdata.tck {
    requires transitive io.descoped.rawdata.api;
    requires transitive io.descoped.rawdata.provider.avro;
    requires transitive org.junit.jupiter.api;
    requires transitive org.junit.jupiter.params;
    // Nullness annotations, needed only to compile this module
    requires static org.jspecify;

    exports io.descoped.rawdata.tck;
    exports io.descoped.rawdata.tck.avro;
}

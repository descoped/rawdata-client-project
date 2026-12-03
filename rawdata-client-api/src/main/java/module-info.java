/**
 * The rawdata client API: {@link io.descoped.rawdata.api.RawdataClient} and its provider service
 * {@link io.descoped.rawdata.api.RawdataClientInitializer}, with the built-in {@code memory} and {@code discard}
 * providers.
 */
module io.descoped.rawdata.api {
    requires transitive io.descoped.service.provider.api;
    // Nullness annotations for Kotlin and null checkers, needed only to compile this module: an application compiles
    // and runs without JSpecify, and Kotlin reads the annotations from this module's class files
    requires static org.jspecify;

    exports io.descoped.rawdata.api;
    exports io.descoped.rawdata.api.spi;

    // Resolves provider modules on the module path that no module requires.
    uses io.descoped.rawdata.api.RawdataClientInitializer;

    provides io.descoped.rawdata.api.RawdataClientInitializer with
            io.descoped.rawdata.memory.MemoryRawdataClientInitializer,
            io.descoped.rawdata.discard.DiscardingRawdataClientInitializer;
}

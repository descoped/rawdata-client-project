/**
 * The rawdata bridge: {@code RawdataBridge}, a process that runs a rawdata client for a host in another language
 * (Rust, Go, Python, TypeScript), which talks to it over the process's standard input and output with the protocol of
 * {@code rawdata_bridge.proto}; and the {@code bridge} provider, the bridge's client in Java, through which the
 * contract tests run. Distributed as a zip on GitHub releases, not published to Maven Central.
 */
module io.descoped.rawdata.bridge {
    requires io.descoped.rawdata.provider.avro;

    provides io.descoped.rawdata.api.RawdataClientInitializer with
            io.descoped.rawdata.bridge.BridgeRawdataClientInitializer;
}

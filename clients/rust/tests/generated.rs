//! The protocol code in `src/generated` is what prost generates from the bridge's `rawdata_bridge.proto` in this
//! repository: users of the crate need no protoc, protox or build script. `REGENERATE=1 cargo test --test generated`
//! writes it after the `.proto` changes.

use std::path::Path;

#[test]
fn the_generated_code_is_that_of_the_proto() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR"));
    let protos = root.join("../../rawdata-bridge/src/main/proto");
    let descriptors = protox::compile([protos.join("rawdata_bridge.proto")], [&protos]).expect("the .proto compiles");
    let out = tempfile::tempdir().unwrap();
    prost_build::Config::new()
        .out_dir(out.path())
        .compile_fds(descriptors)
        .expect("prost generates the code");
    let file = "descoped.rawdata.bridge.v1.rs";
    let generated = std::fs::read_to_string(out.path().join(file)).unwrap();
    let committed = root.join("src/generated").join(file);
    if std::env::var_os("REGENERATE").is_some() {
        std::fs::write(&committed, &generated).unwrap();
    }
    let current = std::fs::read_to_string(&committed).unwrap_or_default();
    assert!(
        current == generated,
        "src/generated/{file} is not what the .proto generates: run REGENERATE=1 cargo test --test generated"
    );
}

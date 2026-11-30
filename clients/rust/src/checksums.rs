//! The SHA-256 of the prebuilt bridge runtime of this version, per platform, as the GitHub release of this version has
//! them. Written by the publish workflow (`clients-rust-publish.yml`) from the release's `.sha256` files before the
//! crate is published; empty in a development build, which downloads nothing.

/// `(platform, sha256)`.
pub(crate) const RUNTIMES: &[(&str, &str)] = &[];

//! Where the bridge's runtime is: given, in `RAWDATA_BRIDGE_RUNTIME`, in the cache, or downloaded (feature
//! `download`) from the GitHub release of this version and checked against the SHA-256 pinned in this crate.

use crate::{Error, Result};
use std::path::{Path, PathBuf};

/// The environment variable naming a runtime folder, as `build-runtime` makes it.
pub const RUNTIME_ENV: &str = "RAWDATA_BRIDGE_RUNTIME";

/// The launcher in a runtime folder: `bin/java -jar bridge/rawdata-bridge.jar`.
pub(crate) const LAUNCHER: &str = "bridge/rawdata-bridge.jar";

/// This crate's version, which is the bridge's and its runtime's.
pub(crate) const VERSION: &str = env!("CARGO_PKG_VERSION");

/// The platform's name in the runtimes' file names, if a prebuilt runtime exists for it.
pub(crate) fn platform() -> Option<&'static str> {
    match (std::env::consts::OS, std::env::consts::ARCH) {
        ("linux", "x86_64") => Some("linux-x64"),
        ("linux", "aarch64") => Some("linux-arm64"),
        ("macos", "aarch64") => Some("macos-arm64"),
        ("windows", "x86_64") => Some("windows-x64"),
        _ => None,
    }
}

/// The runtime's `java`.
pub(crate) fn java(runtime: &Path) -> PathBuf {
    let bin = runtime.join("bin");
    if cfg!(windows) {
        bin.join("java.exe")
    } else {
        bin.join("java")
    }
}

/// Checks that a folder is a runtime: its `java` and its launcher.
pub(crate) fn check(runtime: &Path) -> Result<PathBuf> {
    if java(runtime).is_file() && runtime.join(LAUNCHER).is_file() {
        Ok(runtime.to_path_buf())
    } else {
        Err(Error::runtime(format!(
            "{} is no bridge runtime: it has no bin/java and {LAUNCHER} (make one with: java -jar rawdata-bridge-{VERSION}.jar build-runtime)",
            runtime.display()
        )))
    }
}

/// The runtime to use: the one given, `RAWDATA_BRIDGE_RUNTIME`, the cached one, or a download.
pub(crate) fn locate(given: Option<&Path>) -> Result<PathBuf> {
    if let Some(runtime) = given {
        return check(runtime);
    }
    if let Some(runtime) = std::env::var_os(RUNTIME_ENV).filter(|value| !value.is_empty()) {
        return check(Path::new(&runtime));
    }
    let platform = platform().ok_or_else(|| {
        Error::runtime(format!(
            "No prebuilt bridge runtime for {}-{}: make one with build-runtime and set {RUNTIME_ENV}",
            std::env::consts::OS,
            std::env::consts::ARCH
        ))
    })?;
    let cached = cache_folder()?.join(VERSION).join(platform);
    if check(&cached).is_ok() {
        return Ok(cached);
    }
    download(platform, &cached)
}

/// The user's cache folder for rawdata: `$XDG_CACHE_HOME/rawdata`, `~/.cache/rawdata`, `~/Library/Caches/rawdata`
/// or `%LOCALAPPDATA%\rawdata`.
pub(crate) fn cache_folder() -> Result<PathBuf> {
    let env = |name: &str| {
        std::env::var_os(name)
            .filter(|value| !value.is_empty())
            .map(PathBuf::from)
    };
    let base = if cfg!(windows) {
        env("LOCALAPPDATA")
    } else if cfg!(target_os = "macos") {
        env("HOME").map(|home| home.join("Library/Caches"))
    } else {
        env("XDG_CACHE_HOME").or_else(|| env("HOME").map(|home| home.join(".cache")))
    };
    base.map(|base| base.join("rawdata"))
        .ok_or_else(|| Error::runtime(format!("No cache folder (no HOME): set {RUNTIME_ENV}")))
}

#[cfg(not(feature = "download"))]
fn download(platform: &str, _into: &Path) -> Result<PathBuf> {
    Err(Error::runtime(format!(
        "No bridge runtime: set {RUNTIME_ENV} to one (the runtime for {platform} is on the GitHub release v{VERSION}; this build has no download feature)"
    )))
}

#[cfg(feature = "download")]
fn download(platform: &str, into: &Path) -> Result<PathBuf> {
    use sha2::Digest;
    use std::io::Read;
    let checksum = crate::checksums::RUNTIMES.iter().find(|(name, _)| *name == platform).map(|(_, sum)| *sum).ok_or_else(|| {
        Error::runtime(format!(
            "This build of rawdata-client {VERSION} pins no runtime checksum for {platform} (a development build): set {RUNTIME_ENV}"
        ))
    })?;
    let archive = if platform.starts_with("windows") {
        "zip"
    } else {
        "tar.gz"
    };
    let name = format!("rawdata-bridge-runtime-{VERSION}-{platform}");
    let url =
        format!("https://github.com/descoped/rawdata-client-project/releases/download/v{VERSION}/{name}.{archive}");
    log::info!(target: "rawdata_client", "Downloading the bridge runtime {url}");
    // a stalled download fails instead of holding open() for ever
    let response = ureq::get(&url)
        .config()
        .timeout_connect(Some(std::time::Duration::from_secs(30)))
        .timeout_recv_response(Some(std::time::Duration::from_secs(60)))
        .timeout_global(Some(std::time::Duration::from_mins(30)))
        .build()
        .call()
        .map_err(|e| Error::runtime(format!("Downloading {url} failed: {e}")))?;
    let mut bytes = Vec::new();
    response
        .into_body()
        .into_reader()
        .take(512 * 1024 * 1024)
        .read_to_end(&mut bytes)
        .map_err(|e| Error::io(format!("Downloading {url}"), e))?;
    let sum = sha2::Sha256::digest(&bytes)
        .iter()
        .fold(String::new(), |mut sum, byte| {
            use std::fmt::Write as _;
            let _ = write!(sum, "{byte:02x}");
            sum
        });
    if sum != checksum {
        return Err(Error::runtime(format!(
            "{url} has the SHA-256 {sum}, not the {checksum} pinned in rawdata-client {VERSION}"
        )));
    }
    let parent = into
        .parent()
        .ok_or_else(|| Error::runtime("The cache folder has no parent"))?;
    std::fs::create_dir_all(parent).map_err(|e| Error::io(format!("Creating {}", parent.display()), e))?;
    let unpacked = TempFolder::new_in(parent)?;
    if archive == "zip" {
        zip::ZipArchive::new(std::io::Cursor::new(bytes))
            .and_then(|mut zip| zip.extract(&unpacked.0))
            .map_err(|e| Error::runtime(format!("Unpacking {url} failed: {e}")))?;
    } else {
        tar::Archive::new(flate2::read::GzDecoder::new(bytes.as_slice()))
            .unpack(&unpacked.0)
            .map_err(|e| Error::io(format!("Unpacking {url}"), e))?;
    }
    let runtime = unpacked.0.join(&name);
    check(&runtime)?;
    if std::fs::rename(&runtime, into).is_err() && check(into).is_err() {
        return Err(Error::runtime(format!(
            "Could not move the runtime to {}",
            into.display()
        )));
    } // a rename that fails because another process put the runtime there first is fine
    check(into)
}

/// A folder to unpack a download in, removed with whatever is left in it on every path.
#[cfg(feature = "download")]
struct TempFolder(PathBuf);

#[cfg(feature = "download")]
impl TempFolder {
    fn new_in(parent: &Path) -> Result<TempFolder> {
        for attempt in 0..100u32 {
            let folder = parent.join(format!(".download-{}-{attempt}", std::process::id()));
            if std::fs::create_dir(&folder).is_ok() {
                return Ok(TempFolder(folder));
            }
        }
        Err(Error::runtime(format!(
            "Could not make a download folder in {}",
            parent.display()
        )))
    }
}

#[cfg(feature = "download")]
impl Drop for TempFolder {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_folder_without_java_and_launcher_is_no_runtime() {
        let folder = tempfile::tempdir().unwrap();
        let refused = check(folder.path()).unwrap_err();
        assert_eq!(refused.kind(), crate::ErrorKind::Runtime);
        assert!(refused.message().contains("build-runtime"), "{refused}");
        std::fs::create_dir_all(folder.path().join("bin")).unwrap();
        std::fs::create_dir_all(folder.path().join("bridge")).unwrap();
        std::fs::write(java(folder.path()), b"").unwrap();
        std::fs::write(folder.path().join(LAUNCHER), b"").unwrap();
        assert_eq!(check(folder.path()).unwrap(), folder.path());
        assert_eq!(
            locate(Some(folder.path())).unwrap(),
            folder.path(),
            "the runtime given comes first"
        );
    }

    #[test]
    fn the_platforms_of_the_prebuilt_runtimes() {
        if cfg!(all(target_os = "macos", target_arch = "aarch64")) {
            assert_eq!(platform(), Some("macos-arm64"));
        }
        if cfg!(all(target_os = "linux", target_arch = "x86_64")) {
            assert_eq!(platform(), Some("linux-x64"));
        }
        assert!(cache_folder().unwrap().ends_with("rawdata"));
    }
}

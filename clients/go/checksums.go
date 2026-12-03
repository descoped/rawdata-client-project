package rawdata

// runtimeChecksums are the SHA-256 of the prebuilt runtimes of this version, by platform, written by the publish
// workflow from the release's .sha256 files.
var runtimeChecksums = map[string]string{
	"linux-x64":   "ae0b320b3fb78e6762d0d03f145505dd13e32475ad1d1dc97b78a6000944346f",
	"linux-arm64": "01ef67e239fb8dd1272da02f780e049a673828afbc2a6ab2c685f576493f2661",
	"macos-arm64": "9e568783a9806cff43ddc5ded4f3c112e60a76cb7d9893386d0450e471fe3bde",
	"windows-x64": "ca57c8ba4cbc59fc1ec773cb5f99aea74617473da9ef0f939e2e60b021e5d160",
}

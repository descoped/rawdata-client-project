package rawdata

// runtimeChecksums are the SHA-256 of the prebuilt runtimes of this version, by platform, written by the publish
// workflow from the release's .sha256 files.
var runtimeChecksums = map[string]string{
	"linux-x64":   "8fb62291b21bd6faf5b09a89ed7236b233abb46062d4ef5807899e2df576cd8d",
	"linux-arm64": "e5adcd43933b522e22d337d19176a5059cc2abcd3e1fe7afb812f1b3653a3c1c",
	"macos-arm64": "c5c0256fd06689d67b2bcb579705ca8f5d7eda9016e7ab86a8124030095c16d2",
	"windows-x64": "0295cf989af4a07a4f5b7fcc9b3ade7838416a7520c9d73a4a818f7d4f9ccf59",
}

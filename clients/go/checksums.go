package rawdata

// runtimeChecksums are the SHA-256 of the prebuilt runtimes of this version, by platform, written by the publish
// workflow from the release's .sha256 files. Empty in a development build, which downloads nothing.
var runtimeChecksums = map[string]string{}

package rawdata

// runtimeChecksums are the SHA-256 of the prebuilt runtimes of this version, by platform, written by the publish
// workflow from the release's .sha256 files.
var runtimeChecksums = map[string]string{
	"linux-x64":   "9ed1868425fd8d4043b7155b177b96fc1d40e79cb8b3ea9893198d7711598b20",
	"linux-arm64": "f2f84fa795c05fea5ee1c17f2ff214a7f30974c900d4280806d12e2201fc0bd6",
	"macos-arm64": "e3cb2cc8e2e14a14a7db44113cccf0992bdc88cc25aee18b70b5a2ffa979bbca",
	"windows-x64": "ad9d3db1807135ac59d0ed60b2cc5e5160bca70b3656885dde14e0fc0e10b826",
}

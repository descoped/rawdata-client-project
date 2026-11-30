package rawdata

import (
	"archive/tar"
	"archive/zip"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
)

// RuntimeEnv is the environment variable naming a runtime folder, as build-runtime makes it.
const RuntimeEnv = "RAWDATA_BRIDGE_RUNTIME"

// launcher is the launcher in a runtime folder: bin/java -jar bridge/rawdata-bridge.jar.
var launcher = filepath.Join("bridge", "rawdata-bridge.jar")

const maxDownload = 512 << 20

// platform is the platform's name in the runtimes' file names, or "" if no prebuilt runtime exists for it.
func platform() string {
	switch runtime.GOOS + "/" + runtime.GOARCH {
	case "linux/amd64":
		return "linux-x64"
	case "linux/arm64":
		return "linux-arm64"
	case "darwin/arm64":
		return "macos-arm64"
	case "windows/amd64":
		return "windows-x64"
	}
	return ""
}

func javaOf(folder string) string {
	if runtime.GOOS == "windows" {
		return filepath.Join(folder, "bin", "java.exe")
	}
	return filepath.Join(folder, "bin", "java")
}

func isFile(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.Mode().IsRegular()
}

// checkRuntime checks that a folder is a runtime: its java and its launcher.
func checkRuntime(folder string) (string, error) {
	if isFile(javaOf(folder)) && isFile(filepath.Join(folder, launcher)) {
		return folder, nil
	}
	return "", newError(RuntimeMissing, fmt.Sprintf("%s is no bridge runtime: it has no bin/java and %s (make one with: "+
		"java -jar rawdata-bridge-%s.jar build-runtime)", folder, filepath.ToSlash(launcher), Version))
}

// locate is the runtime to use: the one given, RAWDATA_BRIDGE_RUNTIME, the cached one, or a download.
func locate(given string) (string, error) {
	if given != "" {
		return checkRuntime(given)
	}
	if configured := os.Getenv(RuntimeEnv); configured != "" {
		return checkRuntime(configured)
	}
	name := platform()
	if name == "" {
		return "", newError(RuntimeMissing, fmt.Sprintf("No prebuilt bridge runtime for %s/%s: make one with "+
			"build-runtime and set %s", runtime.GOOS, runtime.GOARCH, RuntimeEnv))
	}
	cache, err := os.UserCacheDir()
	if err != nil {
		return "", &Error{Kind: RuntimeMissing, Message: "No cache folder: set " + RuntimeEnv, cause: err}
	}
	cached := filepath.Join(cache, "rawdata", Version, name)
	if folder, err := checkRuntime(cached); err == nil {
		return folder, nil
	}
	return download(name, cached)
}

// download fetches this version's runtime for a platform from its GitHub release, checks it against the pinned
// SHA-256, and unpacks it to the cache.
func download(name, into string) (string, error) {
	checksum, ok := runtimeChecksums[name]
	if !ok {
		return "", newError(RuntimeMissing, fmt.Sprintf("This build of rawdata %s pins no runtime checksum for %s "+
			"(a development build): set %s", Version, name, RuntimeEnv))
	}
	archive := "tar.gz"
	if strings.HasPrefix(name, "windows") {
		archive = "zip"
	}
	base := fmt.Sprintf("rawdata-bridge-runtime-%s-%s", Version, name)
	url := fmt.Sprintf("https://github.com/descoped/rawdata-client-project/releases/download/v%s/%s.%s", Version, base, archive)
	failed := func(what string, err error) (string, error) {
		return "", &Error{Kind: RuntimeMissing, Message: fmt.Sprintf("%s %s: %v", what, url, err), cause: err}
	}
	response, err := http.Get(url)
	if err != nil {
		return failed("Downloading", err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return failed("Downloading", fmt.Errorf("HTTP %s", response.Status))
	}
	data, err := io.ReadAll(io.LimitReader(response.Body, maxDownload))
	if err != nil {
		return failed("Downloading", err)
	}
	sum := sha256.Sum256(data)
	if got := hex.EncodeToString(sum[:]); got != checksum {
		return "", newError(RuntimeMissing, fmt.Sprintf("%s has the SHA-256 %s, not the %s pinned in rawdata %s", url, got, checksum, Version))
	}
	parent := filepath.Dir(into)
	if err := os.MkdirAll(parent, 0o755); err != nil {
		return failed("Unpacking", err)
	}
	unpacked, err := os.MkdirTemp(parent, ".download-")
	if err != nil {
		return failed("Unpacking", err)
	}
	defer os.RemoveAll(unpacked)
	if archive == "zip" {
		err = unzip(data, unpacked)
	} else {
		err = untar(data, unpacked)
	}
	if err != nil {
		return failed("Unpacking", err)
	}
	folder := filepath.Join(unpacked, base)
	if _, err := checkRuntime(folder); err != nil {
		return "", err
	}
	if err := os.Rename(folder, into); err != nil {
		if _, present := checkRuntime(into); present != nil { // another process put the runtime there first: fine
			return failed("Moving the runtime from", err)
		}
	}
	return checkRuntime(into)
}

// inside is the path of an archive's entry in a folder, refusing one that would land outside it.
func inside(folder, name string) (string, error) {
	path := filepath.Join(folder, filepath.FromSlash(name))
	if path != folder && !strings.HasPrefix(path, folder+string(filepath.Separator)) {
		return "", fmt.Errorf("the entry %q is outside the archive's folder", name)
	}
	return path, nil
}

func untar(data []byte, folder string) error {
	compressed, err := gzip.NewReader(bytes.NewReader(data))
	if err != nil {
		return err
	}
	entries := tar.NewReader(compressed)
	for {
		header, err := entries.Next()
		if err == io.EOF {
			return nil
		}
		if err != nil {
			return err
		}
		path, err := inside(folder, header.Name)
		if err != nil {
			return err
		}
		switch header.Typeflag {
		case tar.TypeDir:
			err = os.MkdirAll(path, 0o755)
		case tar.TypeReg:
			err = writeFile(path, entries, header.FileInfo().Mode().Perm())
		case tar.TypeSymlink:
			if _, err = inside(folder, filepath.Join(filepath.Dir(header.Name), header.Linkname)); err == nil {
				if err = os.MkdirAll(filepath.Dir(path), 0o755); err == nil {
					err = os.Symlink(header.Linkname, path)
				}
			}
		}
		if err != nil {
			return err
		}
	}
}

func unzip(data []byte, folder string) error {
	archive, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return err
	}
	for _, entry := range archive.File {
		path, err := inside(folder, entry.Name)
		if err != nil {
			return err
		}
		if entry.FileInfo().IsDir() {
			if err := os.MkdirAll(path, 0o755); err != nil {
				return err
			}
			continue
		}
		content, err := entry.Open()
		if err != nil {
			return err
		}
		err = writeFile(path, content, 0o755)
		content.Close()
		if err != nil {
			return err
		}
	}
	return nil
}

func writeFile(path string, content io.Reader, mode os.FileMode) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	file, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_EXCL, mode)
	if err != nil {
		return err
	}
	if _, err := io.Copy(file, content); err != nil {
		file.Close()
		return err
	}
	return file.Close()
}

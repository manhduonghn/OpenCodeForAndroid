package main

// contract.go is the Go projection of native/common/oc_contract.h.
//
// oc-gopatch is a static binary, so it cannot include the C header. This file is
// the one place where the Go side repeats the contract; every constant and
// predicate must match the header, and the header remains the source of truth
// for liboc_exec.so, oc-launcher, oc-run and oc-rg. When a default, a loader
// name or an environment key changes, change both files together.

import (
	"os"
	"path/filepath"
	"strings"
)

const (
	ocDefaultPrefix = "/data/data/com.opencode.android/files/usr"
	ocDefaultHome   = "/data/data/com.opencode.android/files/home"

	ocTermuxPrefix = "/data/data/com.termux/files/usr"
	ocTermuxHome   = "/data/data/com.termux/files/home"

	ocSystemLinker = "/system/bin/linker64"

	ocLibLoader  = "liboc_ld.so"
	ocLibPathmap = "liboc-pathmap.so"

	ocEnvPrefix  = "OC_PREFIX"
	ocEnvHome    = "OC_USER_HOME"
	ocEnvShim    = "OC_EXEC_SHIM"
	ocEnvLoader  = "OC_GLIBC_LOADER"
	ocEnvLibDir  = "OC_GLIBC_LIB_DIR"
	ocEnvRealExe = "OC_REAL_EXE"
)

func ocValue(name, fallback string) string {
	if value := os.Getenv(name); value != "" {
		return value
	}
	return fallback
}

// The explicit contract keys win over the Termux hints, exactly like the C
// oc_prefix()/oc_home() helpers.
func ocPrefix() string {
	return strings.TrimRight(ocValue(ocEnvPrefix, ocValue("PREFIX", ocDefaultPrefix)), "/")
}

func ocUserHome() string {
	return strings.TrimRight(ocValue(ocEnvHome, ocValue("HOME", ocDefaultHome)), "/")
}

func ocIsRegular(path string) bool {
	st, err := os.Stat(path)
	return err == nil && st.Mode().IsRegular()
}

func ocIsExecutable(path string) bool {
	st, err := os.Stat(path)
	return err == nil && st.Mode().IsRegular() && st.Mode().Perm()&0o111 != 0
}

// ocBaseName is the C last-slash rule; filepath.Base also cleans the path, which
// would hide a trailing slash in a loader name.
func ocBaseName(path string) string {
	if i := strings.LastIndexByte(path, '/'); i >= 0 {
		return path[i+1:]
	}
	return path
}

// ocIsGlibcLoader is the routing predicate, not a file-name parser: a target
// that ld.so will load, or a library under glibc/lib, belongs to the glibc world.
func ocIsGlibcLoader(path string) bool {
	if path == "" {
		return false
	}
	if known := os.Getenv(ocEnvLoader); known != "" && path == known {
		return true
	}
	name := ocBaseName(path)
	if name == ocLibLoader ||
		strings.HasPrefix(name, "ld-linux") ||
		strings.HasPrefix(name, "ld.so") {
		return true
	}
	return strings.Contains(path, "/glibc/lib/")
}

// ocGlibcLibDir is the loader's library directory; OC_GLIBC_LIB_DIR overrides the
// prefix default, just like oc_glibc_lib_dir() in the header.
func ocGlibcLibDir() string {
	if dir := os.Getenv(ocEnvLibDir); dir != "" {
		return dir
	}
	return filepath.Join(ocPrefix(), "glibc", "lib")
}

// ocLibraryPath is the --library-path value: $PREFIX/lib first, then the glibc
// runtime. The prefix lib must come first so a patched Termux library wins over
// the distribution copy.
func ocLibraryPath() string {
	return filepath.Join(ocPrefix(), "lib") + ":" + ocGlibcLibDir()
}

func ocPathmapPath() string {
	return filepath.Join(ocPrefix(), "lib", ocLibPathmap)
}

// ocShimLoader finds the APK loader next to OC_EXEC_SHIM. Both live in
// nativeLibraryDir, so this recovers from a stale OC_GLIBC_LOADER after an APK
// update even when the app did not refresh the variable.
func ocShimLoader() string {
	shim := os.Getenv(ocEnvShim)
	if !strings.HasPrefix(shim, "/") {
		return ""
	}
	candidate := filepath.Join(filepath.Dir(shim), ocLibLoader)
	if ocIsExecutable(candidate) {
		return candidate
	}
	return ""
}

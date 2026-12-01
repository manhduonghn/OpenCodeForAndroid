#!/usr/bin/env bash
# Build the unified ocenv runtime for one ABI.
#
#   libocenv.so          PIE multicall executable (applets + PATH bridge)
#   libocenv_preload.so  bionic LD_PRELOAD shim (exec/spawn + /proc/self/exe)
#
# The PTY daemon sources from native/pty-c are compiled into the multicall
# binary (OCENV_EMBED_PTY), so the terminal, pipe mode and exec routing share
# one environment and one router.
#
# usage: build.sh [arm64-v8a|x86_64] [output-dir]
# Requires the Android NDK (NDK, ANDROID_NDK_HOME or ANDROID_NDK_ROOT).
# CC can override the compiler.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
abi=${1:-arm64-v8a}
outdir=${2:-$here/build/$abi}
api=${API:-28}

if [ -n "${CC:-}" ]; then
  cc=$CC
else
  ndk=${NDK:-${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}}
  if [ -z "$ndk" ] && [ -n "${ANDROID_HOME:-}" ]; then
    ndk=$(ls -1d "$ANDROID_HOME/ndk"/* 2>/dev/null | sort -V | tail -n1 || true)
  fi
  if [ -z "$ndk" ] || [ ! -d "$ndk" ]; then
    echo "build.sh: Android NDK not found (set NDK or ANDROID_NDK_HOME)" >&2
    exit 1
  fi
  host=$(uname -s | tr '[:upper:]' '[:lower:]')
  case "$host" in
    linux) host_tag=linux-x86_64 ;;
    darwin) host_tag=darwin-x86_64 ;;
    *) host_tag=linux-x86_64 ;;
  esac
  case "$abi" in
    arm64-v8a) triple=aarch64-linux-android ;;
    x86_64) triple=x86_64-linux-android ;;
    *) echo "build.sh: unsupported ABI '$abi'" >&2; exit 2 ;;
  esac
  cc="$ndk/toolchains/llvm/prebuilt/$host_tag/bin/${triple}${api}-clang"
fi

mkdir -p "$outdir"
inc=(-I"$here" -I"$here/../pty-c")
warn=(-O2 -Wall -Wextra)

"$cc" "${warn[@]}" -fPIE -pie -DOCENV_EMBED_PTY "${inc[@]}" \
  -o "$outdir/libocenv.so" \
  "$here/ocenv_core.c" "$here/ocenv_main.c" \
  "$here/../pty-c/opencode-pty.c" "$here/../pty-c/pty_core.c" \
  "$here/../pty-c/screen.c" "$here/../pty-c/util.c"

"$cc" "${warn[@]}" -shared -fPIC -Wl,-soname,libocenv_preload.so "${inc[@]}" \
  -o "$outdir/libocenv_preload.so" \
  "$here/ocenv_core.c" "$here/ocenv_preload.c" -ldl

if command -v "${STRIP:-strip}" >/dev/null 2>&1; then
  "${STRIP:-strip}" "$outdir/libocenv.so" "$outdir/libocenv_preload.so" 2>/dev/null || true
fi
echo "build.sh: $outdir/libocenv.so"
echo "build.sh: $outdir/libocenv_preload.so"

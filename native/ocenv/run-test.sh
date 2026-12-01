#!/usr/bin/env bash
# Host tests for the ocenv core (classifier, environment, route planner).
# Runs on the CI runner before the NDK cross-build.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
out=${1:-$here/build/ocenv-test}
cc=${CC:-cc}

mkdir -p "$(dirname "$out")"
"$cc" -O1 -g -Wall -Wextra -DOCENV_HOST_TEST -I"$here" \
  -o "$out" "$here/ocenv_core.c" "$here/ocenv_test.c" -ldl
"$out"

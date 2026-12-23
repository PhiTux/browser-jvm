#!/usr/bin/env bash
# The JavaFX build, for the rule openjfx in openjdk.bzl: runs
# port/javafx/build.sh in a scratch directory and copies out the declared
# outputs, OUT_JMODS and OUT_LIB. Paths arrive relative to the execution root.
set -euo pipefail
source "$(dirname "$0")/emscripten.sh"
for v in PORT_BUILD JFXSRC JDKSRC BOOTJDK ANTLR EM_BIN_PATH NODE_JS_PATH BAZEL_PYTHON_RELPATH OUT_JMODS OUT_LIB; do
  printf -v "$v" '%s' "$(abs "${!v}")"
done

WORK="$(mktemp -d "${TMPDIR:-/tmp}/openjfx.XXXXXX")"
trap 'chmod -R u+w "$WORK" 2>/dev/null; rm -rf "$WORK"' EXIT
export HOME="$WORK/home" TMPDIR="$WORK/tmp"
mkdir -p "$HOME" "$TMPDIR"
use_emscripten "$WORK"

export JFXSRC JDKSRC BOOTJDK ANTLR OUT="$WORK/out"
bash "$PORT_BUILD" > "$WORK/build.log" 2>&1 || { tail -80 "$WORK/build.log" >&2; exit 1; }
cp -R "$OUT/jmods/." "$OUT_JMODS"
cp "$OUT/libjavafx.a" "$OUT_LIB"

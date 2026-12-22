#!/usr/bin/env bash
# One OpenJDK build, for the rules in openjdk.bzl: runs port/build.sh with
# the tools the rule resolved, in a scratch directory, and copies out the
# declared outputs. Paths arrive relative to the execution root.
#
#   MODE=host  OUT_JAVA_HOME                  images/jdk
#   MODE=wasm  OUT_LAUNCHER OUT_WASM OUT_JMODS  the launcher and jmods
set -euo pipefail
EXECROOT="$PWD"
abs() { case "$1" in /*) echo "$1" ;; *) echo "$EXECROOT/$1" ;; esac; }
for v in JDKSRC PORT_BUILD BOOTJDK MAKE_BIN M4_BIN AUTOCONF_DIR HOSTJDK LIBFFI FONTS \
         EM_BIN_PATH NODE_JS_PATH BAZEL_PYTHON_RELPATH \
         OUT_JAVA_HOME OUT_LAUNCHER OUT_WASM OUT_JMODS; do
  [[ -n "${!v:-}" ]] && printf -v "$v" '%s' "$(abs "${!v}")"
done

WORK="$(mktemp -d "${TMPDIR:-/tmp}/openjdk.XXXXXX")"
trap 'chmod -R u+w "$WORK" 2>/dev/null; rm -rf "$WORK"' EXIT
export HOME="$WORK/home" TMPDIR="$WORK/tmp"
mkdir -p "$HOME" "$TMPDIR" "$WORK/bin"

# The build reads a copy of the source. A sandbox's inputs are symlinks, and
# javac, which resolves them, would find each file outside its module's
# source path; and nothing the build writes can reach the fetched source.
cp -RL "$JDKSRC" "$WORK/src"
chmod -R u+w "$WORK/src" # port/awt/install.py adds to it
JDKSRC="$WORK/src"

# GNU make and m4 by the names configure looks for.
ln -s "$MAKE_BIN" "$WORK/bin/make"
ln -s "$M4_BIN" "$WORK/bin/m4"
export M4="$M4_BIN"

# autoconf's installed scripts name the prefix it was installed at, inside
# another action's sandbox; a copy with that prefix replaced runs here.
cp -RL "$AUTOCONF_DIR" "$WORK/autoconf"
chmod -R u+w "$WORK/autoconf"
old_prefix="$(sed -n "s|^ *my \$pkgdatadir = .*'\(.*\)/share/autoconf';|\1|p" "$WORK/autoconf/bin/autoconf" | head -1)"
[[ -n "$old_prefix" ]] || old_prefix="$(grep -o "'/[^']*/share/autoconf'" "$WORK/autoconf/bin/autom4te" | head -1 | sed "s|^'||; s|/share/autoconf'$||")"
[[ -n "$old_prefix" ]] || { echo "openjdk.sh: cannot find autoconf's install prefix" >&2; exit 1; }
grep -rlF "$old_prefix" "$WORK/autoconf" | while read -r f; do
  sed -i.orig "s|$old_prefix|$WORK/autoconf|g" "$f" && rm "$f.orig"
done
export PATH="$WORK/bin:$WORK/autoconf/bin:$PATH"

export JDKSRC BOOTJDK BUILD_CC BUILD_CXX JOBS="$(getconf _NPROCESSORS_ONLN)"

# The build's output goes to a log, shown only if it fails.
LOG="$WORK/build.log"
port_build() { bash "$PORT_BUILD" "$@" >> "$LOG" 2>&1 || { tail -80 "$LOG" >&2; exit 1; }; }
case "$MODE" in
  host)
    HOSTBUILDDIR="$WORK/build" port_build host
    cp -R "$WORK/build/images/jdk/." "$OUT_JAVA_HOME"
    ;;
  wasm)
    # Emscripten from emsdk's toolchain, with its prebuilt system libraries
    # used read-only.
    export EMSDK_BIN="$EM_BIN_PATH" EMSDK_PYTHON="$BAZEL_PYTHON_RELPATH"
    export EM_CONFIG="$WORK/emscripten_config" EM_CACHE="$EM_BIN_PATH/emscripten/cache"
    cat > "$EM_CONFIG" <<CONFIG
LLVM_ROOT = '$EM_BIN_PATH/bin'
BINARYEN_ROOT = '$EM_BIN_PATH'
NODE_JS = '$NODE_JS_PATH'
CACHE = '$EM_CACHE'
FROZEN_CACHE = True
CONFIG
    export PATH="$(dirname "$NODE_JS_PATH"):$PATH"
    export BUILDDIR="$WORK/build" BUILD_JDK="$HOSTJDK" LIBFFI FONTS
    port_build configure
    port_build make static-jdk-image jmods
    cp "$WORK/build/images/static-jdk/bin/java" "$OUT_LAUNCHER"
    cp "$WORK/build/images/static-jdk/bin/java.wasm" "$OUT_WASM"
    cp -R "$WORK/build/images/jmods/." "$OUT_JMODS"
    ;;
  *) echo "openjdk.sh: MODE must be host or wasm" >&2; exit 2 ;;
esac

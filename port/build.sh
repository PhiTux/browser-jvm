#!/usr/bin/env bash
# Build OpenJDK for wasm32-emscripten with OpenJDK's own configure + make.
#
# Every tool comes from the environment, so the same script serves Bazel
# (bazel/openjdk.sh passes the tools of its toolchains) and incremental development by hand.
#
#   JDKSRC    patched OpenJDK source tree
#   BUILDDIR  output directory (reused across runs for incremental builds)
#   BOOTJDK   host JDK of the same release, used to bootstrap
#   HOSTBUILDDIR  output directory of the native host build of the same
#             source; its JDK runs build tools such as jlink, which only
#             links a java.base with an identical release string
#   BUILD_JDK that host JDK, if not $HOSTBUILDDIR/images/jdk
#   EMSDK_BIN emscripten bin repo root (contains bin/ and emscripten/)
#   FONTS     directory with the DejaVu fonts (.ttf), for AWT and Swing
#   JVM_PORT_LIBS  static libraries to link in, such as JavaFX's (optional)
#   LIBFFI    wasm libffi prefix (include/, lib/libffi.a)
#   BUILD_CC / BUILD_CXX  host C/C++ compilers for build tools
#   EMSDK_PYTHON  python for emscripten and port/gen_dlfcn.py
#   JVM_PORT_LDFLAGS  emscripten link settings for the java launcher
#   PATH      must provide GNU make, autoconf and m4
#
# usage: build.sh [host|configure|make <targets...>|all]
set -euo pipefail

: "${JDKSRC:?}" "${BOOTJDK:?}"
[[ "${1:-all}" == host || -n "${BUILD_JDK:-}" ]] || : "${HOSTBUILDDIR:?}"
: "${BUILD_JDK:=${HOSTBUILDDIR:-}/images/jdk}"
: "${BUILD_CC:=cc}" "${BUILD_CXX:=c++}" "${JOBS:=$(getconf _NPROCESSORS_ONLN)}"
PORT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
if [[ "${1:-all}" != host ]]; then
  : "${BUILDDIR:?}" "${EMSDK_BIN:?}" "${LIBFFI:?}" "${EMSDK_PYTHON:?}"
  EMBIN="$EMSDK_BIN/bin"
  export PATH="$EMSDK_BIN/emscripten:$PATH"
  SYSROOT="${EM_CACHE:-$EMSDK_BIN/emscripten/cache}/sysroot"
fi
# Read by make/StaticLibs.gmk for the emscripten launcher link.
export JVM_PORT_DIR="$PORT"
export JVM_PORT_LIBS="${JVM_PORT_LIBS:-}"
# One build serves the browser and Node: a factory (createJava) that makes a
# fresh instance per run, with an in-memory filesystem the host fills in.
# main() runs on a pthread so the JS thread stays free to start workers.
# NODEFS is linked for port/run-node.js, which mounts host directories.
export JVM_PORT_LDFLAGS="${JVM_PORT_LDFLAGS:--O2 -sPROXY_TO_PTHREAD -sEXIT_RUNTIME=1 -sMODULARIZE=1 -sEXPORT_NAME=createJava -sENVIRONMENT=web,worker,node -sFORCE_FILESYSTEM=1 -sALLOW_MEMORY_GROWTH=1 -sALLOW_TABLE_GROWTH=1 -sINITIAL_MEMORY=256MB -sMAXIMUM_MEMORY=4GB -sSTACK_SIZE=8MB -sDEFAULT_PTHREAD_STACK_SIZE=2MB -sPTHREAD_POOL_SIZE=8 -sEXPORTED_RUNTIME_METHODS=FS,ENV,NODEFS,wasmMemory,stringToNewUTF8 -lnodefs.js}"

# Shared by the host and wasm builds so their release strings match, and
# reproducible: no user or checkout name, no wall-clock date.
COMMON_FLAGS=(
  --with-boot-jdk="$BOOTJDK"
  --with-version-pre= --with-version-opt=
  --with-source-date=version
  --with-debug-level=release --with-native-debug-symbols=none
  --disable-warnings-as-errors
  --disable-precompiled-headers --disable-ccache
  # The javac server logs into the source tree (make/server.log.N), which
  # Bazel sees as a changed input on every build.
  --disable-javac-server
)

do_host() {
  : "${HOSTBUILDDIR:?}"
  mkdir -p "$HOSTBUILDDIR"
  cd "$HOSTBUILDDIR"
  bash "$JDKSRC/configure" "${COMMON_FLAGS[@]}" --with-toolchain-type=clang \
    CC="$BUILD_CC" CXX="$BUILD_CXX"
  make JOBS="$JOBS" jdk-image
}

do_configure() {
  : "${FONTS:?}"
  "$EMSDK_PYTHON" "$PORT/awt/install.py" "$JDKSRC" "$FONTS"
  cp "$PORT"/jit/* "$JDKSRC/src/hotspot/cpu/zero/"
  mkdir -p "$BUILDDIR"
  cd "$BUILDDIR"
  bash "$JDKSRC/configure" "${COMMON_FLAGS[@]}" \
    --with-build-jdk="$BUILD_JDK" \
    --openjdk-target=wasm32-unknown-emscripten \
    --with-sysroot="$SYSROOT" \
    --with-jvm-variants=zero \
    --with-jvm-features=-jfr,-cds,-dtrace \
    --with-toolchain-type=clang \
    --enable-headless-only \
    --with-freetype=bundled --with-zlib=bundled --with-libpng=bundled \
    --with-libjpeg=bundled --with-giflib=bundled --with-lcms=bundled \
    --with-harfbuzz=bundled \
    --with-libffi="$LIBFFI" \
    --with-extra-cflags="-pthread -isystem $PORT/include" \
    --with-extra-cxxflags="-pthread -isystem $PORT/include" \
    --with-extra-ldflags=-pthread \
    CC=emcc CXX=em++ AR=emar \
    NM="$EMBIN/llvm-nm" OBJCOPY="$EMBIN/llvm-objcopy" \
    STRIP="$EMBIN/llvm-strip" READELF="$EMBIN/llvm-readobj" \
    BUILD_CC="$BUILD_CC" BUILD_CXX="$BUILD_CXX"
}

do_make() {
  cd "$BUILDDIR"
  make JOBS="$JOBS" "$@"
}

case "${1:-all}" in
  host) do_host ;;
  configure) do_configure ;;
  make) shift; do_make "$@" ;;
  all) do_host && do_configure && do_make static-jdk-image ;;
  *) echo "usage: $0 [host|configure|make <targets...>|all]" >&2; exit 2 ;;
esac

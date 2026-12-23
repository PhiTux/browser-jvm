# For openjdk.sh and openjfx.sh, which source it.
EXECROOT="$PWD"
abs() { case "$1" in /*) echo "$1" ;; *) echo "$EXECROOT/$1" ;; esac; }

# Emscripten from emsdk's toolchain, with its prebuilt system libraries used
# read-only: EM_BIN_PATH, NODE_JS_PATH and BAZEL_PYTHON_RELPATH, made
# absolute. $1 is a scratch directory.
use_emscripten() {
  export EMSDK_BIN="$EM_BIN_PATH" EMSDK_PYTHON="$BAZEL_PYTHON_RELPATH"
  export EM_CONFIG="$1/emscripten_config" EM_CACHE="$EM_BIN_PATH/emscripten/cache"
  cat > "$EM_CONFIG" <<CONFIG
LLVM_ROOT = '$EM_BIN_PATH/bin'
BINARYEN_ROOT = '$EM_BIN_PATH'
NODE_JS = '$NODE_JS_PATH'
CACHE = '$EM_CACHE'
FROZEN_CACHE = True
CONFIG
  export PATH="$(dirname "$NODE_JS_PATH"):$PATH"
}

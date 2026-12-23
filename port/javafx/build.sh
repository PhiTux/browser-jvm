#!/usr/bin/env bash
# Build JavaFX for the wasm JDK: modules for jlink, and the native code, which
# is linked into the java launcher.
#
#   JFXSRC    patched OpenJFX source tree, not changed
#   JDKSRC    OpenJDK source tree, for the headers of its freetype and libjpeg
#   BOOTJDK   host JDK of the same release
#   ANTLR     antlr4-<version>-complete.jar, for the effects' compiler
#   EMSDK_BIN emscripten bin repo root (contains bin/ and emscripten/)
#   OUT       output directory: jmods/*.jmod and libjavafx.a
#
# usage: build.sh
set -euo pipefail

: "${JFXSRC:?}" "${JDKSRC:?}" "${BOOTJDK:?}" "${ANTLR:?}" "${EMSDK_BIN:?}" "${OUT:?}"
: "${JOBS:=$(getconf _NPROCESSORS_ONLN)}"
export PATH="$EMSDK_BIN/emscripten:$PATH"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JAVA="$BOOTJDK/bin/java" JAVAC="$BOOTJDK/bin/javac"
MODULES=(javafx.base javafx.graphics javafx.controls javafx.fxml javafx.swing)
GRAPHICS="$JFXSRC/modules/javafx.graphics/src"
WORK="$OUT/work"
rm -rf "$OUT"
mkdir -p "$OUT/jmods" "$WORK"/{src,classes,display,jslc,shaders,effects,headers}

# ---- the Java code ----

for m in "${MODULES[@]}"; do
  mkdir -p "$WORK/src/$m"
  cp -RL "$JFXSRC/modules/$m/src/main/java/." "$WORK/src/$m/"
  chmod -R u+w "$WORK/src/$m"
done
# Other platforms' windows, fonts and graphics.
fx="$WORK/src/javafx.graphics/com/sun"
rm -rf "$fx"/glass/ui/{android,gtk,headless,ios,mac,monocle,win} "$fx"/javafx/font/{coretext,directwrite} \
  "$fx"/prism/{d3d,es2,mtl} "$fx/scenario/effect/impl/es2" "$fx/javafx/iio/ios"
rm -f "$fx"/javafx/font/freetype/{HB,Pango}GlyphLayout.java "$fx/javafx/font/freetype/OSPango.java"
cp -RL "$HERE/javafx.graphics/." "$WORK/src/javafx.graphics/"
version="$(sed -n 's/^jfx.release.major.version=//p' "$JFXSRC/build.properties")"
mkdir -p "$WORK/src/javafx.base/com/sun/javafx/runtime"
sed -e "s/@RELEASE_VERSION_SHORT@/$version/; s/@RELEASE_VERSION_LONG@/$version+browser-jvm/" -e 's/"@[A-Z_]*@"/""/' \
  "$JFXSRC/modules/javafx.base/src/main/version-info/VersionInfo.java" \
  > "$WORK/src/javafx.base/com/sun/javafx/runtime/VersionInfo.java"

# The page's side of AWT, which the host JDK lacks.
mkdir -p "$WORK/awt/sun/awt/wasm"
cp -L "$HERE/../awt/java.desktop/emscripten/classes/sun/awt/wasm/WasmDisplay.java" "$WORK/awt/sun/awt/wasm/"
"$JAVAC" -nowarn --patch-module "java.desktop=$WORK/awt" -d "$WORK/display" "$WORK/awt/sun/awt/wasm/WasmDisplay.java"
DISPLAY_OPTIONS=(--patch-module "java.desktop=$WORK/display" --add-exports java.desktop/sun.awt.wasm=javafx.graphics)
compile_modules() {
  "$JAVAC" -nowarn -Xmaxerrs 200 -Xlint:none -encoding UTF-8 "${DISPLAY_OPTIONS[@]}" "$@" -h "$WORK/headers" -d "$WORK/classes" \
    2>&1 | { grep -v '^Note: \|^warning: \[options\]\|^[0-9]* warnings\?$' || true; }
}
compile_modules --module-source-path "$WORK/src" $(printf -- '--module %s ' "$(IFS=,; echo "${MODULES[*]}")")

# The effects (shadows, blur, ...) are written in a language of their own, JSL.
( cd "$GRAPHICS/jslc/antlr" && "$JAVA" -cp "$ANTLR" org.antlr.v4.Tool -o "$WORK/jslc-src" \
    -package com.sun.scenario.effect.compiler -visitor com/sun/scenario/effect/compiler/JSL.g4 )
find "$GRAPHICS/jslc/java/" "$WORK/jslc-src" -name '*.java' > "$WORK/jslc.txt"
"$JAVAC" -nowarn -Xlint:none -cp "$ANTLR" -d "$WORK/jslc" "@$WORK/jslc.txt"
JSL_OPTIONS=(--module-path "$WORK/classes" --add-modules javafx.graphics)
for p in "" .light .impl.state; do JSL_OPTIONS+=("--add-exports=javafx.graphics/com.sun.scenario.effect$p=ALL-UNNAMED"); done
"$JAVAC" -nowarn -Xlint:none "${JSL_OPTIONS[@]}" -cp "$ANTLR:$WORK/jslc" -d "$WORK/shaders" "$GRAPHICS"/main/jsl-decora/*.java
"$JAVA" "${JSL_OPTIONS[@]}" -cp "$ANTLR:$WORK/jslc:$WORK/shaders:$GRAPHICS/jslc/resources" GenAllDecoraShaders \
  -i "$GRAPHICS/main/jsl-decora" -o "$WORK/effects" -t -pkg com/sun/scenario/effect -all GenAllDecoraShaders > "$WORK/effects.log"
find "$WORK/effects" -name '*.java' ! -name 'PPS*' > "$WORK/effects.txt" # PPS is for graphics cards
"$JAVAC" -nowarn -Xlint:none -h "$WORK/headers" --module-path "$WORK/classes" \
  --patch-module "javafx.graphics=$WORK/effects" -d "$WORK/classes/javafx.graphics" "@$WORK/effects.txt"

for m in "${MODULES[@]}"; do
  if [ -d "$JFXSRC/modules/$m/src/main/resources" ]; then
    cp -RL "$JFXSRC/modules/$m/src/main/resources/." "$WORK/classes/$m/"
    chmod -R u+w "$WORK/classes/$m"
  fi
done
# Style sheets, parsed beforehand.
styles="$WORK/classes/javafx.controls/com/sun/javafx/scene/control/skin"
classpath="$(printf "$WORK/classes/%s:" "${MODULES[@]}")"
cat > "$WORK/Styles.java" <<'JAVA'
import com.sun.javafx.css.parser.Css2Bin;
import java.nio.file.*;

public class Styles {
    public static void main(String[] args) throws Exception {
        try (var files = Files.walk(Path.of(args[0]))) {
            for (Path p : files.filter((f) -> f.toString().endsWith(".css")).sorted().toList()) {
                Css2Bin.convertToBinary(p.toString(), p.toString().replaceAll("css$", "bss"));
            }
        }
    }
}
JAVA
"$JAVAC" -nowarn -cp "$classpath" -d "$WORK/shaders" "$WORK/Styles.java"
"$JAVA" -cp "$classpath:$WORK/shaders" Styles "$styles" 2> "$WORK/styles.log" || { cat "$WORK/styles.log" >&2; exit 1; }

for m in "${MODULES[@]}"; do
  mkdir -p "$WORK/legal/$m"
  cp "$JFXSRC"/{LICENSE,ADDITIONAL_LICENSE_INFO,ASSEMBLY_EXCEPTION} "$WORK/legal/$m/"
  "$BOOTJDK/bin/jmod" create --class-path "$WORK/classes/$m" --legal-notices "$WORK/legal/$m" \
    --date 2026-01-01T00:00:00Z "$OUT/jmods/$m.jmod"
done

# ---- the native code: software rendering, fonts, JPEG and effects ----

NATIVE="$GRAPHICS/main"
DESKTOP="$JDKSRC/src/java.desktop/share/native"
JNI=(-I "$JDKSRC/src/java.base/share/native/include" -I "$JDKSRC/src/java.base/unix/native/include" -I "$WORK/headers" -I "$WORK/headers/javafx.graphics")
CFLAGS=(-O2 -pthread -DSTATIC_BUILD=1 -w -ffunction-sections "${JNI[@]}")
mkdir -p "$WORK/obj"
{
  for f in "$NATIVE"/native-prism-sw/*.c; do echo "sw $f -DINLINE=inline -I$NATIVE/native-prism-sw"; done
  for f in "$NATIVE"/native-prism/*.c; do echo "common $f"; done
  echo "font $NATIVE/native-font/freetype.c -D__linux__ -D_ENABLE_HARFBUZZ=1 -I$DESKTOP/libfreetype/include"
  # javax.imageio has functions of the same names.
  renamed=
  for f in init_source fill_input_buffer skip_input_data term_source; do renamed+=" -Dimageio_$f=javafx_imageio_$f"; done
  echo "iio $NATIVE/native-iio/jpegloader.c -I$DESKTOP/libjavajpeg $renamed"
  for f in "$NATIVE"/native-decora/*.cc "$WORK"/effects/*.cc; do echo "decora $f -ffast-math -I$NATIVE/native-decora"; done
  echo "wasm $HERE/native/onload.c"
} > "$WORK/native.txt"
compile_one() {
  local kind="$1" file="$2"; shift 2
  emcc "${CFLAGS[@]}" "$@" -c "$file" -o "$WORK/obj/$kind-$(basename "${file%.*}").o"
}
export WORK
export -f compile_one
CFLAGS_TEXT="$(printf '%q ' "${CFLAGS[@]}")"
export CFLAGS_TEXT
xargs -P "$JOBS" -L 1 bash -c 'set -e; eval "CFLAGS=($CFLAGS_TEXT)"; compile_one "$@"' _ < "$WORK/native.txt"
emar rcs "$OUT/libjavafx.a" "$WORK"/obj/*.o

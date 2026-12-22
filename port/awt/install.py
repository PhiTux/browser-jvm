#!/usr/bin/env python3
"""Puts AWT for the page into an OpenJDK source tree.

Copies java.desktop/ from here to src/java.desktop, and with it OpenJDK's
own LWAWT: it lies among the macOS sources, but only a few places in it
refer to macOS. Those are replaced in the copy. The fonts, and what maps
Java's logical fonts to them, go to where the build picks them up.

usage: install.py <jdk source tree> <directory with the DejaVu .ttf files>
"""

import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))

REPLACE = {
    "LWToolkit.java": [
        # There is neither here.
        ("isDesktopSupported() {\n        return true;", "isDesktopSupported() {\n        return false;"),
        ("isTaskbarSupported() {\n        return true;", "isTaskbarSupported() {\n        return false;"),
    ],
    "LWWindowPeer.java": [
        ("((CGraphicsDevice) config.getDevice())\n                .getScreenInsets();",
         "java.awt.Toolkit.getDefaultToolkit()\n                .getScreenInsets(config);"),
        ("import sun.awt.CGraphicsDevice;\n", ""),
        ("Lucida Grande", "Dialog"),
    ],
    "LWComponentPeer.java": [
        ("import sun.awt.CGraphicsDevice;\n", ""),
        ("import sun.java2d.metal.MTLRenderQueue;\n", ""),
        ("import sun.java2d.opengl.OGLRenderQueue;\n", ""),
        ("""        RenderQueue rq =  CGraphicsDevice.usingMetalPipeline() ?
                MTLRenderQueue.getInstance() : OGLRenderQueue.getInstance();
        rq.lock();
        try {
            rq.flushNow();
        } finally {
            rq.unlock();
        }
""", ""),
    ],
}


FONTS = ["DejaVuSans", "DejaVuSans-Bold", "DejaVuSansMono", "DejaVuSansMono-Bold", "DejaVuSerif", "DejaVuSerif-Bold"]


def read(path):
    with open(path, "rb") as f:
        return f.read()


def put(path, data):
    """Writes only what changed, so that make rebuilds only that."""
    if os.path.exists(path) and read(path) == data:
        return
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(data)


def main():
    desktop = os.path.join(sys.argv[1], "src/java.desktop")
    wanted = set()
    for root, _, names in os.walk(os.path.join(HERE, "java.desktop")):
        for name in names:
            source = os.path.join(root, name)
            target = os.path.join(desktop, os.path.relpath(source, os.path.join(HERE, "java.desktop")))
            put(target, read(source))
            wanted.add(target)
    sun = os.path.join(desktop, "macosx/classes/sun")
    paths = ["awt/FullScreenCapable.java"]
    paths += ["lwawt/" + n for n in sorted(os.listdir(os.path.join(sun, "lwawt"))) if n.endswith(".java")]
    for path in paths:
        name = os.path.basename(path)
        text = read(os.path.join(sun, path)).decode()
        for old, new in REPLACE.get(name, []):
            if old not in text:
                sys.exit("install.py: %s no longer has %r" % (name, old))
            text = text.replace(old, new)
        target = os.path.join(desktop, "emscripten/classes/sun", path)
        put(target, text.encode())
        wanted.add(target)
    for font in FONTS:
        target = os.path.join(desktop, "emscripten/data/fonts", font + ".ttf")
        put(target, read(os.path.join(sys.argv[2], font + ".ttf")))
        wanted.add(target)
    # javadoc's pages use the same fonts. jlink wants one text under one name.
    target = os.path.join(desktop, "emscripten/legal/dejavufonts.md")
    put(target, read(os.path.join(sys.argv[1], "src/jdk.javadoc/share/legal/dejavufonts.md")))
    wanted.add(target)
    # GendataFontConfig.gmk looks here, and compiles it.
    put(os.path.join(desktop, "linux/data/fontconfig/fontconfig.properties"),
        read(os.path.join(HERE, "fonts/fontconfig.properties")))
    # Files that are no longer among them.
    for root, _, names in os.walk(os.path.join(desktop, "emscripten")):
        for name in names:
            if os.path.join(root, name) not in wanted:
                os.remove(os.path.join(root, name))


if __name__ == "__main__":
    main()

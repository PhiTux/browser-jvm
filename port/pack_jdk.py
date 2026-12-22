#!/usr/bin/env python3
"""Pack the files a JDK image needs at run time into one bundle.

The wasm JVM runs on an in-memory filesystem, so the host fetches this
bundle once and maps each file onto a slice of it, without copying.

Format (all integers little-endian u32):
  "JDKB" | manifest length | manifest JSON | file data
The manifest is a list of [path, offset, size], offsets into file data,
paths relative to java.home. The bundle is written gzip-compressed.

usage: pack_jdk.py <jdk image dir> <out.bundle.gz>
"""

import gzip
import json
import os
import struct
import sys

# What the launcher and class library read from java.home. Native libraries
# and launchers are linked into java.wasm, so they are left out.
KEEP = (
    "release", "conf/", "lib/modules", "lib/jvm.cfg", "lib/tzdb.dat", "lib/security/",
    "lib/fontconfig.bfc", "lib/fonts/", "lib/psfont",
)


def main():
    image, out = sys.argv[1], sys.argv[2]
    files = []
    for root, _, names in os.walk(image):
        for name in names:
            full = os.path.join(root, name)
            rel = os.path.relpath(full, image).replace(os.sep, "/")
            if rel.startswith(KEEP) and os.path.isfile(full):
                files.append(rel)
    files.sort()
    manifest, offset = [], 0
    for rel in files:
        size = os.path.getsize(os.path.join(image, rel))
        manifest.append([rel, offset, size])
        offset += size
    header = json.dumps(manifest, separators=(",", ":")).encode()
    # mtime=0 keeps the output reproducible.
    with gzip.GzipFile(out, "wb", compresslevel=9, mtime=0) as f:
        f.write(b"JDKB" + struct.pack("<I", len(header)) + header)
        for rel in files:
            with open(os.path.join(image, rel), "rb") as src:
                f.write(src.read())
    print("%s: %d files, %d bytes unpacked, %d bytes packed" % (out, len(files), offset, os.path.getsize(out)))


if __name__ == "__main__":
    main()

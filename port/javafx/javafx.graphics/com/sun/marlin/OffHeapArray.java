/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.marlin;

import java.util.Arrays;

/**
 * In place of JavaFX's class of this name, which keeps the numbers outside
 * the Java heap: that takes some thirty calls for each one, which only
 * HotSpot's own compilers make disappear. Holds bytes if it is global, else ints.
 * As there, places and lengths count bytes.
 */
final class OffHeapArray {
    static final int SIZE_INT = 4;

    private final byte[] bytes;
    private int[] ints;
    private int used;

    OffHeapArray(Object parent, long length, boolean global) {
        bytes = global ? new byte[(int) length] : null;
        ints = global ? null : new int[(int) (length >> 2)];
    }

    long getLength() {
        return ints != null ? (long) ints.length << 2 : bytes.length;
    }

    int getUsed() {
        return used;
    }

    void setUsed(int used) {
        this.used = used;
    }

    void incrementUsed(int increment) {
        used += increment;
    }

    void resize(long length) {
        int[] old = ints;
        ints = new int[(int) (length >> 2)];
        System.arraycopy(old, 0, ints, 0, Math.min(used >> 2, ints.length));
    }

    void free() {
        ints = null;
    }

    void fill(byte value) {
        if (ints != null) Arrays.fill(ints, (value & 0xff) * 0x01010101);
        else Arrays.fill(bytes, value);
    }

    void putByte(long at, byte value) {
        bytes[(int) at] = value;
    }

    void putInt(long at, int value) {
        ints[(int) (at >> 2)] = value;
    }

    byte getByte(long at) {
        return bytes[(int) at];
    }

    int getInt(long at) {
        return ints[(int) (at >> 2)];
    }
}

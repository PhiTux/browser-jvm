/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.glass.ui.wasm;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

import com.sun.glass.ui.Pixels;

final class WasmPixels extends Pixels {

    WasmPixels(int width, int height, ByteBuffer data) {
        super(width, height, data);
    }

    WasmPixels(int width, int height, ByteBuffer data, float scaleX, float scaleY) {
        super(width, height, data, scaleX, scaleY);
    }

    WasmPixels(int width, int height, IntBuffer data) {
        super(width, height, data);
    }

    WasmPixels(int width, int height, IntBuffer data, float scaleX, float scaleY) {
        super(width, height, data, scaleX, scaleY);
    }

    @Override
    protected void _fillDirectByteBuffer(ByteBuffer to) {
        if (bytes != null) {
            bytes.rewind();
            to.put(bytes);
            bytes.rewind();
        } else {
            ints.rewind();
            while (ints.hasRemaining()) to.putInt(ints.get());
            ints.rewind();
        }
    }

    // Native platforms' ways to the pixels.

    @Override
    protected void _attachInt(long ptr, int w, int h, IntBuffer ints, int[] array, int offset) {
        throw new UnsupportedOperationException();
    }

    @Override
    protected void _attachByte(long ptr, int w, int h, ByteBuffer bytes, byte[] array, int offset) {
        throw new UnsupportedOperationException();
    }
}

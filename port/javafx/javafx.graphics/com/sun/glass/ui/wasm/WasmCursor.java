/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.glass.ui.wasm;

import com.sun.glass.ui.Cursor;
import com.sun.glass.ui.Pixels;

final class WasmCursor extends Cursor {

    WasmCursor(int type) {
        super(type);
    }

    @Override
    protected long _createCursor(int x, int y, Pixels pixels) {
        throw new UnsupportedOperationException(); // see WasmApplication.createCursor
    }

    /** The number the page knows the cursor by: a java.awt.Cursor type, or -1 for none at all. */
    static int onPage(Cursor cursor) {
        return switch (cursor.getType()) {
            case CURSOR_NONE -> -1;
            case CURSOR_CROSSHAIR -> 1;
            case CURSOR_TEXT -> 2;
            case CURSOR_WAIT -> 3;
            case CURSOR_RESIZE_SOUTHWEST -> 4;
            case CURSOR_RESIZE_SOUTHEAST -> 5;
            case CURSOR_RESIZE_NORTHWEST -> 6;
            case CURSOR_RESIZE_NORTHEAST -> 7;
            case CURSOR_RESIZE_UP, CURSOR_RESIZE_UPDOWN -> 8;
            case CURSOR_RESIZE_DOWN -> 9;
            case CURSOR_RESIZE_LEFT, CURSOR_RESIZE_LEFTRIGHT -> 10;
            case CURSOR_RESIZE_RIGHT -> 11;
            case CURSOR_POINTING_HAND -> 12;
            case CURSOR_MOVE -> 13;
            case CURSOR_OPEN_HAND -> 14;
            case CURSOR_CLOSED_HAND -> 15;
            default -> 0;
        };
    }
}

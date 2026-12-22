/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package sun.awt.wasm;

/**
 * The page that shows the windows. The other side is in
 * libawt_wasm/wasm_display.c and web/windows.js.
 */
public final class WasmDisplay {

    // ---- to the page ----

    /** Numbers are shared with web/windows.js. */
    static final int
        CREATE = 1,      // kind (a), owner (b)
        BOUNDS = 2,      // x, y, width, height
        SHOW = 3,        // a: visible
        TITLE = 4,       // text
        DISPOSE = 5,
        FRONT = 6,
        BACK = 7,
        ACTIVE = 8,      // a: whether the window is active
        STATE = 9,       // a: java.awt.Frame state
        RESIZABLE = 10,  // a
        LIMITS = 11,     // minimum width and height, maximum width and height
        ON_TOP = 12,     // a
        CURSOR = 13,     // a: java.awt.Cursor type; of no window in particular
        BEEP = 14,
        CLIPBOARD = 15,  // text copied
        OPACITY = 16,    // a: 0 to 255
        BLOCKED = 17;    // a: whether a modal dialog blocks the window

    // ---- from the page: the first number of an event, the second is its window ----

    static final int
        MOUSE = 1,       // id, button, x, y, modifiers, clicks, popup trigger
        WHEEL = 2,       // x, y, modifiers, rotation in hundredths of a notch
        KEY = 3,         // id, key code, char, modifiers, location
        TYPED = 4,       // text
        CLOSE = 5,
        RESHAPE = 6,     // x, y, width, height
        SET_STATE = 7,   // java.awt.Frame state
        SCREEN = 8,      // width, height
        PASTE = 9,       // text now on the clipboard
        FRAME = 10;      // the frame was pressed

    static final int EVENT_LENGTH = 10;

    static {
        loadLibrary();
    }

    @SuppressWarnings("restricted")
    private static void loadLibrary() {
        System.loadLibrary("awt_wasm");
    }

    private WasmDisplay() {
    }

    /** Whether the host shows windows at all. */
    public static native boolean isAvailable();

    static native void send(int op, int window, int a, int b, int c, int d, String text);

    /** The screen's width in the upper and its height in the lower 16 bits. */
    static native int screenSize();

    /**
     * Shows a window's pixels, ARGB. Only what changed since the last time
     * goes to the page. False if the page has not shown the last ones yet:
     * try again later.
     */
    static native boolean present(int window, int[] pixels, int width, int height, boolean opaque);

    /** Waits for an event, at most so many milliseconds. False if none came. */
    static native boolean nextEvent(int[] event, int millis);

    /** The text of the event nextEvent returned last. */
    static native String eventText();
}

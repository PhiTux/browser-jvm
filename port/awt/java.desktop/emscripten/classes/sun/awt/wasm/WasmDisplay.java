/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package sun.awt.wasm;

/**
 * The page that shows the windows, AWT's and JavaFX's. The other side is in
 * libawt_wasm/wasm_display.c and web/windows.js.
 */
public final class WasmDisplay {

    // ---- to the page ----

    /** Numbers are shared with web/windows.js. */
    public static final int
        CREATE = 1,      // kind (a): 0 plain, 1 frame, 2 dialog, 3 without a shadow; owner (b)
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
        CURSOR = 13,     // a: java.awt.Cursor type, 14 open or 15 closed hand, -1 none; of no window in particular
        BEEP = 14,
        CLIPBOARD = 15,  // text copied
        OPACITY = 16,    // a: 0 to 255
        BLOCKED = 17;    // a: whether a modal dialog blocks the window

    // ---- from the page: the first number of an event, the second is its window ----

    public static final int
        MOUSE = 1,       // id, button, x, y, modifiers, clicks, popup trigger
        WHEEL = 2,       // x, y, modifiers, rotation in hundredths of a notch
        KEY = 3,         // id, key code, char, modifiers, location
        TYPED = 4,       // text
        CLOSE = 5,
        RESHAPE = 6,     // x, y, width, height
        SET_STATE = 7,   // java.awt.Frame state
        SCREEN = 8,      // width, height
        PASTE = 9,       // text now on the clipboard
        FRAME = 10,      // the frame was pressed
        LOST = 11;       // the other toolkit has the active window now

    public static final int EVENT_LENGTH = 10;

    // ---- who takes the events: those of a window go to its toolkit, others to both ----

    public static final int AWT = 0, JAVAFX = 1;

    /** JavaFX's windows have larger numbers, AWT's smaller ones. */
    public static final int JAVAFX_WINDOWS = 1 << 20;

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

    public static native void send(int op, int window, int a, int b, int c, int d, String text);

    /** The screen's width in the upper and its height in the lower 16 bits. */
    public static native int screenSize();

    /**
     * Shows a window's pixels, ARGB. Only what changed since the last time
     * goes to the page. False if the page has not shown the last ones yet:
     * try again later.
     */
    public static native boolean present(int window, int[] pixels, int width, int height, boolean opaque);

    /**
     * Waits for a toolkit's next event, at most so many milliseconds. False
     * if none came, or wake was called.
     */
    public static native boolean nextEvent(int toolkit, int[] event, int millis);

    /** Ends a wait for events, the present one or the next. */
    public static native void wake(int toolkit);

    /** The text of the event nextEvent returned last. */
    public static native String eventText(int toolkit);
}

/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.glass.ui.wasm;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.function.ToIntFunction;

import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.paint.Color;

import javax.swing.JFileChooser;
import javax.swing.SwingUtilities;
import javax.swing.filechooser.FileFilter;

import com.sun.glass.events.KeyEvent;
import com.sun.glass.events.MouseEvent;
import com.sun.glass.ui.Application;
import com.sun.glass.ui.Clipboard;
import com.sun.glass.ui.CommonDialogs;
import com.sun.glass.ui.Cursor;
import com.sun.glass.ui.GlassRobot;
import com.sun.glass.ui.Pixels;
import com.sun.glass.ui.Screen;
import com.sun.glass.ui.Size;
import com.sun.glass.ui.Timer;
import com.sun.glass.ui.View;
import com.sun.glass.ui.Window;

import sun.awt.wasm.WasmDisplay;

/**
 * JavaFX on a web page. The other side is web/windows.js, which AWT uses
 * too: sun.awt.wasm.WasmDisplay has the numbers of commands and events. One
 * thread takes the page's events, runs what others hand it, and the timers.
 */
final class WasmApplication extends Application {
    /** How long until the page can probably take the next picture. */
    private static final int FRAME_MS = 8, FOREVER_MS = 60_000;

    /** The cursor on the page. */
    static int shownCursor;

    /** Also the lock of what is in it. */
    final List<WasmTimer> timers = new ArrayList<>();

    private final ArrayDeque<Runnable> later = new ArrayDeque<>();
    private volatile boolean waiting;

    // From here on for the event thread only.
    private final ArrayDeque<Loop> loops = new ArrayDeque<>();
    private int mouseX, mouseY;
    private Drag drag;
    private boolean choosing; // a file, in a window of Swing's

    private static final class Loop {
        boolean active = true;
        Object result;
    }

    // ---- the event thread ----

    @Override
    protected void runLoop(Runnable launchable) {
        _invokeLater(launchable);
        // Not in the group of the program that happens to be first.
        Thread thread = new Thread(rootGroup(), this::runNested, "JavaFX Application Thread");
        setEventThread(thread);
        thread.setDaemon(false);
        thread.start();
    }

    static ThreadGroup rootGroup() {
        ThreadGroup group = Thread.currentThread().getThreadGroup();
        while (group.getParent() != null) group = group.getParent();
        return group;
    }

    /** Until the loop is no longer active, or the application has ended. */
    private Object run(Loop loop) {
        int[] event = new int[WasmDisplay.EVENT_LENGTH];
        while (loop.active && GetApplication() == this) {
            try {
                // Neither may keep the other waiting for long.
                Runnable next = null;
                for (int i = 0; i < 20 && loop.active && (next = next()) != null; i++) next.run();
                if (!loop.active) break;
                boolean shown = WasmWindow.presentAll();
                if (next == null && (next = dueTimer()) != null) next.run();
                if (WasmDisplay.nextEvent(WasmDisplay.JAVAFX, event, next != null ? 0 : pause(shown))) dispatch(event);
            } catch (Throwable t) {
                reportException(t);
            } finally {
                waiting = false;
            }
        }
        return loop.result;
    }

    private Object runNested() {
        Loop loop = new Loop();
        loops.push(loop);
        return run(loop);
    }

    private Runnable next() {
        synchronized (later) {
            return later.poll();
        }
    }

    private Runnable dueTimer() {
        long now = System.nanoTime();
        synchronized (timers) {
            for (WasmTimer t : timers) {
                Runnable due = t.due(now);
                if (due != null) return due;
            }
        }
        return null;
    }

    /** How long to wait for an event, in milliseconds. */
    private int pause(boolean shown) {
        waiting = true; // before looking: who comes later wakes this thread
        synchronized (later) {
            if (!later.isEmpty()) return 0;
        }
        long now = System.nanoTime(), wait = (shown ? FOREVER_MS : FRAME_MS) * 1_000_000L;
        synchronized (timers) {
            for (WasmTimer t : timers) wait = Math.min(wait, t.untilDue(now));
        }
        return (int) ((wait + 999_999) / 1_000_000);
    }

    void wake() {
        if (waiting) WasmDisplay.wake(WasmDisplay.JAVAFX);
    }

    @Override
    protected void _invokeLater(Runnable runnable) {
        synchronized (later) {
            later.add(runnable);
        }
        wake();
    }

    @Override
    protected void _invokeAndWait(Runnable runnable) {
        CountDownLatch done = new CountDownLatch(1);
        _invokeLater(() -> {
            try {
                runnable.run();
            } finally {
                done.countDown();
            }
        });
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    protected Object _enterNestedEventLoop() {
        return runNested();
    }

    @Override
    protected void _leaveNestedEventLoop(Object result) {
        Loop loop = loops.pop();
        loop.result = result;
        loop.active = false;
    }

    @Override
    protected void finishTerminating() {
        WasmWindow.closeAll();
        setEventThread(null);
        super.finishTerminating(); // which ends the loops
    }

    // ---- events ----

    private void dispatch(int[] e) {
        switch (e[0]) {
            case WasmDisplay.SCREEN -> {
                Screen.notifySettingsChanged();
                WasmWindow.screenChanged(e[2], e[3]);
                return;
            }
            case WasmDisplay.PASTE -> {
                WasmClipboard.pasted(WasmDisplay.eventText(WasmDisplay.JAVAFX));
                return;
            }
            default -> { }
        }
        WasmWindow window = WasmWindow.byId(e[1]);
        if (window == null) return; // gone meanwhile
        if (choosing && e[0] != WasmDisplay.RESHAPE && e[0] != WasmDisplay.LOST) return;
        switch (e[0]) {
            case WasmDisplay.MOUSE -> mouse(window, e[2], e[3], e[4], e[5], modifiers(e[6]));
            case WasmDisplay.WHEEL -> {
                WasmView view = (WasmView) window.getView();
                if (!window.takesInput() || drag != null) return;
                double by = -e[5] / 100.0;
                int modifiers = modifiers(e[4]);
                boolean across = (modifiers & KeyEvent.MODIFIER_SHIFT) != 0;
                view.notifyScroll(e[2] - window.left, e[3] - window.top, window.getX() + e[2], window.getY() + e[3],
                    across ? by : 0, across ? 0 : by, modifiers, 0, 0, 0, 0, 40, 40);
            }
            case WasmDisplay.KEY -> {
                int type = e[2] == 401 ? KeyEvent.PRESS : KeyEvent.RELEASE;
                char[] chars = e[4] == 0xffff ? new char[0] : new char[] {(char) e[4]};
                key(window, type, keyCode(e[3]), chars, modifiers(e[5]));
            }
            case WasmDisplay.TYPED -> {
                String text = WasmDisplay.eventText(WasmDisplay.JAVAFX);
                for (int i = 0; i < text.length(); ) {
                    int c = text.codePointAt(i);
                    i += Character.charCount(c);
                    key(window, KeyEvent.TYPED, KeyEvent.VK_UNDEFINED, Character.toChars(c == '\n' ? '\r' : c), 0);
                }
            }
            case WasmDisplay.FRAME -> window.pressed(true);
            case WasmDisplay.CLOSE -> window.requestClose();
            case WasmDisplay.RESHAPE -> window.reshape(e[2], e[3], e[4], e[5], false);
            case WasmDisplay.SET_STATE -> window.setPageState(e[2]);
            case WasmDisplay.LOST -> window.lostFocus();
            default -> { }
        }
    }

    private void key(WasmWindow window, int type, int code, char[] chars, int modifiers) {
        if (drag != null) {
            if (type == KeyEvent.PRESS && code == KeyEvent.VK_ESCAPE) drag.end(Clipboard.ACTION_NONE);
            return;
        }
        if (window.takesInput()) ((WasmView) window.getView()).notifyKey(type, code, chars, modifiers);
    }

    private void mouse(WasmWindow window, int id, int button, int x, int y, int modifiers) {
        int xAbs = mouseX = window.getX() + x, yAbs = mouseY = window.getY() + y;
        if (drag != null) {
            if (id == 502) drag.drop(xAbs, yAbs);
            else if (id == 506 || id == 503) drag.move(xAbs, yAbs);
            return;
        }
        if (id == 501 && !window.pressed(false)) return;
        if (!window.takesInput()) return;
        WasmView view = (WasmView) window.getView();
        int type = switch (id) {
            case 501 -> MouseEvent.DOWN;
            case 502 -> MouseEvent.UP;
            case 504 -> MouseEvent.ENTER;
            case 505 -> MouseEvent.EXIT;
            case 506 -> MouseEvent.DRAG;
            default -> MouseEvent.MOVE;
        };
        int which = switch (button) {
            case 1 -> MouseEvent.BUTTON_LEFT;
            case 2 -> MouseEvent.BUTTON_OTHER;
            case 3 -> MouseEvent.BUTTON_RIGHT;
            default -> MouseEvent.BUTTON_NONE;
        };
        x -= window.left;
        y -= window.top;
        boolean menu = id == 501 && button == 3;
        view.notifyMouse(type, which, x, y, xAbs, yAbs, modifiers, menu, false);
        if (menu && window.takesInput()) view.notifyMenu(x, y, xAbs, yAbs, false);
    }

    /** From java.awt.event.InputEvent's. */
    private static int modifiers(int m) {
        return ((m & 64) != 0 ? KeyEvent.MODIFIER_SHIFT : 0) | ((m & 128) != 0 ? KeyEvent.MODIFIER_CONTROL : 0)
            | ((m & 256) != 0 ? KeyEvent.MODIFIER_WINDOWS : 0) | ((m & 512) != 0 ? KeyEvent.MODIFIER_ALT : 0)
            | ((m & 1024) != 0 ? KeyEvent.MODIFIER_BUTTON_PRIMARY : 0)
            | ((m & 2048) != 0 ? KeyEvent.MODIFIER_BUTTON_MIDDLE : 0)
            | ((m & 4096) != 0 ? KeyEvent.MODIFIER_BUTTON_SECONDARY : 0);
    }

    /** From java.awt.event.KeyEvent's, which are nearly all the same. */
    private static int keyCode(int code) {
        return code == 157 ? KeyEvent.VK_WINDOWS : code > 0xffff ? KeyEvent.VK_UNDEFINED : code;
    }

    @Override
    protected int _getKeyCodeForChar(char c, int hint) {
        if (c >= 'a' && c <= 'z') return c - 32;
        if (c >= 'A' && c <= 'Z' || c >= '0' && c <= '9') return c;
        return switch (c) {
            case ' ', ',', '-', '.', '/', ';', '=', '[', '\\', ']' -> c;
            case '+' -> hint == KeyEvent.VK_ADD ? hint : KeyEvent.VK_PLUS;
            case '*' -> hint == KeyEvent.VK_MULTIPLY ? hint : KeyEvent.VK_ASTERISK;
            case '#' -> KeyEvent.VK_NUMBER_SIGN;
            case '<' -> KeyEvent.VK_LESS;
            case '>' -> KeyEvent.VK_GREATER;
            default -> KeyEvent.VK_UNDEFINED;
        };
    }

    // ---- drag and drop, within the program ----

    private final class Drag {
        final int action;
        final Loop loop = new Loop();
        WasmWindow over;
        int accepted = Clipboard.ACTION_NONE, result = Clipboard.ACTION_NONE;

        Drag(int supported) {
            action = (supported & Clipboard.ACTION_MOVE) != 0 ? Clipboard.ACTION_MOVE
                : (supported & Clipboard.ACTION_COPY) != 0 ? Clipboard.ACTION_COPY : Clipboard.ACTION_REFERENCE;
        }

        void move(int x, int y) {
            WasmWindow window = WasmWindow.at(x, y);
            if (window != null && !window.takesInput()) window = null;
            if (window != over) {
                leave();
                over = window;
                if (window != null) {
                    accepted = ((WasmView) window.getView()).notifyDragEnter(x - window.getX() - window.left,
                        y - window.getY() - window.top, x, y, action);
                }
            } else if (window != null) {
                accepted = ((WasmView) window.getView()).notifyDragOver(x - window.getX() - window.left,
                    y - window.getY() - window.top, x, y, action);
            }
        }

        void leave() {
            if (over != null && over.getView() != null) ((WasmView) over.getView()).notifyDragLeave();
            over = null;
            accepted = Clipboard.ACTION_NONE;
        }

        void drop(int x, int y) {
            move(x, y);
            if (over == null || accepted == Clipboard.ACTION_NONE) {
                leave();
                end(Clipboard.ACTION_NONE);
                return;
            }
            WasmWindow window = over;
            over = null;
            drag = null; // the program may open a dialog
            int done = ((WasmView) window.getView()).notifyDragDrop(x - window.getX() - window.left,
                y - window.getY() - window.top, x, y, accepted);
            end(done);
        }

        void end(int done) {
            leave();
            drag = null;
            result = done;
            loop.active = false;
        }
    }

    /** Returns what was done with what is dragged, once it is dropped. */
    int drag(int supported) {
        if (drag != null) return Clipboard.ACTION_NONE;
        Drag d = drag = new Drag(supported);
        d.move(mouseX, mouseY);
        run(d.loop);
        return d.result;
    }

    /** The window was closed or hidden. */
    static void gone(WasmWindow window) {
        if (GetApplication() instanceof WasmApplication a && a.drag != null && a.drag.over == window) a.drag.over = null;
    }

    // ---- what there is ----

    @Override
    public Window createWindow(Window owner, Screen screen, int styleMask) {
        return new WasmWindow(owner, screen, styleMask).init();
    }

    @Override
    public View createView() {
        return new WasmView();
    }

    @Override
    public Cursor createCursor(int type) {
        return new WasmCursor(type);
    }

    /** The page has only its own cursors. */
    @Override
    public Cursor createCursor(int x, int y, Pixels pixels) {
        return new WasmCursor(Cursor.CURSOR_DEFAULT);
    }

    @Override
    protected void staticCursor_setVisible(boolean visible) {
        int type = visible ? shownCursor : -1;
        WasmDisplay.send(WasmDisplay.CURSOR, 0, type, 0, 0, 0, null);
    }

    @Override
    protected Size staticCursor_getBestSize(int width, int height) {
        return new Size(0, 0);
    }

    @Override
    public Pixels createPixels(int width, int height, ByteBuffer data) {
        return new WasmPixels(width, height, data);
    }

    @Override
    public Pixels createPixels(int width, int height, ByteBuffer data, float scaleX, float scaleY) {
        return new WasmPixels(width, height, data, scaleX, scaleY);
    }

    @Override
    public Pixels createPixels(int width, int height, IntBuffer data) {
        return new WasmPixels(width, height, data);
    }

    @Override
    public Pixels createPixels(int width, int height, IntBuffer data, float scaleX, float scaleY) {
        return new WasmPixels(width, height, data, scaleX, scaleY);
    }

    @Override
    protected int staticPixels_getNativeFormat() {
        return Pixels.Format.BYTE_BGRA_PRE;
    }

    @Override
    public GlassRobot createRobot() {
        return new Robot();
    }

    @Override
    protected double staticScreen_getVideoRefreshPeriod() {
        return 0; // no vsync timer
    }

    @Override
    protected Screen[] staticScreen_getScreens() {
        int size = WasmDisplay.screenSize(), w = size >>> 16, h = size & 0xffff;
        return new Screen[] {new Screen(1, 24, 0, 0, w, h, 0, 0, w, h, 0, 0, w, h, 96, 96, 1, 1, 1, 1)};
    }

    @Override
    public Timer createTimer(Runnable runnable) {
        return new WasmTimer(this, runnable);
    }

    @Override
    protected int staticTimer_getMinPeriod() {
        return 0;
    }

    @Override
    protected int staticTimer_getMaxPeriod() {
        return 1_000_000;
    }

    @Override
    protected long staticView_getMultiClickTime() {
        return 500;
    }

    @Override
    protected int staticView_getMultiClickMaxX() {
        return 5;
    }

    @Override
    protected int staticView_getMultiClickMaxY() {
        return 5;
    }

    @Override
    protected boolean _supportsTransparentWindows() {
        return true;
    }

    @Override
    protected boolean _supportsUnifiedWindows() {
        return false;
    }

    @Override
    protected boolean _supportsExtendedWindows() {
        return false;
    }

    @Override
    protected void _showDocument(String uri) {
        throw new UnsupportedOperationException("A program in this page cannot open others");
    }

    // ---- files: the JVM's own, shown by Swing ----

    /**
     * Shows the chooser and returns it if the user chose something, else null.
     * JavaFX goes on meanwhile, but its windows take no input.
     */
    private JFileChooser choose(String folder, String title, ToIntFunction<JFileChooser> show) {
        JFileChooser[] chosen = new JFileChooser[1];
        Loop loop = new Loop();
        SwingUtilities.invokeLater(() -> {
            try {
                JFileChooser chooser = new JFileChooser(
                    folder != null && !folder.isEmpty() ? folder : System.getProperty("user.dir"));
                if (title != null && !title.isEmpty()) chooser.setDialogTitle(title);
                if (show.applyAsInt(chooser) == JFileChooser.APPROVE_OPTION) chosen[0] = chooser;
            } finally {
                _invokeLater(() -> loop.active = false);
            }
        });
        WasmWindow before = WasmWindow.focused();
        choosing = true;
        try {
            run(loop);
        } finally {
            choosing = false;
        }
        if (before != null && !before.isClosed() && before.isVisible()) before.focus();
        return chosen[0];
    }

    @Override
    protected CommonDialogs.FileChooserResult staticCommonDialogs_showFileChooser(Window owner, String folder,
            String filename, String title, int type, boolean multipleMode,
            CommonDialogs.ExtensionFilter[] extensionFilters, int defaultFilterIndex) {
        FileFilter[] filters = new FileFilter[extensionFilters.length];
        for (int i = 0; i < filters.length; i++) {
            filters[i] = filter(extensionFilters[i].getDescription(), extensionFilters[i].getExtensions());
        }
        JFileChooser chooser = choose(folder, title, (c) -> {
            c.setMultiSelectionEnabled(multipleMode);
            if (filename != null && !filename.isEmpty()) c.setSelectedFile(new File(c.getCurrentDirectory(), filename));
            if (filters.length > 0) c.setAcceptAllFileFilterUsed(false);
            for (FileFilter f : filters) c.addChoosableFileFilter(f);
            if (defaultFilterIndex >= 0 && defaultFilterIndex < filters.length) c.setFileFilter(filters[defaultFilterIndex]);
            return type == CommonDialogs.Type.SAVE ? c.showSaveDialog(null) : c.showOpenDialog(null);
        });
        if (chooser == null) return new CommonDialogs.FileChooserResult();
        int used = Arrays.asList(filters).indexOf(chooser.getFileFilter());
        return new CommonDialogs.FileChooserResult(
            List.of(multipleMode ? chooser.getSelectedFiles() : new File[] {chooser.getSelectedFile()}),
            used < 0 ? null : extensionFilters[used]);
    }

    private static FileFilter filter(String description, List<String> patterns) {
        return new FileFilter() {
            @Override
            public String getDescription() {
                return description;
            }

            /** Patterns are "*.png", "*.*" or a whole name. */
            @Override
            public boolean accept(File file) {
                if (file.isDirectory()) return true;
                String name = file.getName().toLowerCase(Locale.ROOT);
                for (String pattern : patterns) {
                    String p = pattern.toLowerCase(Locale.ROOT);
                    if (p.equals("*") || p.equals("*.*")
                        || (p.startsWith("*") ? name.endsWith(p.substring(1)) : name.equals(p))) return true;
                }
                return false;
            }
        };
    }

    @Override
    protected File staticCommonDialogs_showFolderChooser(Window owner, String folder, String title) {
        JFileChooser chooser = choose(folder, title, (c) -> {
            c.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            return c.showOpenDialog(null);
        });
        return chooser == null ? null : chooser.getSelectedFile();
    }

    // ---- javafx.scene.robot: works on this program's windows only ----

    private final class Robot extends GlassRobot {
        private static final int LEFT = 1024, MIDDLE = 2048, RIGHT = 4096;
        private int modifiers; // java.awt.event.InputEvent's
        private WasmWindow under, held;

        @Override
        public void create() {
        }

        @Override
        public void destroy() {
        }

        @Override
        public void keyPress(KeyCode code) {
            key(code, KeyEvent.PRESS);
            String text = code.getChar();
            if (code.isLetterKey() || code.isDigitKey() || code == KeyCode.SPACE) {
                type((modifiers & 64) != 0 ? text : text.toLowerCase(Locale.ROOT));
            } else if (code == KeyCode.ENTER) type("\r");
            else if (code == KeyCode.BACK_SPACE) type("\b");
        }

        private void type(String text) {
            WasmWindow window = WasmWindow.focused();
            if (window != null && (modifiers & 128) == 0) {
                WasmApplication.this.key(window, KeyEvent.TYPED, KeyEvent.VK_UNDEFINED, text.toCharArray(), 0);
            }
        }

        @Override
        public void keyRelease(KeyCode code) {
            key(code, KeyEvent.RELEASE);
        }

        private void key(KeyCode code, int type) {
            int modifier = switch (code) {
                case SHIFT -> 64;
                case CONTROL -> 128;
                case ALT -> 512;
                default -> 0;
            };
            modifiers = type == KeyEvent.PRESS ? modifiers | modifier : modifiers & ~modifier;
            WasmWindow window = WasmWindow.focused();
            if (window != null) WasmApplication.this.key(window, type, code.getCode(), new char[0], modifiers(modifiers));
        }

        @Override
        public double getMouseX() {
            return mouseX;
        }

        @Override
        public double getMouseY() {
            return mouseY;
        }

        @Override
        public void mouseMove(double x, double y) {
            mouseX = (int) x;
            mouseY = (int) y;
            if (held != null) {
                send(held, 506, (modifiers & LEFT) != 0 ? 1 : (modifiers & RIGHT) != 0 ? 3 : 2);
                return;
            }
            WasmWindow window = WasmWindow.at(mouseX, mouseY);
            if (window != under) {
                if (under != null && !under.isClosed()) send(under, 505, 0);
                if (window != null) send(window, 504, 0);
                under = window;
            }
            if (window != null) send(window, 503, 0);
        }

        @Override
        public void mousePress(MouseButton... buttons) {
            for (MouseButton b : buttons) {
                if (held == null) held = WasmWindow.at(mouseX, mouseY);
                modifiers |= mask(b);
                if (held != null) send(held, 501, number(b));
            }
        }

        @Override
        public void mouseRelease(MouseButton... buttons) {
            for (MouseButton b : buttons) {
                modifiers &= ~mask(b);
                if (held != null && !held.isClosed()) send(held, 502, number(b));
                if ((modifiers & (LEFT | MIDDLE | RIGHT)) == 0) held = null;
            }
        }

        private void send(WasmWindow window, int id, int button) {
            mouse(window, id, button, mouseX - window.getX(), mouseY - window.getY(), modifiers(modifiers));
        }

        private static int mask(MouseButton b) {
            return b == MouseButton.PRIMARY ? LEFT : b == MouseButton.SECONDARY ? RIGHT : b == MouseButton.MIDDLE ? MIDDLE : 0;
        }

        private static int number(MouseButton b) {
            return b == MouseButton.PRIMARY ? 1 : b == MouseButton.SECONDARY ? 3 : 2;
        }

        @Override
        public void mouseWheel(int by) {
            WasmWindow window = WasmWindow.at(mouseX, mouseY);
            if (window == null) return;
            dispatch(new int[] {WasmDisplay.WHEEL, window.id(), mouseX - window.getX(), mouseY - window.getY(),
                modifiers, by * 100});
        }

        @Override
        public Color getPixelColor(double x, double y) {
            return convertFromIntArgb(pixel((int) x, (int) y));
        }

        @Override
        public void getScreenCapture(int x, int y, int width, int height, int[] data, boolean scaleToFit) {
            for (int i = 0; i < width * height; i++) data[i] = pixel(x + i % width, y + i / width);
        }

        private int pixel(int x, int y) {
            WasmWindow window = WasmWindow.at(x, y);
            return window == null ? 0 : 0xff000000 | window.pixel(x - window.getX(), y - window.getY());
        }
    }
}

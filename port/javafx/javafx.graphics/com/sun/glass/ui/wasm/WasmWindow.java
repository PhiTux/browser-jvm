/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.glass.ui.wasm;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

import com.sun.glass.events.WindowEvent;
import com.sun.glass.ui.Cursor;
import com.sun.glass.ui.Pixels;
import com.sun.glass.ui.Screen;
import com.sun.glass.ui.View;
import com.sun.glass.ui.Window;

import sun.awt.wasm.WasmDisplay;

/**
 * A window on the page. The page draws the frame around it, over the first
 * and last pixels of the window; the view has the rest. Everything here
 * happens on the event thread.
 */
final class WasmWindow extends Window {
    /** The frame that web/windows.js draws. */
    private static final int TITLE_HEIGHT = 28, BORDER = 4;
    /** java.awt.Frame's states, which the page uses. */
    private static final int ICONIFIED = 1, MAXIMIZED = 6;

    /** Not closed yet, back to front. */
    private static final List<WasmWindow> all = new ArrayList<>();
    /** The ones that had the focus, the last one last. */
    private static final List<WasmWindow> history = new ArrayList<>();
    private static WasmWindow focused, grabbing;
    /** AWT's windows have the numbers below. */
    private static int lastId = WasmDisplay.JAVAFX_WINDOWS;

    private int id;
    /** The width of the frame. */
    int left, top;
    private int right, bottom;
    private boolean transparent, focusable = true, enabled = true, iconified;
    private int minWidth, minHeight, maxWidth = -1, maxHeight = -1;
    /** Before the window was maximized or filled the page. */
    private int[] normalBounds, windowedBounds;

    private int[] pixels = new int[0];
    private int pixelsWidth, pixelsHeight;
    private boolean changed; // since the page got them

    WasmWindow(Window owner, Screen screen, int styleMask) {
        super(owner, screen, styleMask);
    }

    static WasmWindow byId(int id) {
        for (WasmWindow w : all) if (w.id == id) return w;
        return null;
    }

    int id() {
        return id;
    }

    static WasmWindow focused() {
        return focused;
    }

    static void closeAll() {
        for (WasmWindow w : all.toArray(new WasmWindow[0])) w.close();
    }

    private void send(int op, int a) {
        WasmDisplay.send(op, id, a, 0, 0, 0, null);
    }

    // ---- life ----

    @Override
    protected long _createWindow(long ownerPtr, long screenPtr, int mask) {
        // Called by the constructor above, so before the fields have their values.
        all.add(this);
        id = ++lastId;
        // Kind: 0 plain, 1 frame, 2 dialog, 3 without even a shadow.
        int kind = (mask & TITLED) != 0 ? (mask & (UTILITY | MODAL)) != 0 || (mask & MINIMIZABLE) == 0 ? 2 : 1
            : (mask & TRANSPARENT) != 0 ? 3 : 0;
        WasmDisplay.send(WasmDisplay.CREATE, id, kind, (int) ownerPtr, 0, 0, null);
        return id;
    }

    /** After construction: the fields' values are set by now. */
    WasmWindow init() {
        int mask = getStyleMask();
        transparent = (mask & TRANSPARENT) != 0;
        if ((mask & TITLED) != 0) {
            top = TITLE_HEIGHT;
            left = right = bottom = BORDER;
        }
        width = left + right;
        height = top + bottom;
        return this;
    }

    @Override
    protected boolean _close(long ptr) {
        WasmApplication.gone(this);
        if (grabbing == this) grabbing = null;
        all.remove(this);
        loseFocus();
        history.remove(this);
        pixels = new int[0];
        changed = false;
        send(WasmDisplay.DISPOSE, 0);
        notifyDestroy();
        return true;
    }

    @Override
    protected boolean _setView(long ptr, View view) {
        if (view instanceof WasmView v) {
            v.notifyView(com.sun.glass.events.ViewEvent.ADD);
            resizeView(v);
        }
        return true;
    }

    private void resizeView(View view) {
        if (view instanceof WasmView v) v.notifyResize(Math.max(0, width - left - right), Math.max(0, height - top - bottom));
    }

    @Override
    protected void _updateViewSize(long ptr) {
        resizeView(getView());
    }

    @Override
    protected boolean _setVisible(long ptr, boolean visible) {
        send(WasmDisplay.SHOW, visible ? 1 : 0);
        if (visible) {
            changed = pixelsWidth > 0;
            toTop();
            if (!isPopup() && focusable) focus();
        } else {
            if (grabbing == this) grabbing = null;
            WasmApplication.gone(this);
            loseFocus();
        }
        return visible;
    }

    // ---- geometry ----

    @Override
    protected void _setBounds(long ptr, int x, int y, boolean xSet, boolean ySet, int w, int h, int cw, int ch,
                              float xGravity, float yGravity) {
        int toWidth = w > 0 ? w : cw > 0 ? cw + left + right : width;
        int toHeight = h > 0 ? h : ch > 0 ? ch + top + bottom : height;
        if (maxWidth >= 0) toWidth = Math.min(toWidth, maxWidth);
        if (maxHeight >= 0) toHeight = Math.min(toHeight, maxHeight);
        toWidth = Math.max(toWidth, minWidth);
        toHeight = Math.max(toHeight, minHeight);
        if (!xSet) x = this.x - Math.round(xGravity * (toWidth - width));
        if (!ySet) y = this.y - Math.round(yGravity * (toHeight - height));
        reshape(x, y, toWidth, toHeight, true);
    }

    /** New bounds, from the program or (tell is false) from the user, who sees them already. */
    void reshape(int x, int y, int w, int h, boolean tell) {
        boolean resized = w != width || h != height, moved = x != this.x || y != this.y;
        if (tell) WasmDisplay.send(WasmDisplay.BOUNDS, id, x, y, w, h, null);
        if (moved) notifyMove(x, y);
        if (resized) {
            notifyResize(isMaximized() ? WindowEvent.MAXIMIZE : WindowEvent.RESIZE, w, h);
            resizeView(getView());
        }
    }

    @Override
    protected boolean _setMinimumSize(long ptr, int width, int height) {
        minWidth = width;
        minHeight = height;
        sendLimits();
        return true;
    }

    @Override
    protected boolean _setMaximumSize(long ptr, int width, int height) {
        maxWidth = width;
        maxHeight = height;
        sendLimits();
        return true;
    }

    private void sendLimits() {
        WasmDisplay.send(WasmDisplay.LIMITS, id, minWidth, minHeight, maxWidth < 0 ? 32767 : maxWidth,
            maxHeight < 0 ? 32767 : maxHeight, null);
    }

    /** What the user wants, as a state of java.awt.Frame. */
    void setPageState(int state) {
        if (!enabled) return;
        boolean maximize = (state & MAXIMIZED) == MAXIMIZED;
        if (((state & ICONIFIED) != 0) != iconified) _minimize(id, !iconified);
        else if (maximize != isMaximized()) _maximize(id, maximize, !maximize);
    }

    private void sendState() {
        send(WasmDisplay.STATE, (iconified ? ICONIFIED : 0) | (normalBounds != null ? MAXIMIZED : 0));
    }

    @Override
    protected boolean _minimize(long ptr, boolean minimize) {
        if (minimize == iconified) return true;
        iconified = minimize;
        sendState();
        if (minimize) {
            notifyResize(WindowEvent.MINIMIZE, width, height);
            loseFocus();
        } else {
            notifyResize(normalBounds != null ? WindowEvent.MAXIMIZE : WindowEvent.RESTORE, width, height);
            changed = true;
            focus();
        }
        return true;
    }

    @Override
    protected boolean _maximize(long ptr, boolean maximize, boolean wasMaximized) {
        if (maximize == (normalBounds != null)) return true;
        int[] to;
        if (maximize) {
            normalBounds = new int[] {x, y, width, height};
            to = new int[] {0, 0, screen.getWidth(), screen.getHeight()};
        } else {
            to = normalBounds;
            normalBounds = null;
        }
        sendState();
        // The state first: a resize in between would undo it.
        notifyResize(maximize ? WindowEvent.MAXIMIZE : WindowEvent.RESTORE, to[2], to[3]);
        WasmDisplay.send(WasmDisplay.BOUNDS, id, to[0], to[1], to[2], to[3], null);
        notifyMove(to[0], to[1]);
        resizeView(getView());
        return true;
    }

    /** With the frame outside the page. */
    void setFullscreen(boolean full) {
        if (full == (windowedBounds != null)) return;
        int[] to;
        if (full) {
            windowedBounds = new int[] {x, y, width, height};
            to = new int[] {-left, -top, screen.getWidth() + left + right, screen.getHeight() + top + bottom};
        } else {
            to = windowedBounds;
            windowedBounds = null;
        }
        reshape(to[0], to[1], to[2], to[3], true);
    }

    /** The page gave the windows more or less room. */
    static void screenChanged(int screenWidth, int screenHeight) {
        for (WasmWindow w : all.toArray(new WasmWindow[0])) {
            if (w.windowedBounds != null) {
                w.reshape(-w.left, -w.top, screenWidth + w.left + w.right, screenHeight + w.top + w.bottom, true);
            } else if (w.normalBounds != null) w.reshape(0, 0, screenWidth, screenHeight, true);
        }
    }

    // ---- pixels ----

    /** Takes over what the view shows now, and has it shown as soon as the page can. */
    void show(Pixels from) {
        int w = width, h = height;
        if (w <= 0 || h <= 0) return;
        if (w != pixelsWidth || h != pixelsHeight) {
            pixels = new int[w * h];
            pixelsWidth = w;
            pixelsHeight = h;
        }
        int columns = Math.min(from.getWidth(), w - left - right), rows = Math.min(from.getHeight(), h - top - bottom);
        if (from.getPixels() instanceof IntBuffer ints) {
            for (int y = 0; y < rows; y++) ints.get(y * from.getWidth(), pixels, (y + top) * w + left, columns);
        } else if (from.getPixels() instanceof ByteBuffer bytes) {
            IntBuffer ints = bytes.duplicate().rewind().order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            for (int y = 0; y < rows; y++) ints.get(y * from.getWidth(), pixels, (y + top) * w + left, columns);
        }
        if (transparent) {
            for (int i = 0; i < pixels.length; i++) pixels[i] = straight(pixels[i]);
        }
        changed = true;
        present();
    }

    /** From colours multiplied with their alpha, which JavaFX has, to colours, which a canvas takes. */
    private static int straight(int p) {
        int a = p >>> 24;
        if (a == 255 || a == 0) return p;
        int r = Math.min(255, ((p >> 16 & 255) * 255 + a / 2) / a), g = Math.min(255, ((p >> 8 & 255) * 255 + a / 2) / a),
            b = Math.min(255, ((p & 255) * 255 + a / 2) / a);
        return a << 24 | r << 16 | g << 8 | b;
    }

    /** False if the page does not take the pixels yet. */
    private boolean present() {
        if (changed && isVisible() && !iconified) {
            changed = !WasmDisplay.present(id, pixels, pixelsWidth, pixelsHeight, !transparent);
            return !changed;
        }
        return true;
    }

    /** Shows what the page did not take before. False if some is left. */
    static boolean presentAll() {
        boolean done = true;
        for (WasmWindow w : all) done &= w.present();
        return done;
    }

    /** The colour at a place in the window; 0 outside. */
    int pixel(int x, int y) {
        return x < 0 || y < 0 || x >= pixelsWidth || y >= pixelsHeight ? 0 : pixels[y * pixelsWidth + x];
    }

    // ---- order ----

    static WasmWindow at(int x, int y) {
        for (int i = all.size() - 1; i >= 0; i--) {
            WasmWindow w = all.get(i);
            if (w.isVisible() && !w.iconified && x >= w.x && y >= w.y && x < w.x + w.width && y < w.y + w.height) return w;
        }
        return null;
    }

    private boolean ownedBy(WasmWindow other) {
        for (Window w = this; w != null; w = w.getOwner()) if (w == other) return true;
        return false;
    }

    /** With the windows it owns, as on the page. */
    private void toTop() {
        List<WasmWindow> moved = new ArrayList<>();
        for (WasmWindow w : all) if (w.ownedBy(this)) moved.add(w);
        all.removeAll(moved);
        all.addAll(moved);
    }

    @Override
    protected void _toFront(long ptr) {
        toTop();
        send(WasmDisplay.FRONT, 0);
    }

    @Override
    protected void _toBack(long ptr) {
        all.remove(this);
        all.add(0, this);
        send(WasmDisplay.BACK, 0);
    }

    @Override
    protected void _setLevel(long ptr, int level) {
        send(WasmDisplay.ON_TOP, level == Level.NORMAL ? 0 : 1);
    }

    // ---- focus ----

    private boolean canFocus() {
        return isVisible() && focusable && enabled && !iconified && !isPopup();
    }

    /** Whether the window has the focus now. */
    boolean focus() {
        if (focused == this) return true;
        if (!focusable || !enabled) return false;
        WasmWindow before = focused;
        focused = this;
        history.remove(this);
        history.add(this);
        if (before != null) {
            before.send(WasmDisplay.ACTIVE, 0);
            before.ungrab();
            before.notifyFocus(WindowEvent.FOCUS_LOST);
        }
        if (focused != this) return false; // a listener's doing
        send(WasmDisplay.ACTIVE, 1);
        notifyFocus(WindowEvent.FOCUS_GAINED);
        return true;
    }

    /** To the owner, or the window that had the focus last. */
    private void loseFocus() {
        if (focused != this) return;
        WasmWindow next = null;
        for (Window o = getOwner(); o != null && next == null; o = o.getOwner()) {
            if (((WasmWindow) o).canFocus()) next = (WasmWindow) o;
        }
        for (int i = history.size() - 1; i >= 0 && next == null; i--) {
            if (history.get(i) != this && history.get(i).canFocus()) next = history.get(i);
        }
        lostFocus();
        if (next != null) next.focus();
    }

    /** To a window of AWT's, or to none. */
    void lostFocus() {
        if (focused != this) return;
        focused = null;
        send(WasmDisplay.ACTIVE, 0);
        ungrab();
        notifyFocus(WindowEvent.FOCUS_LOST);
    }

    @Override
    protected boolean _requestFocus(long ptr, int event) {
        return focus();
    }

    @Override
    protected void _setFocusable(long ptr, boolean isFocusable) {
        focusable = isFocusable;
    }

    @Override
    protected boolean _grabFocus(long ptr) {
        if (grabbing != null && grabbing != this) grabbing.ungrab();
        grabbing = this;
        return true;
    }

    @Override
    protected void _ungrabFocus(long ptr) {
        ungrab();
    }

    private void ungrab() {
        if (grabbing != this) return;
        grabbing = null;
        notifyFocusUngrab();
    }

    @Override
    protected void _setEnabled(long ptr, boolean enabled) {
        this.enabled = enabled;
        send(WasmDisplay.BLOCKED, enabled ? 0 : 1);
        if (!enabled) lostFocus();
    }

    /**
     * The user pressed a mouse button in the window, or on its frame.
     * False if the window takes no input.
     */
    boolean pressed(boolean onFrame) {
        if (!enabled) {
            notifyFocusDisabled(); // the dialog that blocks it comes to the front
            return false;
        }
        WasmWindow grab = grabbing;
        if (grab != null && (onFrame || grab != this && !(ownedBy(grab) && !focusable))) grab.ungrab();
        if (byId(id) == null || !isVisible()) return false; // the ungrab closed it
        if (focusable && !isPopup()) {
            toFront();
            focus();
        }
        return true;
    }

    boolean takesInput() {
        return enabled && getView() != null;
    }

    void requestClose() {
        if (enabled) notifyClose();
        else notifyFocusDisabled();
    }

    // ---- the rest ----

    @Override
    protected boolean _setTitle(long ptr, String title) {
        WasmDisplay.send(WasmDisplay.TITLE, id, 0, 0, 0, 0, title);
        return true;
    }

    @Override
    protected boolean _setResizable(long ptr, boolean resizable) {
        send(WasmDisplay.RESIZABLE, resizable ? 1 : 0);
        return true;
    }

    @Override
    protected void _setAlpha(long ptr, float alpha) {
        send(WasmDisplay.OPACITY, Math.round(alpha * 255));
    }

    @Override
    protected void _setCursor(long ptr, Cursor cursor) {
        int type = WasmCursor.onPage(cursor);
        if (type != WasmApplication.shownCursor) WasmDisplay.send(WasmDisplay.CURSOR, 0, type, 0, 0, 0, null);
        WasmApplication.shownCursor = type;
    }

    @Override
    protected boolean _setBackground(long ptr, float r, float g, float b) {
        return true;
    }

    @Override
    protected void _setIcon(long ptr, Pixels pixels) {
    }

    @Override
    protected boolean _setMenubar(long ptr, long menubarPtr) {
        return false;
    }

    @Override
    protected void _requestInput(long ptr, String text, int type, double width, double height,
                                 double mxx, double mxy, double mxz, double mxt,
                                 double myx, double myy, double myz, double myt,
                                 double mzx, double mzy, double mzz, double mzt) {
    }

    @Override
    protected void _releaseInput(long ptr) {
    }
}

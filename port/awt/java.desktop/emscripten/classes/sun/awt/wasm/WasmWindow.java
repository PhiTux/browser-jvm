/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package sun.awt.wasm;

import java.awt.AWTEvent;
import java.awt.Dialog;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Frame;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Insets;
import java.awt.MenuBar;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.FocusEvent;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.LinkedHashMap;
import java.util.Map;

import sun.awt.image.BufImgSurfaceData;
import sun.awt.image.SunWritableRaster;
import sun.font.FontDesignMetrics;
import sun.java2d.StateTracker;
import sun.java2d.SurfaceData;
import sun.lwawt.LWWindowPeer;
import sun.lwawt.LWWindowPeer.PeerType;
import sun.lwawt.PlatformWindow;

/**
 * A window on the page: an image here, a canvas there. The page draws the
 * frame around it, over the insets, and keeps the windows' order; this side
 * decides which one is active.
 */
final class WasmWindow implements PlatformWindow {
    /** The frame that web/windows.js draws. */
    private static final Insets DECORATED = new Insets(28, 4, 4, 4), PLAIN = new Insets(0, 0, 0, 0);

    /** Shown or not, by id. The one activated last comes last. Also the lock for active. */
    private static final Map<Integer, WasmWindow> windows = new LinkedHashMap<>();
    private static WasmWindow active;
    private static int lastId;

    final int id;
    private Window target;
    private LWWindowPeer peer;
    private WasmWindow owner;
    private Insets insets;
    private volatile Rectangle bounds = new Rectangle(0, 0, 1, 1);
    private Rectangle normalBounds; // while maximized
    private Rectangle maximizedBounds;
    private int state = Frame.NORMAL;
    private volatile boolean visible, blocked, opaque = true;

    /** The pixels, and whether the page has them. Guarded by surfaceLock. */
    private final Object surfaceLock = new Object();
    private SurfaceData surface;
    private int[] pixels;
    private int width, height;
    private boolean surfaceOpaque;
    private StateTracker shown;

    WasmWindow() {
        synchronized (windows) {
            id = ++lastId;
        }
    }

    static WasmWindow byId(int id) {
        synchronized (windows) {
            return windows.get(id);
        }
    }

    private void send(int op, int a) {
        WasmDisplay.send(op, id, a, 0, 0, 0, null);
    }

    // ---- life ----

    @Override
    public void initialize(Window target, LWWindowPeer peer, PlatformWindow owner) {
        this.target = target;
        this.peer = peer;
        this.owner = (WasmWindow) owner;
        boolean decorated = target instanceof Frame f && !f.isUndecorated()
            || target instanceof Dialog d && !d.isUndecorated();
        insets = decorated ? DECORATED : PLAIN;
        synchronized (windows) {
            windows.put(id, this);
        }
        // Kind: 0 plain, 1 frame, 2 dialog.
        int kind = !decorated ? 0 : peer.getPeerType() == PeerType.DIALOG ? 2 : 1;
        WasmDisplay.send(WasmDisplay.CREATE, id, kind, owner == null ? 0 : this.owner.id, 0, 0, null);
        setResizable(target instanceof Frame f ? f.isResizable() : target instanceof Dialog d && d.isResizable());
    }

    @Override
    public void dispose() {
        visible = false;
        synchronized (windows) {
            windows.remove(id);
        }
        deactivate();
        synchronized (surfaceLock) {
            pixels = null;
        }
        send(WasmDisplay.DISPOSE, 0);
    }

    @Override
    public void setVisible(boolean visible) {
        this.visible = visible;
        send(WasmDisplay.SHOW, visible ? 1 : 0);
        if (visible) {
            if (!peer.isSimpleWindow() && target.isAutoRequestFocus()) peer.requestWindowFocus(FocusEvent.Cause.ACTIVATION);
            peer.notifyExpose(new Rectangle(0, 0, bounds.width, bounds.height));
        } else deactivate();
    }

    // ---- geometry ----

    @Override
    public void setBounds(int x, int y, int w, int h) {
        reshape(x, y, w, h, true);
    }

    /** New bounds, from the program or (tell is false) from the user, who sees them already. */
    void reshape(int x, int y, int w, int h, boolean tell) {
        bounds = new Rectangle(x, y, w, h);
        if (tell) WasmDisplay.send(WasmDisplay.BOUNDS, id, x, y, w, h, null);
        peer.notifyReshape(x, y, w, h);
    }

    @Override
    public void setMaximizedBounds(int x, int y, int w, int h) {
        maximizedBounds = new Rectangle(x, y, w, h);
    }

    @Override
    public void setWindowState(int next) {
        if (next == state) return;
        boolean wasIconified = (state & Frame.ICONIFIED) != 0, isIconified = (next & Frame.ICONIFIED) != 0;
        boolean wasMaximized = normalBounds != null, isMaximized = (next & Frame.MAXIMIZED_BOTH) == Frame.MAXIMIZED_BOTH;
        state = next;
        send(WasmDisplay.STATE, next);
        if (isMaximized && !wasMaximized) {
            normalBounds = bounds;
            Rectangle m = maximizedBounds != null ? maximizedBounds : getGraphicsDevice().getDefaultConfiguration().getBounds();
            setBounds(m.x, m.y, m.width, m.height);
        } else if (wasMaximized && !isMaximized) {
            Rectangle n = normalBounds;
            normalBounds = null;
            setBounds(n.x, n.y, n.width, n.height);
        }
        if (isIconified != wasIconified) {
            peer.notifyIconify(isIconified);
            if (isIconified) deactivate();
            else requestWindowFocus();
        }
        if (isMaximized != wasMaximized) peer.notifyZoom(isMaximized);
    }

    @Override
    public Point getLocationOnScreen() {
        return bounds.getLocation();
    }

    @Override
    public Insets getInsets() {
        return (Insets) insets.clone();
    }

    @Override
    public GraphicsDevice getGraphicsDevice() {
        return GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
    }

    @Override
    public FontMetrics getFontMetrics(Font font) {
        return FontDesignMetrics.getMetrics(font);
    }

    // ---- pixels ----

    @Override
    public SurfaceData getScreenSurface() {
        return null;
    }

    @Override
    public SurfaceData replaceSurfaceData() {
        synchronized (surfaceLock) {
            Rectangle b = bounds;
            if (surface == null || b.width != width || b.height != height || opaque != surfaceOpaque) {
                width = b.width;
                height = b.height;
                surfaceOpaque = opaque;
                BufferedImage image = new BufferedImage(width, height,
                    opaque ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
                surface = BufImgSurfaceData.createData(image);
                // The array itself, still tracked for changes.
                pixels = SunWritableRaster.stealData((DataBufferInt) image.getRaster().getDataBuffer(), 0);
                shown = null;
            }
            return surface;
        }
    }

    /** Shows every window whose pixels changed. True if there were any. */
    static boolean presentAll() {
        WasmWindow[] all;
        synchronized (windows) {
            all = windows.values().toArray(new WasmWindow[0]);
        }
        boolean any = false;
        for (WasmWindow w : all) any |= w.present();
        return any;
    }

    private boolean present() {
        synchronized (surfaceLock) {
            if (!visible || pixels == null || shown != null && shown.isCurrent()) return false;
            // First: what is drawn from here on counts as a change.
            StateTracker now = surface.getStateTracker();
            if (WasmDisplay.present(id, pixels, width, height, surfaceOpaque)) shown = now;
            return true;
        }
    }

    // ---- activation ----

    @Override
    public boolean isActive() {
        synchronized (windows) {
            return active == this;
        }
    }

    @Override
    public boolean rejectFocusRequest(FocusEvent.Cause cause) {
        return false;
    }

    @Override
    public boolean requestWindowFocus() {
        WasmWindow before;
        synchronized (windows) {
            if (!visible || blocked) return false;
            if (active == this) return true;
            before = active;
            active = this;
            windows.remove(id);
            windows.put(id, this);
        }
        if (before != null) {
            before.send(WasmDisplay.ACTIVE, 0);
            before.peer.notifyActivation(false, peer);
        }
        send(WasmDisplay.ACTIVE, 1);
        peer.notifyActivation(true, before == null ? null : before.peer);
        return true;
    }

    /** Passes activation on: to the owner, or to the window that had it last. */
    private void deactivate() {
        WasmWindow next = null;
        synchronized (windows) {
            if (active != this) return;
            active = null;
            for (WasmWindow w : windows.values()) {
                if (w.canActivate()) next = w;
            }
            for (WasmWindow o = owner; o != null; o = o.owner) {
                if (o.canActivate()) {
                    next = o;
                    break;
                }
            }
        }
        send(WasmDisplay.ACTIVE, 0);
        peer.notifyActivation(false, next == null ? null : next.peer);
        if (next != null) next.requestWindowFocus();
    }

    /** A window of JavaFX's is active now. */
    void lost() {
        synchronized (windows) {
            if (active != this) return;
            active = null;
        }
        send(WasmDisplay.ACTIVE, 0);
        peer.notifyActivation(false, null);
    }

    private boolean canActivate() {
        return this != active && visible && !blocked && (state & Frame.ICONIFIED) == 0
            && !peer.isSimpleWindow() && target.isFocusableWindow();
    }

    @Override
    public void setModalBlocked(boolean blocked) {
        this.blocked = blocked;
        send(WasmDisplay.BLOCKED, blocked ? 1 : 0);
    }

    @Override
    public void updateFocusableWindowState() {
    }

    // ---- what the user does to the frame ----

    /** The user pressed a mouse button somewhere in the window. */
    void pressed() {
        LWWindowPeer blocker = peer.getBlocker();
        if (blocker != null) blocker.getPlatformWindow().toFront();
        else if (!peer.isSimpleWindow()) {
            toFront();
            // AWT would, but not while it still learns of the last change.
            if (target.isFocusableWindow()) requestWindowFocus();
        }
    }

    void close() {
        if (blocked) return;
        AWTEvent event = new WindowEvent(target, WindowEvent.WINDOW_CLOSING);
        WasmToolkit.postEvent(event);
    }

    // ---- the rest of the frame ----

    @Override
    public void setTitle(String title) {
        WasmDisplay.send(WasmDisplay.TITLE, id, 0, 0, 0, 0, title);
    }

    @Override
    public void toFront() {
        send(WasmDisplay.FRONT, 0);
    }

    @Override
    public void toBack() {
        send(WasmDisplay.BACK, 0);
    }

    @Override
    public void setAlwaysOnTop(boolean value) {
        send(WasmDisplay.ON_TOP, value ? 1 : 0);
    }

    @Override
    public void setResizable(boolean resizable) {
        send(WasmDisplay.RESIZABLE, resizable ? 1 : 0);
    }

    @Override
    public void setSizeConstraints(int minW, int minH, int maxW, int maxH) {
        WasmDisplay.send(WasmDisplay.LIMITS, id, minW, minH, maxW, maxH, null);
    }

    @Override
    public void setOpacity(float opacity) {
        send(WasmDisplay.OPACITY, Math.round(opacity * 255));
    }

    @Override
    public void setOpaque(boolean isOpaque) {
        opaque = isOpaque;
    }

    @Override
    public void updateIconImages() {
    }

    @Override
    public void setMenuBar(MenuBar bar) {
    }

    @Override
    public void enterFullScreenMode() {
        setWindowState(state | Frame.MAXIMIZED_BOTH);
    }

    @Override
    public void exitFullScreenMode() {
        setWindowState(state & ~Frame.MAXIMIZED_BOTH);
    }

    @Override
    public boolean isFullScreenMode() {
        return false;
    }

    @Override
    public long getLayerPtr() {
        return 0;
    }

    @Override
    public LWWindowPeer getPeer() {
        return peer;
    }

    @Override
    public boolean isUnderMouse() {
        return WasmToolkit.windowUnderMouse() == this;
    }
}

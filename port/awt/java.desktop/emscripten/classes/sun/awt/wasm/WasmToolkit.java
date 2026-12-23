/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package sun.awt.wasm;

import java.awt.Component;
import java.awt.Cursor;
import java.awt.Desktop;
import java.awt.Dialog;
import java.awt.FileDialog;
import java.awt.Font;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsEnvironment;
import java.awt.HeadlessException;
import java.awt.Insets;
import java.awt.Point;
import java.awt.RenderingHints;
import java.awt.SystemColor;
import java.awt.SystemTray;
import java.awt.Taskbar;
import java.awt.Toolkit;
import java.awt.TrayIcon;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.ClipboardOwner;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.Transferable;
import java.awt.dnd.DragGestureEvent;
import java.awt.dnd.DropTarget;
import java.awt.dnd.InvalidDnDOperationException;
import java.awt.dnd.peer.DragSourceContextPeer;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.font.TextAttribute;
import java.awt.im.InputMethodHighlight;
import java.awt.im.spi.InputMethodDescriptor;
import java.awt.peer.DesktopPeer;
import java.awt.peer.FileDialogPeer;
import java.awt.peer.SystemTrayPeer;
import java.awt.peer.TaskbarPeer;
import java.awt.peer.TrayIconPeer;
import java.util.Map;

import sun.awt.datatransfer.DataTransferer;
import sun.lwawt.LWComponentPeer;
import sun.lwawt.LWCursorManager;
import sun.lwawt.LWToolkit;
import sun.lwawt.LWWindowPeer;
import sun.lwawt.LWWindowPeer.PeerType;
import sun.lwawt.PlatformComponent;
import sun.lwawt.PlatformDropTarget;
import sun.lwawt.PlatformWindow;

/**
 * AWT for a web page. OpenJDK's LWAWT, written for macOS but not tied to it,
 * does the components; this supplies the windows, the input and the screen.
 */
public final class WasmToolkit extends LWToolkit {
    /** How long to wait for events before looking for changed pixels again. */
    private static final int FRAME_MS = 16, IDLE_MS = 50;

    private static volatile WasmWindow underMouse;
    private static volatile Point mouse = new Point();

    private final int[] event = new int[WasmDisplay.EVENT_LENGTH];
    private int quietRounds;

    public WasmToolkit() {
        init();
    }

    // ---- the toolkit thread ----

    @Override
    protected void platformInit() {
    }

    @Override
    protected void platformShutdown() {
    }

    @Override
    protected void platformCleanup() {
    }

    @Override
    protected void platformRunMessage() {
        // Often while something changes, rarely when nothing does.
        int wait = quietRounds < 60 ? FRAME_MS : IDLE_MS;
        if (WasmDisplay.nextEvent(WasmDisplay.AWT, event, wait)) {
            quietRounds = 0;
            dispatch(event);
        }
        if (WasmWindow.presentAll()) quietRounds = 0;
        else quietRounds++;
    }

    private void dispatch(int[] e) {
        if (e[0] == WasmDisplay.SCREEN) {
            ((WasmGraphicsEnvironment) GraphicsEnvironment.getLocalGraphicsEnvironment()).screenChanged(e[2], e[3]);
            return;
        }
        if (e[0] == WasmDisplay.PASTE) {
            ((PageClipboard) getSystemClipboard()).fromPage(WasmDisplay.eventText(WasmDisplay.AWT));
            return;
        }
        WasmWindow window = WasmWindow.byId(e[1]);
        if (window == null) return; // gone meanwhile
        LWWindowPeer peer = window.getPeer();
        long when = System.currentTimeMillis();
        switch (e[0]) {
            case WasmDisplay.MOUSE -> {
                int id = e[2], x = e[4], y = e[5];
                Point at = window.getLocationOnScreen();
                at.translate(x, y);
                mouse = at;
                if (id == MouseEvent.MOUSE_ENTERED) underMouse = window;
                else if (id == MouseEvent.MOUSE_EXITED && underMouse == window) underMouse = null;
                if (id == MouseEvent.MOUSE_PRESSED) window.pressed();
                peer.notifyMouseEvent(id, when, e[3], x, y, at.x, at.y, e[6], e[7], e[8] != 0, null);
            }
            case WasmDisplay.WHEEL -> {
                double rotation = e[5] / 100.0;
                int notches = (int) (rotation < 0 ? Math.floor(rotation) : Math.ceil(rotation));
                Point at = window.getLocationOnScreen();
                peer.notifyMouseWheelEvent(when, e[2], e[3], at.x + e[2], at.y + e[3], e[4],
                    MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, notches, rotation, null);
            }
            case WasmDisplay.KEY ->
                peer.notifyKeyEvent(e[2], when, e[5], e[3], (char) e[4], e[6], -1);
            case WasmDisplay.TYPED -> {
                String text = WasmDisplay.eventText(WasmDisplay.AWT);
                for (int i = 0; i < text.length(); i++) {
                    peer.notifyKeyEvent(KeyEvent.KEY_TYPED, when, 0, KeyEvent.VK_UNDEFINED, text.charAt(i),
                        KeyEvent.KEY_LOCATION_UNKNOWN, KeyEvent.VK_UNDEFINED);
                }
            }
            case WasmDisplay.FRAME -> {
                window.pressed();
                window.requestWindowFocus();
            }
            case WasmDisplay.CLOSE -> window.close();
            case WasmDisplay.RESHAPE -> window.reshape(e[2], e[3], e[4], e[5], false);
            case WasmDisplay.SET_STATE -> window.setWindowState(e[2]);
            case WasmDisplay.LOST -> window.lost();
            default -> { }
        }
    }

    static WasmWindow windowUnderMouse() {
        return underMouse;
    }

    @Override
    protected PlatformWindow getPlatformWindowUnderMouse() {
        return underMouse;
    }

    @Override
    public void sync() {
        WasmWindow.presentAll();
    }

    @Override
    protected boolean syncNativeQueue(long timeout) {
        return false;
    }

    // ---- the parts of a window ----

    @Override
    protected PlatformWindow createPlatformWindow(PeerType type) {
        return new WasmWindow();
    }

    @Override
    protected PlatformComponent createPlatformComponent() {
        // Components draw into their window; nothing of them is on the page.
        return new PlatformComponent() {
            @Override
            public void initialize(PlatformWindow window) {
            }

            @Override
            public void setBounds(int x, int y, int w, int h) {
            }

            @Override
            public void dispose() {
            }
        };
    }

    @Override
    protected PlatformComponent createLwPlatformComponent() {
        return createPlatformComponent();
    }

    @Override
    protected FileDialogPeer createFileDialogPeer(FileDialog target) {
        return new WasmFileDialogPeer(target);
    }

    // ---- cursor ----

    private final LWCursorManager cursors = new LWCursorManager() {
        private int shown = Cursor.DEFAULT_CURSOR;

        @Override
        protected Point getCursorPosition() {
            return new Point(mouse);
        }

        @Override
        protected synchronized void setCursor(Cursor cursor) {
            int type = cursor == null ? Cursor.DEFAULT_CURSOR : cursor.getType();
            if (type != shown) WasmDisplay.send(WasmDisplay.CURSOR, 0, type, 0, 0, 0, null);
            shown = type;
        }
    };

    @Override
    public LWCursorManager getCursorManager() {
        return cursors;
    }

    // ---- clipboard ----

    /** Text goes to the page's clipboard too; what the user pastes comes from it. */
    private static final class PageClipboard extends Clipboard {
        PageClipboard() {
            super("System");
        }

        @Override
        public void setContents(Transferable contents, ClipboardOwner owner) {
            super.setContents(contents, owner);
            if (contents == null || !contents.isDataFlavorSupported(DataFlavor.stringFlavor)) return;
            try {
                WasmDisplay.send(WasmDisplay.CLIPBOARD, 0, 0, 0, 0, 0,
                    (String) contents.getTransferData(DataFlavor.stringFlavor));
            } catch (Exception e) {
                // Then it is on this side's clipboard only.
            }
        }

        void fromPage(String text) {
            try {
                if (contents != null && contents.isDataFlavorSupported(DataFlavor.stringFlavor)
                    && text.equals(contents.getTransferData(DataFlavor.stringFlavor))) return;
            } catch (Exception e) {
                // Replaced below.
            }
            super.setContents(new StringSelection(text), null);
        }
    }

    @Override
    public Clipboard createPlatformClipboard() {
        return new PageClipboard();
    }

    @Override
    public DataTransferer getDataTransferer() {
        return null;
    }

    // ---- the screen ----

    @Override
    public int getScreenResolution() {
        return 96;
    }

    @Override
    public Insets getScreenInsets(GraphicsConfiguration config) {
        return new Insets(0, 0, 0, 0);
    }

    @Override
    public void beep() {
        WasmDisplay.send(WasmDisplay.BEEP, 0, 0, 0, 0, 0, null);
    }

    @Override
    protected RenderingHints getDesktopAAHints() {
        return new RenderingHints(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
    }

    /** For AWT's own components; Swing's have the colours of their look and feel. */
    @Override
    protected void loadSystemColors(int[] colors) {
        colors[SystemColor.TEXT] = 0xffffffff;
        colors[SystemColor.TEXT_HIGHLIGHT] = 0xffb8cfe5;
        colors[SystemColor.TEXT_HIGHLIGHT_TEXT] = 0xff000000;
        colors[SystemColor.CONTROL] = 0xffeeeeee;
        colors[SystemColor.MENU] = 0xffeeeeee;
    }

    @Override
    protected void initializeDesktopProperties() {
        desktopProperties.put("DnD.Autoscroll.cursorHysteresis", 10);
        desktopProperties.put("awt.multiClickInterval", 500);
        desktopProperties.put("awt.mouse.numButtons", 3);
        desktopProperties.put(DESKTOPFONTHINTS, getDesktopAAHints());
    }

    @Override
    public InputMethodDescriptor getInputMethodAdapterDescriptor() {
        return null; // the page composes characters
    }

    @Override
    public boolean isModalityTypeSupported(Dialog.ModalityType type) {
        return true;
    }

    @Override
    public boolean isModalExclusionTypeSupported(Dialog.ModalExclusionType type) {
        return type == null || type == Dialog.ModalExclusionType.NO_EXCLUDE;
    }

    @Override
    public boolean isWindowOpacitySupported() {
        return true;
    }

    @Override
    public boolean isWindowTranslucencySupported() {
        return true;
    }

    @Override
    public boolean isWindowShapingSupported() {
        return true;
    }

    @Override
    public Map<TextAttribute, ?> mapInputMethodHighlight(InputMethodHighlight highlight) {
        return Map.of();
    }

    // ---- what a page does not have ----

    @Override
    public boolean isTraySupported() {
        return false;
    }

    @Override
    public TrayIconPeer createTrayIcon(TrayIcon target) {
        throw new HeadlessException("no system tray");
    }

    @Override
    public SystemTrayPeer createSystemTray(SystemTray target) {
        // SystemTray.isSupported asks for one first.
        return null;
    }

    @Override
    public DesktopPeer createDesktopPeer(Desktop target) {
        throw new UnsupportedOperationException("no desktop");
    }

    @Override
    public TaskbarPeer createTaskbarPeer(Taskbar target) {
        throw new UnsupportedOperationException("no task bar");
    }

    @Override
    protected PlatformDropTarget createDropTarget(DropTarget target, Component component, LWComponentPeer<?, ?> peer) {
        // Nothing can be dropped, but setting a drop target is no error.
        return () -> { };
    }

    @Override
    public DragSourceContextPeer createDragSourceContextPeer(DragGestureEvent event) {
        throw new InvalidDnDOperationException("no drag and drop");
    }
}

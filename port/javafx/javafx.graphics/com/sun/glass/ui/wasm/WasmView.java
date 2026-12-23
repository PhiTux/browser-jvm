/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.glass.ui.wasm;

import java.util.Map;

import com.sun.glass.events.ViewEvent;
import com.sun.glass.ui.Pixels;
import com.sun.glass.ui.View;

/** What a window shows: all of it but the frame. */
final class WasmView extends View {
    private static long lastPtr;

    private WasmWindow window() {
        return (WasmWindow) getWindow();
    }

    @Override
    protected long _create(Map capabilities) {
        return ++lastPtr;
    }

    @Override
    protected boolean _close(long ptr) {
        return true;
    }

    @Override
    protected int _getX(long ptr) {
        return window() == null ? 0 : window().left;
    }

    @Override
    protected int _getY(long ptr) {
        return window() == null ? 0 : window().top;
    }

    @Override
    protected void _uploadPixels(long ptr, Pixels pixels) {
        if (window() != null) window().show(pixels);
    }

    @Override
    protected void _scheduleRepaint(long ptr) {
        notifyRepaint(0, 0, getWidth(), getHeight());
    }

    @Override
    protected boolean _enterFullscreen(long ptr, boolean animate, boolean keepRatio, boolean hideCursor) {
        if (window() == null) return false;
        window().setFullscreen(true);
        notifyView(ViewEvent.FULLSCREEN_ENTER);
        return true;
    }

    @Override
    protected void _exitFullscreen(long ptr, boolean animate) {
        if (window() != null) window().setFullscreen(false);
        notifyView(ViewEvent.FULLSCREEN_EXIT);
    }

    @Override
    protected void _setParent(long ptr, long parentPtr) {
    }

    @Override
    protected void _enableInputMethodEvents(long ptr, boolean enable) {
        // The page composes characters.
    }

    @Override
    protected long _getNativeView(long ptr) {
        return ptr;
    }

    @Override
    protected void _begin(long ptr) {
    }

    @Override
    protected void _end(long ptr) {
    }

    @Override
    protected long _getNativeFrameBuffer(long ptr) {
        return 0;
    }

    // ---- for WasmApplication and WasmWindow ----

    @Override
    protected void notifyView(int type) {
        super.notifyView(type);
    }

    @Override
    protected void notifyResize(int width, int height) {
        super.notifyResize(width, height);
    }

    @Override
    protected void notifyMouse(int type, int button, int x, int y, int xAbs, int yAbs, int modifiers,
                               boolean isPopupTrigger, boolean isSynthesized) {
        super.notifyMouse(type, button, x, y, xAbs, yAbs, modifiers, isPopupTrigger, isSynthesized);
    }

    @Override
    protected void notifyMenu(int x, int y, int xAbs, int yAbs, boolean isKeyboardTrigger) {
        super.notifyMenu(x, y, xAbs, yAbs, isKeyboardTrigger);
    }

    @Override
    protected void notifyScroll(int x, int y, int xAbs, int yAbs, double deltaX, double deltaY, int modifiers,
                                int lines, int chars, int defaultLines, int defaultChars,
                                double xMultiplier, double yMultiplier) {
        super.notifyScroll(x, y, xAbs, yAbs, deltaX, deltaY, modifiers, lines, chars, defaultLines, defaultChars,
            xMultiplier, yMultiplier);
    }

    @Override
    protected void notifyKey(int type, int keyCode, char[] keyChars, int modifiers) {
        super.notifyKey(type, keyCode, keyChars, modifiers);
    }

    @Override
    protected int notifyDragEnter(int x, int y, int xAbs, int yAbs, int action) {
        return super.notifyDragEnter(x, y, xAbs, yAbs, action);
    }

    @Override
    protected int notifyDragOver(int x, int y, int xAbs, int yAbs, int action) {
        return super.notifyDragOver(x, y, xAbs, yAbs, action);
    }

    @Override
    protected void notifyDragLeave() {
        super.notifyDragLeave();
    }

    @Override
    protected int notifyDragDrop(int x, int y, int xAbs, int yAbs, int action) {
        return super.notifyDragDrop(x, y, xAbs, yAbs, action);
    }
}

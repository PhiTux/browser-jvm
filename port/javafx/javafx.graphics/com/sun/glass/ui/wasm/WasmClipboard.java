/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.glass.ui.wasm;

import java.util.HashMap;

import com.sun.glass.ui.Clipboard;
import com.sun.glass.ui.SystemClipboard;

import sun.awt.wasm.WasmDisplay;

/** Text goes to the page's clipboard too; what the user pastes comes from it. */
final class WasmClipboard extends SystemClipboard {
    private static final String[] NONE = {}, TEXT = {Clipboard.TEXT_TYPE};
    private static WasmClipboard current;
    /** What the page had when the user pasted, unless it is what this program copied. */
    private static String fromPage;

    WasmClipboard() {
        super(Clipboard.SYSTEM);
        current = this;
    }

    static void pasted(String text) {
        if (current != null && text.equals(current.getLocalData(TEXT_TYPE))) return;
        fromPage = text;
        if (current != null) current.contentChanged();
    }

    @Override
    protected boolean isOwner() {
        return fromPage == null;
    }

    @Override
    protected void pushToSystem(HashMap<String, Object> data, int supportedActions) {
        fromPage = null;
        if (getLocalData(TEXT_TYPE) instanceof String text) {
            WasmDisplay.send(WasmDisplay.CLIPBOARD, 0, 0, 0, 0, 0, text);
        }
    }

    @Override
    protected void pushTargetActionToSystem(int action) {
    }

    @Override
    protected Object popFromSystem(String mimeType) {
        return TEXT_TYPE.equals(mimeType) ? fromPage : null;
    }

    @Override
    protected int supportedSourceActionsFromSystem() {
        return ACTION_COPY;
    }

    @Override
    protected String[] mimesFromSystem() {
        return fromPage == null ? NONE : TEXT;
    }
}

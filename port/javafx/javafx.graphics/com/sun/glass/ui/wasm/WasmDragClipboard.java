/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.glass.ui.wasm;

import java.util.HashMap;

import com.sun.glass.ui.Application;
import com.sun.glass.ui.Clipboard;
import com.sun.glass.ui.SystemClipboard;

/** What is dragged, from one place in the program to another. */
final class WasmDragClipboard extends SystemClipboard {

    WasmDragClipboard() {
        super(Clipboard.DND);
    }

    @Override
    protected boolean isOwner() {
        return true;
    }

    /** Returns when the user has dropped it. */
    @Override
    protected void pushToSystem(HashMap<String, Object> data, int supportedActions) {
        actionPerformed(((WasmApplication) Application.GetApplication()).drag(supportedActions));
    }

    @Override
    protected void pushTargetActionToSystem(int action) {
    }

    @Override
    protected Object popFromSystem(String mimeType) {
        return null;
    }

    @Override
    protected int supportedSourceActionsFromSystem() {
        return ACTION_NONE;
    }

    @Override
    protected String[] mimesFromSystem() {
        return new String[0];
    }
}

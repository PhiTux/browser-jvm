/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.glass.ui.wasm;

import com.sun.glass.ui.Application;
import com.sun.glass.ui.Clipboard;
import com.sun.glass.ui.Menu;
import com.sun.glass.ui.MenuBar;
import com.sun.glass.ui.MenuItem;
import com.sun.glass.ui.PlatformFactory;
import com.sun.glass.ui.delegate.ClipboardDelegate;
import com.sun.glass.ui.delegate.MenuBarDelegate;
import com.sun.glass.ui.delegate.MenuDelegate;
import com.sun.glass.ui.delegate.MenuItemDelegate;

import sun.awt.wasm.WasmDisplay;

public final class WasmPlatformFactory extends PlatformFactory {

    @Override
    public Application createApplication() {
        if (!WasmDisplay.isAvailable()) {
            throw new UnsupportedOperationException("This host shows no windows, which JavaFX requires");
        }
        return new WasmApplication();
    }

    @Override
    public ClipboardDelegate createClipboardDelegate() {
        return (name) -> switch (name) {
            case Clipboard.SYSTEM -> new WasmClipboard();
            case Clipboard.DND -> new WasmDragClipboard();
            default -> null; // then it is one within the program
        };
    }

    // There is no system menu: menu bars are in their windows.

    @Override
    public MenuBarDelegate createMenuBarDelegate(MenuBar menubar) {
        throw new UnsupportedOperationException();
    }

    @Override
    public MenuDelegate createMenuDelegate(Menu menu) {
        throw new UnsupportedOperationException();
    }

    @Override
    public MenuItemDelegate createMenuItemDelegate(MenuItem menuItem) {
        throw new UnsupportedOperationException();
    }
}

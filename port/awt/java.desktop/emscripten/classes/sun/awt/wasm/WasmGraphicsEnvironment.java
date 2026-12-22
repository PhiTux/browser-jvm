/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package sun.awt.wasm;

import java.awt.GraphicsDevice;

import sun.java2d.SunGraphicsEnvironment;

/** One screen: the part of the page that holds the windows. */
public final class WasmGraphicsEnvironment extends SunGraphicsEnvironment {

    @Override
    protected int getNumScreens() {
        return 1;
    }

    @Override
    protected GraphicsDevice makeScreenDevice(int screen) {
        return new WasmGraphicsDevice();
    }

    @Override
    public boolean isDisplayLocal() {
        return true;
    }

    /** The page gave the windows more or less room. */
    void screenChanged(int width, int height) {
        ((WasmGraphicsDevice) getDefaultScreenDevice()).setSize(width, height);
        // Not displayChanged(), which would make new devices.
        displayChanger.notifyListeners();
    }
}

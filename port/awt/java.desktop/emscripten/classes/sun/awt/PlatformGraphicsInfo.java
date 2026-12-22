/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package sun.awt;

import java.awt.GraphicsEnvironment;
import java.awt.Toolkit;

import sun.awt.wasm.WasmDisplay;
import sun.awt.wasm.WasmGraphicsEnvironment;
import sun.awt.wasm.WasmToolkit;

public final class PlatformGraphicsInfo {

    public static GraphicsEnvironment createGE() {
        return new WasmGraphicsEnvironment();
    }

    public static Toolkit createToolkit() {
        return new WasmToolkit();
    }

    /** Headless unless the host shows windows, which Node does not. */
    public static boolean getDefaultHeadlessProperty() {
        return !WasmDisplay.isAvailable();
    }

    public static String getDefaultHeadlessMessage() {
        return "\nThis host shows no windows, but the program performed an operation which requires one.";
    }
}

/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package sun.font;

import sun.awt.wasm.WasmFontManager;

final class PlatformFontInfo {

    /** Only for {@code FontManagerFactory.getInstance()}. */
    static FontManager createFontManager() {
        return new WasmFontManager();
    }
}

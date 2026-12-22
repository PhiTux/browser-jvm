/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package sun.awt.wasm;

import java.io.File;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;

import sun.awt.FontConfiguration;
import sun.font.SunFontManager;

/** The fonts in the JDK's lib/fonts, mapped by its lib/fontconfig.properties. */
public final class WasmFontManager extends SunFontManager {

    @Override
    protected String getFontPath(boolean noType1Fonts) {
        return jreFontDirName;
    }

    @Override
    protected String[] getDefaultPlatformFont() {
        return new String[] {"DejaVu Sans", jreFontDirName + File.separator + "DejaVuSans.ttf"};
    }

    @Override
    protected FontConfiguration createFontConfiguration() {
        Configuration config = new Configuration(this);
        config.init();
        return config;
    }

    @Override
    public FontConfiguration createFontConfiguration(boolean preferLocaleFonts, boolean preferPropFonts) {
        return new Configuration(this, preferLocaleFonts, preferPropFonts);
    }

    private static final class Configuration extends FontConfiguration {
        private static final String PREFIX = "$JRE_LIB_FONTS";

        Configuration(SunFontManager fm) {
            super(fm);
        }

        Configuration(SunFontManager fm, boolean preferLocaleFonts, boolean preferPropFonts) {
            super(fm, preferLocaleFonts, preferPropFonts);
        }

        @Override
        protected void initReorderMap() {
            reorderMap = new HashMap<>();
        }

        @Override
        protected String mapFileName(String fileName) {
            return fileName != null && fileName.startsWith(PREFIX)
                ? jreFontDirName + fileName.substring(PREFIX.length()) : fileName;
        }

        @Override
        public String getFallbackFamilyName(String fontName, String defaultFallback) {
            String name = getCompatibilityFamilyName(fontName);
            return name != null ? name : defaultFallback;
        }

        @Override
        protected String getEncoding(String awtFontName, String characterSubsetName) {
            return "default";
        }

        @Override
        protected Charset getDefaultFontCharset(String fontName) {
            return StandardCharsets.ISO_8859_1;
        }

        @Override
        protected String getFaceNameFromComponentFontName(String componentFontName) {
            return null;
        }

        @Override
        protected String getFileNameFromComponentFontName(String componentFontName) {
            return getFileNameFromPlatformName(componentFontName);
        }
    }
}

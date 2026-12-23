/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.javafx.font;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;

/** The fonts that come with the JDK, in lib/fonts. Italics are made of the upright ones. */
public final class WasmFonts {
    /** At the end of a full name, and of a file name, where it stands for a slanted font. */
    public static final String OBLIQUE = " Oblique";
    /** About twelve degrees. */
    public static final float SLANT = 0.2125f;

    /** What the families are for; the first also has what the others lack. */
    private static final String[] LOGICAL = {"sans", "monospace", "serif"},
        FAMILIES = {"DejaVu Sans", "DejaVu Sans Mono", "DejaVu Serif"},
        FILES = {"DejaVuSans", "DejaVuSansMono", "DejaVuSerif"};

    private WasmFonts() {
    }

    public static boolean isOblique(String file) {
        return file != null && file.endsWith(OBLIQUE);
    }

    /** The file to open. */
    public static String file(String file) {
        return isOblique(file) ? file.substring(0, file.length() - OBLIQUE.length()) : file;
    }

    /** Style: 1 bold, 2 italic, 3 both. */
    private static FontConfigManager.FontConfigFont font(int family, int style) {
        boolean bold = (style & 1) != 0, italic = (style & 2) != 0;
        FontConfigManager.FontConfigFont font = new FontConfigManager.FontConfigFont();
        font.familyName = FAMILIES[family];
        font.fullName = FAMILIES[family] + (bold ? " Bold" : "") + (italic ? OBLIQUE : "");
        font.fontFile = new File(System.getProperty("java.home"), "lib/fonts/" + FILES[family]
            + (bold ? "-Bold" : "") + ".ttf").getPath() + (italic ? OBLIQUE : "");
        return font;
    }

    static void initLogicalFonts(FontConfigManager.FcCompFont[] fonts) {
        for (FontConfigManager.FcCompFont f : fonts) {
            for (int i = 0; i < LOGICAL.length; i++) if (f.fcFamily.equals(LOGICAL[i])) f.firstFont = font(i, f.style);
            f.allFonts = f.fcFamily.equals(LOGICAL[0]) ? new FontConfigManager.FontConfigFont[] {f.firstFont}
                : new FontConfigManager.FontConfigFont[] {f.firstFont, font(0, f.style)};
        }
    }

    static void populateMaps(HashMap<String, String> fontToFile, HashMap<String, String> fontToFamily,
                             HashMap<String, ArrayList<String>> familyToFonts) {
        for (int i = 0; i < FAMILIES.length; i++) {
            ArrayList<String> names = new ArrayList<>();
            for (int style = 0; style < 4; style++) {
                FontConfigManager.FontConfigFont font = font(i, style);
                String key = font.fullName.toLowerCase(Locale.ENGLISH);
                fontToFile.put(key, font.fontFile);
                fontToFamily.put(key, font.familyName);
                names.add(font.fullName);
            }
            familyToFonts.put(FAMILIES[i].toLowerCase(Locale.ENGLISH), names);
        }
    }
}

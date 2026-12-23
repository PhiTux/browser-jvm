/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.javafx.font.freetype;

import com.sun.javafx.font.CharToGlyphMapper;
import com.sun.javafx.font.FontResource;
import com.sun.javafx.font.FontStrike;
import com.sun.javafx.font.PGFont;
import com.sun.javafx.text.GlyphLayout;
import com.sun.javafx.text.GlyphLayoutManager;
import com.sun.javafx.text.TextRun;

/**
 * Places the glyphs of what JavaFX calls complex text one after the other,
 * from right to left where the script goes that way. There is no shaping
 * library here, so letters that change their form next to others, as in
 * Arabic, do not.
 */
final class WasmGlyphLayout extends GlyphLayout {
    private static final String MIRRORED = "()[]{}<>\u00ab\u00bb\u2039\u203a";

    @Override
    public void layout(TextRun run, PGFont font, FontStrike strike, char[] text) {
        FontResource resource = font.getFontResource();
        CharToGlyphMapper mapper = resource.getGlyphMapper();
        int start = run.getStart(), length = run.getLength();
        boolean rightToLeft = (run.getLevel() & 1) != 0;
        int[] glyphs = new int[length], indices = new int[length];
        float[] positions = new float[2 * length + 2];
        int count = 0;
        float x = 0;
        for (int i = rightToLeft ? length : 0; rightToLeft ? i > 0 : i < length; ) {
            int c;
            if (rightToLeft) {
                c = Character.codePointBefore(text, start + i, start);
                i -= Character.charCount(c);
                int m = MIRRORED.indexOf(c);
                if (m >= 0) c = MIRRORED.charAt(m ^ 1);
                indices[count] = i;
            } else {
                c = Character.codePointAt(text, start + i, start + length);
                indices[count] = i;
                i += Character.charCount(c);
            }
            glyphs[count] = mapper.charToGlyph(c);
            x += resource.getAdvance(glyphs[count], font.getSize());
            positions[2 * ++count] = x;
        }
        run.shape(count, glyphs, positions, indices);
    }

    @Override
    public void dispose() {
        GlyphLayoutManager.dispose(this);
    }
}

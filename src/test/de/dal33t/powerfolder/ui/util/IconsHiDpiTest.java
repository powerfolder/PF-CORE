/*
 * Copyright 2004 - 2024 Christian Sprajc. All rights reserved.
 * Copyright 2024 - 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
 *
 * This file is part of PowerFolder.
 *
 * PowerFolder is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation.
 *
 * PowerFolder is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with PowerFolder. If not, see <http://www.gnu.org/licenses/>.
 */
package de.dal33t.powerfolder.ui.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.awt.image.MultiResolutionImage;

import javax.swing.Icon;
import javax.swing.ImageIcon;

import org.junit.jupiter.api.Test;

/**
 * PFC-3291: icons stay sharp on scaled displays - glyphs drawn per scale, other bitmaps smoothly scaled.
 */
public class IconsHiDpiTest {

    @Test
    public void testBitmapGetsSmoothVariantInItsSize() {
        Icon icon = Icons.smoothHiDpiIcon(new ImageIcon(checker(16)));
        assertEquals(16, icon.getIconWidth());
        assertEquals(16, icon.getIconHeight());
        BufferedImage at150 = variant(icon, 24);
        assertEquals(24, at150.getWidth());
        assertTrue(hasPartialAlpha(at150) || hasMixedColour(at150), "150 % variant is interpolated, not doubled");
    }

    @Test
    public void testLargeBitmapStaysUnchanged() {
        ImageIcon large = new ImageIcon(checker(64));
        assertSame(large, Icons.smoothHiDpiIcon(large));
    }

    @Test
    public void testMultiResolutionIconStaysUnchanged() {
        ImageIcon once = (ImageIcon) Icons.smoothHiDpiIcon(new ImageIcon(checker(16)));
        assertSame(once, Icons.smoothHiDpiIcon(once));
    }

    @Test
    public void testWarningIsDrawnPerScaleWithTheSymbolCutOut() {
        Icon warning = Icons.vectorGlyphIcon("Warning.png", 24, 24);
        assertEquals(24, warning.getIconWidth());
        BufferedImage at150 = variant(warning, 36);
        assertEquals(36, at150.getWidth());
        assertTrue(alpha(at150, 7, 18) > 200, "disc is filled left of the symbol");
        assertEquals(0, alpha(at150, 18, 14), "exclamation bar is cut out");
        assertEquals(0, alpha(at150, 18, 26), "exclamation dot is cut out");
        assertTrue(hasPartialAlpha(at150), "edges are antialiased");
    }

    @Test
    public void testInformationIsARingWithTheSymbol() {
        BufferedImage at200 = variant(Icons.vectorGlyphIcon("information.png", 24, 24), 48);
        assertTrue(alpha(at200, 24, 4) > 200, "ring on top");
        assertEquals(0, alpha(at200, 12, 24), "inside the ring stays clear");
        assertTrue(alpha(at200, 24, 30) > 200, "the i stem is drawn");
    }

    @Test
    public void testFolderIsDrawnAndOtherBitmapsAreNot() {
        assertInstanceOf(MultiResolutionImage.class,
            ((ImageIcon) Icons.vectorGlyphIcon("Folder.png", 24, 24)).getImage());
        assertNull(Icons.vectorGlyphIcon("Directory.png", 16, 16));
        assertNull(Icons.vectorGlyphIcon(null, 16, 16), "skinned or overridden artwork is kept");
    }

    @Test
    public void testFolderPanelGlyphsAreDrawnPerScale() {
        BufferedImage sync = variant(Icons.vectorGlyphIcon("StartSync.png", 24, 24), 48);
        assertTrue(alpha(sync, 24, 2) > 200, "sync: outer ring on top");
        assertEquals(0, alpha(sync, 24, 24), "sync: centre stays clear");
        assertTrue(hasPartialAlpha(sync), "sync: edges are antialiased");

        BufferedImage files = variant(Icons.vectorGlyphIcon("Files.png", 24, 24), 36);
        assertTrue(alpha(files, 6, 18) > 200, "files: left edge of the page");
        assertTrue(alpha(files, 22, 18) > 200, "files: first text line");
        assertEquals(0, alpha(files, 22, 21), "files: clear between the text lines");

        BufferedImage invite = variant(Icons.vectorGlyphIcon("Invite.png", 24, 24), 48);
        assertTrue(alpha(invite, 35, 12) > 200, "invite: the plus is drawn");
        assertEquals(0, alpha(invite, 15, 15), "invite: inside of the head stays clear");
    }

    @Test
    public void testBundledWarningIconIsTheVectorGlyph() {
        Icon warning = Icons.getIconById(Icons.WARNING);
        assertEquals(24, warning.getIconWidth());
        assertEquals(0, alpha(variant(warning, 36), 18, 14), "drawn per scale, symbol cut out");
    }

    @Test
    public void testGlyphIsWhiteInDarkMode() {
        Icons.setDarkMode(true);
        try {
            BufferedImage at150 = variant(Icons.vectorGlyphIcon("Warning.png", 24, 24), 36);
            assertEquals(0xFFFFFF, at150.getRGB(7, 18) & 0xFFFFFF);
        } finally {
            Icons.setDarkMode(false);
        }
    }

    @Test
    public void testGrayAndRedKeepEveryResolution() {
        Icon warning = Icons.vectorGlyphIcon("Warning.png", 24, 24);
        for (Icon recolored : new Icon[] {Icons.getGrayIcon(warning), Icons.convertToRed(warning)}) {
            assertEquals(24, recolored.getIconWidth());
            BufferedImage at150 = variant(recolored, 36);
            assertEquals(36, at150.getWidth());
            assertTrue(hasPartialAlpha(at150), "antialiased edges kept");
        }
    }

    @Test
    public void testGrayOfPlainBitmapIsSmooth() {
        Icon gray = Icons.getGrayIcon(new ImageIcon(checker(16)));
        assertEquals(24, variant(gray, 24).getWidth());
    }

    @Test
    public void testUnloadedIconStaysUnchanged() {
        ImageIcon broken = new ImageIcon(new byte[0]);
        assertSame(broken, Icons.smoothHiDpiIcon(broken));
    }

    private static BufferedImage variant(Icon icon, int px) {
        Image image = ((ImageIcon) icon).getImage();
        assertInstanceOf(MultiResolutionImage.class, image);
        return (BufferedImage) ((MultiResolutionImage) image).getResolutionVariant(px, px);
    }

    private static BufferedImage checker(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                g.setColor((x + y) % 2 == 0 ? Color.BLACK : Color.WHITE);
                g.fillRect(x, y, 1, 1);
            }
        }
        g.dispose();
        return img;
    }

    private static int alpha(BufferedImage img, int x, int y) {
        return img.getRGB(x, y) >>> 24;
    }

    private static boolean hasPartialAlpha(BufferedImage img) {
        for (int y = 0; y < img.getHeight(); y++) {
            for (int x = 0; x < img.getWidth(); x++) {
                int a = alpha(img, x, y);
                if (a > 0 && a < 255) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasMixedColour(BufferedImage img) {
        for (int y = 0; y < img.getHeight(); y++) {
            for (int x = 0; x < img.getWidth(); x++) {
                int r = (img.getRGB(x, y) >> 16) & 0xFF;
                if (r > 20 && r < 235) {
                    return true;
                }
            }
        }
        return false;
    }
}

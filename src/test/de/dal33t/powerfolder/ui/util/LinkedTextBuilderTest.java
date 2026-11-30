package de.dal33t.powerfolder.ui.util;

import org.junit.jupiter.api.Test;

import javax.swing.JLabel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** PF-1968: long dialog text lines wrap at a readable width, their text never turns into HTML. */
public class LinkedTextBuilderTest {

    private static final String LONG = "Der Folder wird noch synchronisiert. Ein unvollstaendiger Tresor laesst sich "
        + "eventuell nicht zuverlaessig oeffnen. Trotzdem entsperren?";

    @Test
    public void testShortLineStaysPlain() {
        JLabel label = LinkedTextBuilder.textLabel("Kurz.");
        assertEquals("Kurz.", label.getText());
    }

    @Test
    public void testLongLineWrapsAtTextWidth() {
        JLabel label = LinkedTextBuilder.textLabel(LONG);
        assertTrue(label.getText().startsWith("<html><body style='width: " + LinkedTextBuilder.TEXT_WIDTH + "pt'>"),
            label.getText());
        assertTrue(label.getText().contains(LONG));
        assertTrue(label.getPreferredSize().height > new JLabel(LONG).getPreferredSize().height, "More than one line");
        assertTrue(label.getPreferredSize().width <= LinkedTextBuilder.TEXT_WIDTH, "Wraps at the text width");
        assertEquals(LONG, label.getAccessibleContext().getAccessibleName(), "Screen readers get the sentence");
    }

    @Test
    public void testLongLineWithoutBlanksWraps() {
        // Two text widths of the sentence: its glyphs are as wide as the fonts of the system make them
        String sentence = "文件夹仍在同步中。";
        int sentenceWidth = Math.max(1, new JLabel(sentence).getPreferredSize().width);
        String noBlanks = sentence.repeat(2 * LinkedTextBuilder.TEXT_WIDTH / sentenceWidth + 1);
        JLabel label = LinkedTextBuilder.textLabel(noBlanks);
        assertTrue(label.getText().startsWith("<html>"), label.getText());
        int oneLine = new JLabel(noBlanks).getPreferredSize().height;
        assertTrue(label.getPreferredSize().height > oneLine, "More than one line");
        assertTrue(label.getPreferredSize().width <= LinkedTextBuilder.TEXT_WIDTH, "Wraps at the text width");
    }

    @Test
    public void testTextNeverBecomesHtml() {
        String text = "Folder <html><img src='http://example.invalid/x'> " + LONG;
        JLabel label = LinkedTextBuilder.textLabel(text);
        assertFalse(label.getText().contains("<img"), label.getText());
        assertTrue(label.getText().contains("&lt;html&gt;&lt;img src='http://example.invalid/x'&gt;"));
    }

    @Test
    public void testHtmlLineIsKept() {
        String html = "<html>" + LONG + "</html>";
        assertEquals(html, LinkedTextBuilder.textLabel(html).getText());
    }
}

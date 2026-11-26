package jwf;

import com.jgoodies.forms.builder.ButtonBarBuilder;
import com.jgoodies.forms.factories.Borders;
import com.jgoodies.forms.factories.ButtonBarFactory;
import de.dal33t.powerfolder.Constants;
import de.dal33t.powerfolder.ui.util.CursorUtils;
import de.dal33t.powerfolder.ui.util.Icons;
import de.dal33t.powerfolder.ui.wizard.WizardContextAttributes;
import de.dal33t.powerfolder.util.BrowserLauncher;
import de.dal33t.powerfolder.util.os.OSUtil;

import javax.swing.*;
import java.awt.*;
import java.awt.event.*;
import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.Stack;

/**
 * This class controls a wizard.
 * <p>
 * Add it to a frame or any other container then call start with your initial
 * wizard panel.
 * <p>
 * Listeners can also be added to trap when the wizard finishes and when the
 * wizard is cancelled.
 *
 * @author Christopher Brind
 */
public class Wizard extends JPanel implements ActionListener {

    // Wizard sizes
    public static final Dimension WIZARD_WINDOW_SIZE = new Dimension(500, 375);
    public static final Dimension WIZARD_MAC_WINDOW_SIZE = new Dimension(600, 450);

    public static final String BACK_I18N = "BACK_I18N";
    public static final String NEXT_I18N = "NEXT_I18N";
    public static final String FINISH_I18N = "FINISH_I18N";
    public static final String CANCEL_I18N = "CANCEL_I18N";
    public static final String HELP_I18N = "HELP_I18N";
    public static final String BACK_I18N_DESCRIPTION = "BACK_I18N_DESCRIPTION";
    public static final String NEXT_I18N_DESCRIPTION = "NEXT_I18N_DESCRIPTION";
    public static final String FINISH_I18N_DESCRIPTION = "FINISH_I18N_DESCRIPTION";
    public static final String CANCEL_I18N_DESCRIPTION = "CANCEL_I18N_DESCRIPTION";
    public static final String HELP_I18N_DESCRIPTION = "HELP_I18N_DESCRIPTION";

    private final JButton backButton = new JButton("< Back");
    private final JButton nextButton = new JButton("Next >");
    private final JButton finishButton = new JButton("Finish");
    private final JButton cancelButton = new JButton("Cancel");
    private final JButton helpButton = new JButton("Help");
    private final JLabel poweredByLabel;

    private final Set<WizardListener> listeners = new HashSet<WizardListener>();

    private Stack<WizardPanel> previous;
    private WizardPanel current;
    private WizardContext ctx;

    /** Creates a new wizard. */
    public Wizard() {
        Icon poweredByIcon = Icons.getIconById(Icons.POWERED_BY);
        if (poweredByIcon != null) {
            poweredByLabel = new JLabel(poweredByIcon);
            poweredByLabel.setCursor(new Cursor(Cursor.HAND_CURSOR));
            poweredByLabel.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    try {
                        BrowserLauncher.openURL(Constants.POWERFOLDER_HOMEPAGE);
                    } catch (IOException e1) {
                        // Ignore.
                    }
                }});
            poweredByLabel.setVisible(false);
        } else {
            poweredByLabel = null;
        }
        init();
    }

    private void init() {
        ctx = new WizardContext();

        nextButton.addActionListener(this);
        backButton.addActionListener(this);
        finishButton.addActionListener(this);
        cancelButton.addActionListener(this);
        helpButton.addActionListener(this);

        nextButton.setEnabled(false);
        backButton.setEnabled(false);
        finishButton.setEnabled(false);
        cancelButton.setEnabled(false);
        helpButton.setEnabled(false);

        setLayout(new BorderLayout());

        ButtonBarBuilder barBuilder = ButtonBarBuilder
            .createLeftToRightBuilder();
        barBuilder.addGridded(backButton);
        barBuilder.addRelatedGap();
        barBuilder.addGridded(nextButton);
        barBuilder.addUnrelatedGap();
        barBuilder.addGridded(cancelButton);
        //barBuilder.addRelatedGap();
        //barBuilder.addGridded(finishButton);

        JComponent navButtons = barBuilder.getPanel();
        navButtons.setOpaque(false);
        JComponent helpButtons = ButtonBarFactory.buildCenteredBar(helpButton);
        helpButtons.setOpaque(false);

        navButtons.setBorder(Borders.DLU2_BORDER);
        helpButtons.setBorder(Borders.DLU2_BORDER);

        JPanel buttons = new JPanel();
        buttons.setOpaque(false);
        buttons.setLayout(new BorderLayout());
        // buttons.add(new JSeparator(), BorderLayout.NORTH);
        buttons.add(helpButtons, BorderLayout.WEST);
        if (poweredByLabel != null) {
            buttons.add(poweredByLabel,  BorderLayout.WEST);
            int h = Math.max(buttons.getPreferredSize().height, poweredByLabel.getPreferredSize().height);
            buttons.setPreferredSize(new Dimension(buttons.getPreferredSize().width, h));
        }
        buttons.add(navButtons, BorderLayout.EAST);

        // buttons

        add(buttons, BorderLayout.SOUTH);

        setMinimumSize(OSUtil.isMacOS() ? WIZARD_MAC_WINDOW_SIZE : WIZARD_WINDOW_SIZE);
    }

    /**
     * PF-1968: the wizard size, or more where a page needs it (expert mode fields, long translations, large fonts) -
     * a fixed size cut off the fields and buttons on both sides. Never more than the screen.
     */
    @Override
    public Dimension getPreferredSize() {
        Dimension size = getMinimumSize();
        Dimension needed = super.getPreferredSize();
        int width = Math.max(size.width, needed.width);
        int height = Math.max(size.height, needed.height);
        Rectangle screen = usableScreen(getGraphicsConfiguration());
        if (screen != null) {
            width = Math.min(width, screen.width);
            height = Math.min(height, screen.height);
        }
        return new Dimension(width, height);
    }

    /**
     * PF-1968: the page may need more room than the window has - it was packed before its first page, or for a
     * smaller one. The window grows around the page, inside the screen; it never shrinks.
     */
    private void fitWindowToPanel() {
        Window window = SwingUtilities.getWindowAncestor(this);
        if (window == null || !window.isDisplayable() || getWidth() <= 0) {
            return;
        }
        Dimension needed = getPreferredSize();
        int width = Math.max(window.getWidth(), needed.width + window.getWidth() - getWidth());
        int height = Math.max(window.getHeight(), needed.height + window.getHeight() - getHeight());
        if (width == window.getWidth() && height == window.getHeight()) {
            return;
        }
        Rectangle screen = usableScreen(window.getGraphicsConfiguration());
        width = Math.min(width, screen.width);
        height = Math.min(height, screen.height);
        int x = window.getX() - (width - window.getWidth()) / 2;
        x = Math.max(screen.x, Math.min(x, screen.x + screen.width - width));
        int y = Math.max(screen.y, Math.min(window.getY(), screen.y + screen.height - height));
        window.setBounds(x, y, width, height);
    }

    /** @return the screen without taskbar or dock, {@code null} without a screen */
    private static Rectangle usableScreen(GraphicsConfiguration gc) {
        if (gc == null) {
            return null;
        }
        Rectangle screen = gc.getBounds();
        Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        return new Rectangle(screen.x + insets.left, screen.y + insets.top, screen.width - insets.left - insets.right,
            screen.height - insets.top - insets.bottom);
    }

    /*
     * Sets a map of labels for changing the labels of the wizard buttons The
     * keys are the I18N constants of the Wizard class @param map A Map object
     * containing 5 key-value elements
     */
    public void setI18NMap(Map<String, String> map) {
        if (!map.isEmpty()) {

            nextButton.setText(map.get(NEXT_I18N));
            nextButton.setToolTipText(map.get(NEXT_I18N_DESCRIPTION));
            nextButton.setIcon(Icons.getIconById(Icons.ARROW_RIGHT));
            nextButton.setHorizontalTextPosition(SwingConstants.LEFT);
            nextButton.setActionCommand("Next >");

            backButton.setText(map.get(BACK_I18N));
            backButton.setToolTipText(map.get(BACK_I18N_DESCRIPTION));
            backButton.setIcon(Icons.getIconById(Icons.ARROW_LEFT));
            backButton.setActionCommand("< Back");

            finishButton.setText(map.get(FINISH_I18N));
            finishButton.setToolTipText(map.get(FINISH_I18N_DESCRIPTION));
            finishButton.setMinimumSize(nextButton.getMinimumSize());
            finishButton.setMaximumSize(nextButton.getMaximumSize());
            finishButton.setPreferredSize(nextButton.getPreferredSize());
            finishButton.setActionCommand("Finish");

            cancelButton.setText(map.get(CANCEL_I18N));
            cancelButton.setToolTipText(map.get(CANCEL_I18N_DESCRIPTION));
            cancelButton.setActionCommand("Cancel");
            cancelButton.setMinimumSize(nextButton.getMinimumSize());
            cancelButton.setMaximumSize(nextButton.getMaximumSize());
            cancelButton.setPreferredSize(nextButton.getPreferredSize());

            helpButton.setText(map.get(HELP_I18N));
            helpButton.setToolTipText(map.get(HELP_I18N_DESCRIPTION));
            helpButton.setActionCommand("Help");
        }
    }

    /**
     * Add a listener to this wizard.
     *
     * @param listener
     *            a WizardListener object
     */
    public void addWizardListener(WizardListener listener) {
        listeners.add(listener);
    }

    /**
     * Remove a listener from this wizard.
     *
     * @param listener
     *            a WizardListener object
     */
    public void removeWizardListener(WizardListener listener) {
        listeners.remove(listener);
    }

    /** Start this wizard with this panel. */
    public void start(WizardPanel wp, boolean resetContext) {
        previous = new Stack<WizardPanel>();
        if (resetContext) {
            ctx = new WizardContext();
        }
        ctx.setAttribute(WizardContextAttributes.WIZARD_ATTRIBUTE, this);
        wp.setWizardContext(ctx);
        setPanel(wp);
        updateButtons();
        setupMenu();
    }

    /**
     * Hide a menu so that it responds to accelerator keys of actions.
     */
    private void setupMenu() {
        JMenuBar mb = new MyJMenuBar();
        add(mb, BorderLayout.NORTH);
        Action helpAction = new MyHelpAction();
        mb.add(new JMenuItem(helpAction));
    }

    /**
     * @return the currently active context.
     */
    public WizardContext getContext() {
        return ctx;
    }

    /**
     * Handle's button presses. param ae an ActionEvent object
     */
    public void actionPerformed(ActionEvent e) {

        String ac = e.getActionCommand();
        if ("< Back".equals(ac)) {
            back();
        } else if ("Next >".equals(ac)) {
            next();
        } else if ("Finish".equals(ac)) {
            finish();
        } else if ("Cancel".equals(ac)) {
            cancel();
        } else if ("Help".equals(ac)) {
            help();
        }

    }

    private void setPanel(WizardPanel wp) {
        if (null != current) {
            remove(current);
        }

        current = wp;
        if (null == current) {
            current = new NullWizardPanel();
        }
        add(current, BorderLayout.CENTER);

        for (WizardListener listener : listeners) {
            listener.wizardPanelChanged(this);
        }
        setVisible(true);
        revalidate();
        updateUI();
        current.display();
        fitWindowToPanel();
    }

    void updateButtons() {
        enableButton(cancelButton, current.canCancel());
        enableButton(helpButton, current.hasHelp());
        boolean backEnabled = !previous.isEmpty()
            && previous.peek().canGoBackTo();
        enableButton(backButton, backEnabled);
        enableButton(finishButton, current.canFinish());

        if (poweredByLabel != null) {
            poweredByLabel.setVisible(!backEnabled && !current.hasHelp() && !current.hasNext());
        }

        // If next has focus and is about to go disabled, loose focus.
        if (nextButton.hasFocus() && !current.hasNext()) {
            helpButton.requestFocus();
        } else if (finishButton.hasFocus() && !current.canFinish()) {
            finishButton.requestFocus();
        }

        enableButton(nextButton, current.hasNext());
    }

    private static void enableButton(JButton button, boolean enable) {
        button.setEnabled(enable);
        button.setVisible(enable);
    }

    /**
     * Moves the wizard to the previous panel.
     * <p>
     * Basically does the same link pressing "< Back"
     */
    public void back() {
        WizardPanel wp = previous.pop();
        setPanel(wp);
        updateButtons();
    }

    /**
     * Tries to move the wizard to the next panel.
     * <p>
     * Basically does the same link pressing "Next >"
     */
    public void next() {
        Cursor c = CursorUtils.setWaitCursor(this);
        try {
            if (current.validateNext()) {
                previous.push(current);
                WizardPanel wp = current.next();
                if (null != wp) {
                    wp.setWizardContext(ctx);
                }

                setPanel(wp);
                updateButtons();
            }
        } finally {
            CursorUtils.returnToOriginal(this, c);
        }
    }

    public JButton getNextButton() {
        return nextButton;
    }

    public WizardPanel getCurrentPanel() {
        return current;
    }

    private void finish() {

        if (current.validateFinish()) {
            current.finish();
            for (WizardListener listener : listeners) {
                listener.wizardFinished(this);
            }
        }
    }

    private void cancel() {

        for (WizardListener listener : listeners) {
            listener.wizardCancelled(this);
        }
    }

    private void help() {
        current.help();
    }

    private class MyHelpAction extends AbstractAction {
        private MyHelpAction() {
            putValue(ACCELERATOR_KEY,
                KeyStroke.getKeyStroke(KeyEvent.VK_8, ActionEvent.ALT_MASK));
        }

        public void actionPerformed(ActionEvent e) {
            help();
        }
    }

    private static class MyJMenuBar extends JMenuBar {
        public Dimension getPreferredSize() {
            return new Dimension((int) super.getPreferredSize().getWidth(), 0);
        }
    }
}

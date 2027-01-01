package io.github.nbplugins.claudecodegui.ui;

import com.jediterm.terminal.model.TerminalTextBuffer;
import com.jediterm.terminal.ui.JediTermWidget;
import io.github.nbplugins.claudecodegui.controller.ClaudeSessionController;
import io.github.nbplugins.claudecodegui.ui.common.BasicTextContextMenu;
import io.github.nbplugins.claudecodegui.ui.common.Zoomable;
import io.github.nbplugins.claudecodegui.ui.common.ZoomSupport;
import io.github.nbplugins.claudecodegui.model.ChoiceMenuModel;
import io.github.nbplugins.claudecodegui.model.ClaudeSessionModel;
import io.github.nbplugins.claudecodegui.model.EditMode;
import io.github.nbplugins.claudecodegui.model.SavedSession;
import io.github.nbplugins.claudecodegui.model.SessionLifecycle;
import io.github.nbplugins.claudecodegui.model.SessionMode;
import io.github.nbplugins.claudecodegui.process.ClaudeProcess;
import io.github.nbplugins.claudecodegui.process.ClaudeSessionStore;
import io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences;
import io.github.nbplugins.claudecodegui.settings.ClaudeProfile;
import io.github.nbplugins.claudecodegui.settings.ClaudeProfileStore;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.FlowLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.KeyEventDispatcher;
import java.awt.KeyboardFocusManager;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.io.ObjectInput;
import java.io.ObjectOutput;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.beans.PropertyChangeListener;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.netbeans.api.options.OptionsDisplayer;
import org.netbeans.api.project.Project;
import org.netbeans.api.project.ProjectInformation;
import org.netbeans.api.project.ui.OpenProjects;
import org.openide.filesystems.FileUtil;
import org.openide.util.RequestProcessor;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import org.openide.util.ImageUtilities;
import org.openide.util.NbPreferences;
import org.openide.windows.TopComponent;
import org.openide.windows.WindowManager;

/**
 * TopComponent representing a single Claude Code session.
 *
 * <p>Owns the full session lifecycle: the MVC triple
 * ({@link ClaudeSessionModel}, {@link ClaudeSessionController}),
 * the directory/profile selector ({@link ClaudeSessionSelectorPanel}),
 * the embedded JediTerm terminal, the interactive-choice menu
 * ({@link ChoiceMenuPanel}), the prompt input ({@link ClaudePromptPanel}),
 * and the status bar.
 *
 * <p>Layout while idle (no session):
 * <pre>
 *   NORTH  — ClaudeSessionSelectorPanel
 *   CENTER — placeholder label
 *   SOUTH  — status bar (hidden)
 * </pre>
 *
 * Layout while a session is active:
 * <pre>
 *   NORTH  — (selector hidden)
 *   CENTER — JSplitPane
 *               top    — JediTermWidget
 *               bottom — southStack
 *                          NORTH — ChoiceMenuPanel (visible only during prompts)
 *                          CENTER — ClaudePromptPanel (input area)
 *   SOUTH  — status bar
 * </pre>
 *
 * <p>On IDE restart the working directory and profile name are restored via
 * {@link #readExternal} / {@link #writeExternal}.
 */
@TopComponent.Description(
    preferredID = "ClaudeSessionTopComponent",  // kept for persistence compatibility
    iconBase = "io/github/nbplugins/claudecodegui/icons/claude-icon.png",
    persistenceType = TopComponent.PERSISTENCE_ALWAYS
)
@TopComponent.Registration(
    mode = "editor",
    openAtStartup = false
)
public class ClaudeSessionTab extends TopComponent
        implements ClaudeSessionModel.ClaudeSessionModelListener, Zoomable {

    private static final Logger LOG = Logger.getLogger(ClaudeSessionTab.class.getName());

    private static final String ICON =
            "io/github/nbplugins/claudecodegui/icons/claude-icon.png";

    // -------------------------------------------------------------------------
    // Edit mode constants
    // -------------------------------------------------------------------------

    private static final String   BYPASS_LABEL = EditModeItems.label(EditMode.BYPASS_PERMISSIONS);
    private static final EditMode BYPASS_VALUE = EditMode.BYPASS_PERMISSIONS;

    // -------------------------------------------------------------------------
    // South card constants
    // -------------------------------------------------------------------------

    private static final String CARD_PROMPT = "prompt";
    private static final String CARD_CHOICE = "choice";
    private static final String CARD_DIFF   = "diff";
    private static final int    DEFAULT_DIFF_HEIGHT = 300;

    /**
     * Upper bound on {@link #modelCombo}'s minimum width, so a misparsed or unexpectedly long
     * model list entry can never prevent the status bar (and therefore the panel) from being
     * shrunk. Shorter content still gets its own smaller natural minimum.
     */
    private static final int MODEL_COMBO_MIN_WIDTH = 100;

    // -------------------------------------------------------------------------
    // Persistence fields
    // -------------------------------------------------------------------------

    /** Set by {@link #componentClosed()} so {@link #componentOpened()} can restart in same dir. */
    private String pathToRestore;

    /** Restored from serialized state after an IDE restart. */
    private String savedPath;

    /** Profile name restored from serialized state; {@code null} = Default. */
    private String savedProfileName;

    /** Extra CLI args restored from serialized state after an IDE restart. */
    private String savedExtraCliArgs;

    /** Resume session ID restored from serialized state; {@code null} if not applicable. */
    private String savedResumeSessionId;

    /** Resume session ID actually used when the current session was started. */
    private String activeResumeSessionId;

    /**
     * Bumped for every session start and on close, so a launch whose
     * preparation finished late cannot start a process the user already
     * replaced or closed.
     */
    private volatile long startRequestSeq;

    /**
     * Directory of a launch whose preparation is still running, or {@code null}.
     *
     * <p>{@link ClaudeSessionModel#getWorkingDirectory()} is only updated when
     * the process actually starts, so while the launch is being prepared it
     * still names the previous project. Restart actions offered in that window
     * must use this directory instead.
     */
    private volatile File pendingLaunchDir;

    /** Effective config dir of a launch still being prepared, or {@code null}. */
    private volatile Path pendingLaunchConfigDir;

    // -------------------------------------------------------------------------
    // MVC
    // -------------------------------------------------------------------------

    final ClaudeSessionModel              model      = new ClaudeSessionModel();
    private final ClaudeSessionController controller =
            new ClaudeSessionController(model, this::getScreenLines);

    /** Logging/debugging tag, e.g. {@code "[my-project] "}. */
    private String sessionTag = "";

    // -------------------------------------------------------------------------
    // UI — selector + placeholder
    // -------------------------------------------------------------------------

    private final ClaudeSessionSelectorPanel selectorPanel;

    // -------------------------------------------------------------------------
    // UI — session (created once a session starts, nulled on stop)
    // -------------------------------------------------------------------------

    private JediTermWidget         terminalWidget;
    private NetBeansSettingsProvider settingsProvider;
    private int termZoomDelta =
            org.openide.util.NbPreferences.forModule(ClaudeSessionTab.class)
                    .getInt("terminalZoomDelta", 0);
    private final KeyEventDispatcher zoomKeyInterceptor = e -> {
        if (e.getID() != KeyEvent.KEY_PRESSED || terminalWidget == null) return false;
        if (!SwingUtilities.isDescendingFrom(e.getComponent(), terminalWidget)) return false;
        boolean ctrl = (e.getModifiersEx() & InputEvent.CTRL_DOWN_MASK) != 0;
        if (!ctrl) return false;
        switch (e.getKeyCode()) {
            case KeyEvent.VK_0:
            case KeyEvent.VK_NUMPAD0:  SwingUtilities.invokeLater(this::resetZoom); return true;
            case KeyEvent.VK_MINUS:
            case KeyEvent.VK_SUBTRACT: SwingUtilities.invokeLater(this::zoomOut);   return true;
            case KeyEvent.VK_EQUALS:
            case KeyEvent.VK_ADD:      SwingUtilities.invokeLater(this::zoomIn);    return true;
            default: return false;
        }
    };
    private JSplitPane      splitPane;
    private JPanel          errorPanel;
    JPanel          southCard;
    CardLayout      southCardLayout;
    String          activeCard;
    JPanel          currentDiffCard;
    private Runnable        pendingDiffOnClose;

    // -------------------------------------------------------------------------
    // UI — always present after construction
    // -------------------------------------------------------------------------

    private final ChoiceMenuPanel  choiceMenuPanel;
    private final ClaudePromptPanel promptPanel;

    // -------------------------------------------------------------------------
    // UI — status bar
    // -------------------------------------------------------------------------

    private final JPanel            statusBar;
    private final JComboBox<String> editModeCombo;
    private final JComboBox<String> modelCombo;
    private final JLabel            stateLabel;
    private final JLabel            planLabel;
    private final JLabel            versionLabel;
    private final JButton           stopButton;

    /** Cached lifecycle so {@link #onModelListChanged} can correctly enable the combo. */
    private volatile SessionLifecycle currentLifecycle;

    /** True once BYPASS_PERMISSIONS mode was detected; keeps the 4th combo entry visible. */
    private boolean bypassPermissionsAvailable = false;
    /** Guards programmatic combo updates to prevent feedback through the action listener. */
    private boolean updatingCombo = false;

    /** Set to true when the tab is closed, to suppress deferred display-name updates. */
    private volatile boolean tabClosed = false;

    /** Direct ProjectInformation (not proxy) for the current session dir; used to listen for name changes. */
    private ProjectInformation trackedProjectInfo;
    private PropertyChangeListener projectNameListener;
    /** Counter to cancel superseded polling rounds when updateDisplayName is called again. */
    private final AtomicInteger displayNameGeneration = new AtomicInteger(0);

    // -------------------------------------------------------------------------
    // Constructors
    // -------------------------------------------------------------------------

    /** Creates a new empty session (no directory selected). */
    public ClaudeSessionTab() {
        this(null);
    }

    /**
     * Creates a session pre-configured for the given directory.
     *
     * @param dir working directory, or {@code null} for none
     */
    public ClaudeSessionTab(File dir) {

        // --- status bar ---
        editModeCombo = EditModeItems.createCombo();
        editModeCombo.setMaximumSize(new Dimension(130, 24));
        editModeCombo.setToolTipText("Edit mode");
        editModeCombo.addActionListener(e -> onEditModeComboChanged());

        // Minimum width is capped at MODEL_COMBO_MIN_WIDTH — but only when content would
        // otherwise demand more; shorter content keeps its own smaller natural minimum, and
        // the combo still grows with its content (up to setMaximumSize below) when there's
        // room, since preferredSize itself is left untouched. Computed live in
        // getMinimumSize() (not snapshotted once) so it always tracks the current content.
        modelCombo = new JComboBox<>() {
            @Override
            public Dimension getMinimumSize() {
                Dimension pref = getPreferredSize();
                return new Dimension(Math.min(pref.width, MODEL_COMBO_MIN_WIDTH), pref.height);
            }
        };
        modelCombo.setMaximumSize(new Dimension(200, 24));
        modelCombo.setToolTipText("Active model");
        modelCombo.setEnabled(false);
        modelCombo.addActionListener(e -> onModelComboChanged());

        stateLabel   = new JLabel("Ready");
        planLabel    = new JLabel("");
        versionLabel = new JLabel("");
        stateLabel.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 4));
        planLabel.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 4));
        versionLabel.setBorder(BorderFactory.createEmptyBorder(0, 4, 0, 4));
        stateLabel.setToolTipText("Session state: Ready or Working");
        planLabel.setToolTipText("Active plan file (if any)");
        versionLabel.setToolTipText("Claude CLI version");

        stopButton = new JButton("\u23fb"); // ⏻ power symbol
        stopButton.setToolTipText("Close session");
        stopButton.setMargin(new Insets(0, 4, 0, 4));
        stopButton.addActionListener(e -> openSwitchDialog(SessionMode.CLOSE_ONLY));

        statusBar = new JPanel();
        statusBar.setLayout(new BoxLayout(statusBar, BoxLayout.X_AXIS));
        statusBar.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, Color.LIGHT_GRAY));
        statusBar.add(Box.createRigidArea(new Dimension(4, 0)));
        statusBar.add(editModeCombo);
        statusBar.add(Box.createRigidArea(new Dimension(4, 0)));
        statusBar.add(makeSep());
        statusBar.add(Box.createRigidArea(new Dimension(4, 0)));
        statusBar.add(modelCombo);
        statusBar.add(Box.createHorizontalGlue());
        statusBar.add(stateLabel);
        statusBar.add(makeSep());
        statusBar.add(planLabel);
        statusBar.add(makeSep());
        statusBar.add(versionLabel);
        statusBar.add(Box.createRigidArea(new Dimension(4, 0)));
        statusBar.add(makeSep());
        statusBar.add(Box.createRigidArea(new Dimension(4, 0)));
        statusBar.add(stopButton);
        statusBar.add(Box.createRigidArea(new Dimension(4, 0)));
        statusBar.setVisible(false);

        // --- selector + placeholder ---
        selectorPanel    = new ClaudeSessionSelectorPanel(dir, (d, pn, ea, mode, resumeId) -> onDirectoryOpened(d, pn, ea, mode, resumeId));

        // --- chat UI ---
        choiceMenuPanel = new ChoiceMenuPanel(this::currentOrPendingDirectoryPath);
        promptPanel     = new ClaudePromptPanel(
                this::sendPrompt,
                this::cancelPrompt,
                controller::sendShiftTab,
                model::getPromptHistory,
                this::currentOrPendingDirectoryPath,
                () -> onSaveAndSwitch("", SessionMode.NEW, null),
                () -> openSwitchDialog(SessionMode.RESUME_SPECIFIC),
                this::showSessionStatistics,
                this::isSessionStatisticsAvailable);
        // The launch is prepared off the EDT, so the input area is usable before
        // the PTY connector exists; keep typed prompts until it does.
        promptPanel.setSendAvailable(controller::canSendPrompt);

        // --- layout ---
        setLayout(new BorderLayout());
        add(selectorPanel, BorderLayout.CENTER);
        add(statusBar,     BorderLayout.SOUTH);

        setIcon(ImageUtilities.loadImage(ICON, true));
        updateDisplayName(dir);
        model.addListener(this);
        controller.setInterruptListener(this::abandonPendingRequests);
    }

    // -------------------------------------------------------------------------
    // Static factory helpers
    // -------------------------------------------------------------------------

    /**
     * Opens an empty session (toolbar action).
     *
     * <p>Focuses an existing idle session if one is open; otherwise opens a new one.
     */
    private static void dockAndOpen(ClaudeSessionTab tab) {
        io.github.nbplugins.claudecodegui.ui.common.UiUtils.dockAndOpen(
                tab, ClaudeCodePreferences.getSessionDockMode());
    }

    public static void openNewOrFocus() {
        SwingUtilities.invokeLater(() -> {
            for (TopComponent tc : WindowManager.getDefault().getRegistry().getOpened()) {
                if (tc instanceof ClaudeSessionTab tab) {
                    boolean active = tab.isSessionActive();
                    LOG.fine("openNewOrFocus: found tab path=" + tab.getWorkingDirectory()
                            + " isSessionActive=" + active);
                    if (!active) {
                        LOG.fine("openNewOrFocus: focusing idle tab");
                        tab.requestActive();
                        return;
                    }
                }
            }
            LOG.fine("openNewOrFocus: no idle tab found, opening new tab");
            ClaudeSessionTab tab = new ClaudeSessionTab();
            dockAndOpen(tab);
            tab.requestActive();
        });
    }

    /**
     * Opens a session for {@code dir} using the Default profile.
     *
     * @param dir working directory
     */
    public static void openForDirectory(File dir) {
        openForDirectory(dir, null);
    }

    /**
     * Opens a session for {@code dir} with the specified profile.
     *
     * <p>Focuses an existing session for {@code dir} if one is already open.
     *
     * @param dir         working directory
     * @param profileName profile name, or {@code null} for Default
     */
    public static void openForDirectory(File dir, String profileName) {
        SwingUtilities.invokeLater(() -> {
            for (TopComponent tc : WindowManager.getDefault().getRegistry().getOpened()) {
                if (tc instanceof ClaudeSessionTab tab && tab.servesDirectory(dir)) {
                    tab.requestActive();
                    return;
                }
            }
            ClaudeSessionTab tab = new ClaudeSessionTab(dir);
            dockAndOpen(tab);
            tab.requestActive();
            tab.autoStart(dir, profileName);
        });
    }

    // -------------------------------------------------------------------------
    // TopComponent lifecycle
    // -------------------------------------------------------------------------

    @Override
    protected void componentOpened() {
        super.componentOpened();
        String path        = savedPath != null ? savedPath : pathToRestore;
        String profileName = savedProfileName;
        String extraCliArgs = savedExtraCliArgs;
        String resumeSessionId = savedResumeSessionId;
        savedPath        = null;
        pathToRestore    = null;
        savedProfileName = null;
        savedExtraCliArgs = null;
        savedResumeSessionId = null;

        if (path != null && !path.isBlank()) {
            File dir = new File(path);
            if (dir.isDirectory()) {
                selectorPanel.lock();
                WindowManager.getDefault().invokeWhenUIReady(
                        resumeSessionId != null
                            ? () -> autoStart(dir, profileName, extraCliArgs, SessionMode.RESUME_SPECIFIC, resumeSessionId)
                            : () -> autoStart(dir, profileName, extraCliArgs));
                return;
            }
        }
        updateDisplayName(null);
    }

    @Override
    protected void componentClosed() {
        super.componentClosed();
        // Keep the project being launched when closing during its preparation:
        // the launch is cancelled below, but reopening must still restore it.
        File dir = currentOrPendingDirectory();
        pathToRestore = (dir != null) ? dir.getAbsolutePath() : null;
        if (pendingDiffOnClose != null) {
            try { pendingDiffOnClose.run(); } catch (Exception ex) { /* ignore */ }
            pendingDiffOnClose = null;
        }
        tabClosed = true;
        startRequestSeq++; // cancel a launch whose preparation is still running
        displayNameGeneration.incrementAndGet(); // cancel pending polls
        if (trackedProjectInfo != null && projectNameListener != null) {
            trackedProjectInfo.removePropertyChangeListener(projectNameListener);
            trackedProjectInfo = null;
            projectNameListener = null;
        }
        stopProcess();
    }

    @Override
    protected void componentActivated() {
        super.componentActivated();
        requestFocusOnInput();
    }

    @Override
    protected void componentShowing() {
        super.componentShowing();
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .addKeyEventDispatcher(zoomKeyInterceptor);
    }

    @Override
    protected void componentHidden() {
        super.componentHidden();
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .removeKeyEventDispatcher(zoomKeyInterceptor);
    }

    // -------------------------------------------------------------------------
    // Zoomable
    // -------------------------------------------------------------------------

    @Override public void zoomIn()    { applyTermZoom(termZoomDelta + 1); }
    @Override public void zoomOut()   { applyTermZoom(termZoomDelta - 1); }
    @Override public void resetZoom() { applyTermZoom(0); }
    @Override public int  getZoomDelta() { return termZoomDelta; }
    @Override public int  getMinDelta()  { return 6 - (int) ClaudeCodePreferences.getTerminalFontSize(); }
    @Override public int  getMaxDelta()  { return 72 - (int) ClaudeCodePreferences.getTerminalFontSize(); }

    private void applyTermZoom(int d) {
        int clamped = Math.max(getMinDelta(), Math.min(getMaxDelta(), d));
        termZoomDelta = clamped;
        org.openide.util.NbPreferences.forModule(ClaudeSessionTab.class)
                .putInt("terminalZoomDelta", clamped);
        if (settingsProvider != null) {
            settingsProvider.setZoomDelta(clamped);
        }
        if (terminalWidget instanceof ZoomableJediTermWidget zw) {
            zw.refreshFont();
        }
    }

    @Override
    public boolean canClose() {
        return true;
    }

    @Override
    public int getPersistenceType() {
        return TopComponent.PERSISTENCE_ALWAYS;
    }

    // -------------------------------------------------------------------------
    // Persistence (IDE restart)
    // -------------------------------------------------------------------------

    @Override
    public void writeExternal(ObjectOutput out) throws IOException {
        super.writeExternal(out);
        // Persist the project being launched if one is still being prepared:
        // the model still names the previous project in that window.
        File dir = currentOrPendingDirectory();
        out.writeUTF(dir != null ? dir.getAbsolutePath() : "");
        out.writeUTF(selectorPanel.getSelectedProfileName());
        out.writeUTF(selectorPanel.getExtraCliArgs());
        // Only resume ID is saved; on restore, global preference determines mode unless RESUME_SPECIFIC
        out.writeUTF(activeResumeSessionId != null ? activeResumeSessionId : "");
    }

    @Override
    public void readExternal(ObjectInput in) throws IOException, ClassNotFoundException {
        super.readExternal(in);
        savedPath = in.readUTF();
        try {
            savedProfileName = in.readUTF();
        } catch (java.io.EOFException ignored) {
            savedProfileName = null;
        }
        try {
            savedExtraCliArgs = in.readUTF();
        } catch (java.io.EOFException ignored) {
            savedExtraCliArgs = null;
        }
        try {
            String resumeId = in.readUTF();
            savedResumeSessionId = resumeId.isBlank() ? null : resumeId;
        } catch (java.io.EOFException ignored) {
            savedResumeSessionId = null;
        }
    }

    // -------------------------------------------------------------------------
    // ClaudeSessionModelListener
    // -------------------------------------------------------------------------

    /** Updates status bar and prompt panel on lifecycle transitions. */
    @Override
    public void onLifecycleChanged(SessionLifecycle s) {
        currentLifecycle = s;
        if (!statusBar.isVisible()) {
            statusBar.setVisible(true);
            Thread vt = new Thread(() -> {
                String ver = controller.readVersion();
                SwingUtilities.invokeLater(() -> versionLabel.setText(ver));
            }, "claude-version");
            vt.setDaemon(true);
            vt.start();
        }
        stateLabel.setText(switch (s) {
            case STARTING -> "Starting";
            case READY    -> "Ready";
            case WORKING  -> "Working";
        });
        if (s == SessionLifecycle.STARTING && bypassPermissionsAvailable) {
            updatingCombo = true;
            try {
                editModeCombo.removeItem(BYPASS_LABEL);
            } finally {
                updatingCombo = false;
            }
            bypassPermissionsAvailable = false;
        }
        if (s == SessionLifecycle.STARTING) {
            updatingCombo = true;
            try {
                EditModeItems.setPlanVisible(editModeCombo,
                        io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences.isPlanModeEnabled());
            } finally {
                updatingCombo = false;
            }
        }
        boolean ready = s == SessionLifecycle.READY;
        modelCombo.setEnabled(ready && modelCombo.getItemCount() > 0);
        promptPanel.setReadyState(ready);
        if (ready) promptPanel.requestFocusOnInputArea();
    }

    /** Shows / hides the choice-menu using the card layout. */
    @Override
    public void onChoiceMenuChanged(ChoiceMenuModel menu) {
        if (menu != null) {
            LOG.fine(sessionTag + "[onChoiceMenuChanged] showing menu: \"" + menu.text()
                    + "\" EDT=" + SwingUtilities.isEventDispatchThread());
            String focusMode = io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences.getChoiceMenuFocusMode();
            if (io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences.CHOICE_MENU_HIDE_MENU.equals(focusMode)) {
                return;
            }
            boolean grabFocus = io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences.CHOICE_MENU_GRAB_FOCUS.equals(focusMode);
            choiceMenuPanel.show(menu, answer -> {
                LOG.fine(sessionTag + "[PTY prompt answer] " + answer);
                boolean accepted = controller.writePtyAnswer(answer);
                if (accepted) {
                    SwingUtilities.invokeLater(() -> switchSouthCard(cardAfterChoice()));
                    revalidate();
                    repaint();
                } else {
                    ChoiceMenuModel active = model.getActiveChoiceMenu();
                    SwingUtilities.invokeLater(() -> onChoiceMenuChanged(active));
                }
            }, grabFocus);
            LOG.fine(sessionTag + "[onChoiceMenuChanged pre-switch] " + termScrollState());
            switchSouthCard(CARD_CHOICE);
            LOG.fine(sessionTag + "[onChoiceMenuChanged post-switch] " + termScrollState());
        } else {
            if (CARD_CHOICE.equals(activeCard)) {
                choiceMenuPanel.dismiss();
                SwingUtilities.invokeLater(() -> switchSouthCard(cardAfterChoice()));
                revalidate();
                repaint();
            }
        }
    }

    /** A request the choice menu covered is still waiting and must be shown again. */
    private String cardAfterChoice() {
        return currentDiffCard != null ? CARD_DIFF : CARD_PROMPT;
    }

    /**
     * Syncs the edit-mode combo without re-triggering the action listener.
     *
     * <p>If {@code mode} is {@link EditMode#BYPASS_PERMISSIONS} and the combo does
     * not yet have a 4th entry, it is added dynamically. When any other mode is
     * detected the 4th entry is removed — bypass-permissions is only available
     * while Claude itself is in that state.
     */
    @Override
    public void onEditModeChanged(EditMode mode) {
        LOG.fine("[onEditModeChanged] mode=" + mode + " comboItems=" + editModeCombo.getItemCount());
        if (mode == null) return;
        if (mode == BYPASS_VALUE) bypassPermissionsAvailable = true;
        updatingCombo = true;
        try {
            if (bypassPermissionsAvailable && !hasBypassItem()) {
                editModeCombo.addItem(BYPASS_LABEL);
            }
            // Plan mode can be reached even when disabled; show it while it is real
            if (mode == EditMode.PLAN) EditModeItems.setPlanVisible(editModeCombo, true);
            int idx = EditModeItems.indexOf(editModeCombo, mode);
            if (idx >= 0 && editModeCombo.getSelectedIndex() != idx) {
                editModeCombo.setSelectedIndex(idx);
            }
        } finally {
            updatingCombo = false;
        }
    }

    private boolean hasBypassItem() {
        for (int i = 0; i < editModeCombo.getItemCount(); i++) {
            if (BYPASS_LABEL.equals(editModeCombo.getItemAt(i))) return true;
        }
        return false;
    }

    /** Repopulates the model combo. */
    @Override
    public void onModelListChanged(List<String> models, int selectedIdx) {
        DefaultComboBoxModel<String> cbModel = new DefaultComboBoxModel<>();
        for (String m : models) cbModel.addElement(m);
        modelCombo.removeActionListener(modelCombo.getActionListeners().length > 0
                ? modelCombo.getActionListeners()[0] : null);
        modelCombo.setModel(cbModel);
        if (selectedIdx >= 0 && selectedIdx < models.size()) {
            modelCombo.setSelectedIndex(selectedIdx);
        }
        modelCombo.addActionListener(ae -> onModelComboChanged());
        boolean ready = currentLifecycle == SessionLifecycle.READY;
        modelCombo.setEnabled(ready && !models.isEmpty());
    }

    /** Updates the tab title when the working directory is confirmed. */
    @Override
    public void onWorkingDirectoryChanged(File dir) {
        updateDisplayName(dir);
    }

    /** Updates the plan-file label in the status bar. */
    @Override
    public void onPlanNameChanged(String planName) {
        planLabel.setText(planName != null ? planName : "");
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Returns the working directory of this session, or {@code null} if not yet selected.
     *
     * @return working directory or {@code null}
     */
    public File getWorkingDirectory() {
        return model.getWorkingDirectory();
    }

    /**
     * Programmatically sets the session edit mode.
     * No-op if the value is not a known mode or is already selected.
     *
     * @param value the edit mode (one of {@link EditMode} values)
     */
    public void setEditMode(EditMode value) {
        int idx = EditModeItems.indexOf(editModeCombo, value);
        if (idx >= 0 && editModeCombo.getSelectedIndex() != idx) {
            updatingCombo = true;
            try {
                editModeCombo.setSelectedIndex(idx);
            } finally {
                updatingCombo = false;
            }
            controller.onEditModeComboChanged(value);
        }
    }

    /**
     * Returns {@code true} if a session is currently active (controls locked).
     *
     * @return {@code true} when a process is running
     */
    public boolean isSessionActive() {
        return selectorPanel.isLocked();
    }

    /**
     * Starts a session for {@code dir} with {@code profileName} without showing any dialogs.
     *
     * <p>The profile's {@code extraCliArgs} are resolved here so that the global
     * "Extra CLI args" setting in Tools → Options is honoured when a session is
     * launched from the project context menu ("Open with Claude Code").
     * Previously passing {@code null} meant the setting was silently ignored.
     *
     * @param dir         working directory
     * @param profileName profile name, or {@code null} for Default
     */
    public void autoStart(File dir, String profileName) {
        ClaudeProfile profile = ClaudeProfileStore.findByName(profileName);
        autoStart(dir, profileName, profile.getExtraCliArgs());
    }

    public void autoStart(File dir, String profileName, String extraCliArgs) {
        autoStart(dir, profileName, extraCliArgs,
                ClaudeCodePreferences.getContextMenuSessionMode(), null);
    }

    public void autoStart(File dir, String profileName, String extraCliArgs,
                          SessionMode mode, String resumeSessionId) {
        if (dir == null || !dir.isDirectory()) return;
        selectorPanel.setPath(dir.getAbsolutePath());
        selectorPanel.setProfile(profileName);
        selectorPanel.preselectForDirectory(dir);
        selectorPanel.setExtraCliArgs(extraCliArgs);
        startSession(dir, profileName, extraCliArgs != null ? extraCliArgs : "",
                mode != null ? mode : SessionMode.NEW, resumeSessionId);
    }

    /**
     * Sends Ctrl+C to the PTY to interrupt the running prompt.
     */
    public void cancelCurrentPrompt() {
        cancelPrompt();
    }

    /** Called by Stop hook — Claude finished its turn. */
    public void onClaudeIdle() {
        controller.onClaudeIdle();
    }

    /** Called by PermissionRequest hook — triggers screen scan. */
    public void triggerPromptScan() {
        controller.triggerPromptScan();
    }

    /**
     * Returns the current edit mode, or {@code null} if not yet set.
     *
     * @return edit mode or {@code null}
     */
    public EditMode getEditMode() {
        return model.getEditMode();
    }

    /**
     * Returns the name of the currently selected profile.
     *
     * @return profile name; never {@code null}
     */
    public String getSelectedProfileName() {
        return selectorPanel.getSelectedProfileName();
    }

    // -------------------------------------------------------------------------
    // Session management
    // -------------------------------------------------------------------------

    /** Fired by the selector panel when the user confirms a valid directory. */
    private void onDirectoryOpened(File dir, String profileName, String extraCliArgs,
                                   SessionMode mode, String resumeSessionId) {
        startSession(dir, profileName, extraCliArgs, mode, resumeSessionId);
    }

    private void startSession(File dir, String profileName, String extraCliArgs) {
        startSession(dir, profileName, extraCliArgs, SessionMode.NEW, null);
    }

    private void startSession(File dir, String profileName, String extraCliArgs,
                               SessionMode mode, String resumeSessionId) {
        selectorPanel.lock();
        this.activeResumeSessionId = resumeSessionId;
        // Resolved for every profile, Default included: its extra environment
        // may set CLAUDE_CONFIG_DIR too, and the process honors that.
        Path configDir = resolveLaunchConfigDir(ClaudeProfileStore.findByName(profileName),
                ClaudeCodePreferences.getProfilesDir());
        final Path capturedConfigDir = configDir;
        // Until the process starts, the model still describes the previous
        // project; restart actions must follow this launch instead.
        pendingLaunchDir = dir;
        pendingLaunchConfigDir = capturedConfigDir;
        controller.setHangCallback(
            (cmd, err) -> showStartError(cmd, err, model.getWorkingDirectory(), capturedConfigDir));
        updateDisplayName(dir);
        sessionTag = "[" + dir.getName() + "] ";
        settingsProvider = new NetBeansSettingsProvider();
        settingsProvider.setZoomDelta(termZoomDelta);
        ZoomableJediTermWidget widget = new ZoomableJediTermWidget(settingsProvider, this,
                this::showSessionStatistics, this::isSessionStatisticsAvailable);
        Color termBg = UIManager.getColor("EditorPane.background");
        if (termBg == null) termBg = UIManager.getColor("Panel.background");
        if (termBg != null) {
            widget.setBackground(termBg);
            widget.getTerminalPanel().setBackground(termBg);
        }
        showChatLayout(widget);
        startProcessAsync(dir, profileName, extraCliArgs, mode, resumeSessionId,
                widget, capturedConfigDir);
    }

    /**
     * Prepares the launch-time session identity off the EDT and starts the
     * process on the EDT afterwards.
     *
     * <p>Capturing the identity enumerates the project's session files; on
     * projects with a large history that takes long enough to freeze the IDE if
     * done inline. It must still describe the store before the process starts,
     * so the launch waits for it.
     */
    private void startProcessAsync(File dir, String profileName, String extraCliArgs,
                                   SessionMode mode, String resumeSessionId,
                                   ZoomableJediTermWidget widget, Path configDir) {
        final long request = ++startRequestSeq;
        Thread t = new Thread(() -> {
            ClaudeSessionController.LaunchIdentity identity =
                    ClaudeSessionController.prepareLaunchIdentity(
                            dir, profileName, mode, resumeSessionId);
            SwingUtilities.invokeLater(() -> {
                if (request != startRequestSeq) return;
                try {
                    controller.startProcess(dir, profileName, extraCliArgs, mode,
                            resumeSessionId, identity, widget);
                } catch (IOException ex) {
                    LOG.log(Level.SEVERE, "Claude process failed to start in " + dir, ex);
                    String command = controller.getLastAttemptedCommand();
                    String errorMsg = ex.getMessage() != null
                            ? ex.getMessage() : ex.getClass().getSimpleName();
                    showStartError(command, errorMsg, dir, configDir);
                }
            });
        }, "session-launch-prep");
        t.setDaemon(true);
        t.start();
    }

    private void showChatLayout(JediTermWidget widget) {
        remove(selectorPanel);
        selectorPanel.setVisible(false);
        terminalWidget = widget;

        southCardLayout = new CardLayout();
        southCard = new JPanel(southCardLayout) {
            /**
             * Returns (0, 0) for non-prompt cards so that JSplitPane can collapse
             * the bottom panel freely when the tab is docked as a narrow side panel
             * (issue #19). For the prompt card, delegates to the visible child's
             * minimum height so the divider cannot be dragged below the button column.
             */
            @Override public java.awt.Dimension getMinimumSize() {
                if (CARD_PROMPT.equals(activeCard)) {
                    for (java.awt.Component c : getComponents()) {
                        if (c.isVisible()) return new java.awt.Dimension(0, c.getMinimumSize().height);
                    }
                }
                return new java.awt.Dimension(0, 0);
            }
            @Override public java.awt.Dimension getPreferredSize() {
                for (java.awt.Component c : getComponents()) {
                    if (c.isVisible()) return c.getPreferredSize();
                }
                return super.getPreferredSize();
            }
        };

        JPanel promptCard = new JPanel(new BorderLayout());
        promptCard.add(promptPanel, BorderLayout.CENTER);

        southCard.add(promptCard,    CARD_PROMPT);
        southCard.add(choiceMenuPanel, CARD_CHOICE);
        // CARD_DIFF is added dynamically in showEmbeddedDiff()

        activeCard = CARD_PROMPT;
        southCardLayout.show(southCard, CARD_PROMPT);

        splitPane = new JSplitPane(JSplitPane.VERTICAL_SPLIT, widget, southCard);
        splitPane.setResizeWeight(1.0);
        splitPane.setDividerSize(5);

        final int savedBottomHeight = NbPreferences.forModule(ClaudeSessionTab.class)
                .getInt("bottomHeight", -1);
        final boolean[] savingEnabled = {false};

        splitPane.addComponentListener(new ComponentAdapter() {
            @Override
            public void componentResized(ComponentEvent e) {
                int total = splitPane.getHeight();
                if (total <= 0) return;
                LOG.fine(sessionTag + "[componentResized] activeCard=" + activeCard
                        + " total=" + total + " savedBottomHeight=" + savedBottomHeight);
                applyDividerForCard(activeCard, total, savedBottomHeight);
                savingEnabled[0] = true;
            }
        });
        splitPane.addPropertyChangeListener(JSplitPane.DIVIDER_LOCATION_PROPERTY, e -> {
            if (!savingEnabled[0] || !splitPane.isEnabled()) return;
            if (CARD_CHOICE.equals(activeCard)) return;
            int total = splitPane.getHeight();
            int loc   = (int) e.getNewValue();
            if (total > 0 && loc > 0) {
                int bottom = total - splitPane.getDividerSize() - loc;
                if (bottom > 0) NbPreferences.forModule(ClaudeSessionTab.class)
                        .putInt(getSavedCardKey(), bottom);
            }
        });

        widget.getTerminalPanel().addMouseWheelListener(
                ZoomSupport.createWheelListener(this));
        widget.getTerminalPanel().addMouseListener(ZoomSupport.createClickListener(this));
        // The Zoom submenu is spliced into JediTerm's native context menu by
        // ZoomableJediTermWidget (JediTerm ignores setComponentPopupMenu).
        ZoomSupport.bindZoomKeys(this, this);

        add(splitPane, BorderLayout.CENTER);
        revalidate();
        repaint();
        widget.requestFocusInWindow();
    }

    private void showSelectorLayout() {
        if (splitPane != null) {
            remove(splitPane);
            splitPane = null;
        }
        if (errorPanel != null) {
            remove(errorPanel);
            errorPanel = null;
        }
        add(selectorPanel, BorderLayout.CENTER);
        revalidate();
        repaint();
    }

    /**
     * Replaces the current layout with a diagnostics panel describing why the
     * Claude Code process could not be started.
     *
     * @param command         the command that was attempted (may be empty)
     * @param error           the error message
     * @param workingDir      the working directory that was used (may be {@code null})
     * @param claudeConfigDir the {@code CLAUDE_CONFIG_DIR} value in effect;
     *                        {@code null} means the default profile (no override)
     */
    private void showStartError(String command, String error,
                                File workingDir, Path claudeConfigDir) {
        if (splitPane != null) {
            remove(splitPane);
            splitPane = null;
        }

        JTextField dirField = new JTextField(workingDir != null ? workingDir.getAbsolutePath() : "");
        dirField.setEditable(false);
        BasicTextContextMenu.attach(dirField, BasicTextContextMenu.createReadOnly(dirField));

        JTextField cfgDirField = new JTextField(claudeConfigDir != null ? claudeConfigDir.toString() : "");
        cfgDirField.setEditable(false);
        BasicTextContextMenu.attach(cfgDirField, BasicTextContextMenu.createReadOnly(cfgDirField));

        JTextField cmdField = new JTextField(command);
        cmdField.setEditable(false);
        BasicTextContextMenu.attach(cmdField, BasicTextContextMenu.createReadOnly(cmdField));

        JTextField errField = new JTextField(error);
        errField.setEditable(false);
        BasicTextContextMenu.attach(errField, BasicTextContextMenu.createReadOnly(errField));

        JButton settingsBtn = new JButton("Settings...");
        settingsBtn.addActionListener(e -> OptionsDisplayer.getDefault().open("ClaudeCodeGUI"));

        JPanel fieldsPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridx = 0; gbc.gridy = 0; gbc.insets = new Insets(4, 0, 4, 8); gbc.anchor = GridBagConstraints.WEST;
        fieldsPanel.add(new JLabel("Working Directory:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        fieldsPanel.add(dirField, gbc);
        gbc.gridx = 0; gbc.gridy = 1; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        JTextField cfgDirLabelField = new JTextField("CLAUDE_CONFIG_DIR");
        cfgDirLabelField.setEditable(false);
        cfgDirLabelField.setBorder(null);
        cfgDirLabelField.setBackground(null);
        cfgDirLabelField.setOpaque(false);
        BasicTextContextMenu.attach(cfgDirLabelField, BasicTextContextMenu.createReadOnly(cfgDirLabelField));
        JPanel cfgDirLabelPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        cfgDirLabelPanel.setOpaque(false);
        cfgDirLabelPanel.add(cfgDirLabelField);
        cfgDirLabelPanel.add(new JLabel(":"));
        fieldsPanel.add(cfgDirLabelPanel, gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        fieldsPanel.add(cfgDirField, gbc);
        gbc.gridx = 0; gbc.gridy = 2; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        fieldsPanel.add(new JLabel("Command:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        fieldsPanel.add(cmdField, gbc);
        gbc.gridx = 0; gbc.gridy = 3; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        fieldsPanel.add(new JLabel("Error:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        fieldsPanel.add(errField, gbc);

        JPanel btnPanel = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 0, 0));
        btnPanel.add(settingsBtn);

        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBorder(BorderFactory.createEmptyBorder(16, 16, 16, 16));

        JLabel titleLabel = new JLabel("Failed to start Claude Code");
        titleLabel.setForeground(Color.RED);
        titleLabel.setAlignmentX(LEFT_ALIGNMENT);
        panel.add(titleLabel);

        fieldsPanel.setAlignmentX(LEFT_ALIGNMENT);
        panel.add(fieldsPanel);

        btnPanel.setAlignmentX(LEFT_ALIGNMENT);
        panel.add(btnPanel);

        panel.setMaximumSize(new Dimension(Integer.MAX_VALUE, panel.getPreferredSize().height));

        JPanel wrapper = new JPanel();
        wrapper.setLayout(new BoxLayout(wrapper, BoxLayout.Y_AXIS));
        wrapper.add(Box.createVerticalGlue());
        wrapper.add(panel);
        wrapper.add(Box.createVerticalGlue());

        errorPanel = wrapper;
        remove(selectorPanel);
        add(errorPanel, BorderLayout.CENTER);
        revalidate();
        repaint();
    }

    /**
     * Returns the preference key used to save the divider height for the current active card.
     * Uses backward-compatible {@code "bottomHeight"} key for the prompt card.
     *
     * @return preference key string
     */
    private String getSavedCardKey() {
        return getSavedCardKeyFor(activeCard);
    }

    /**
     * Reads the saved divider height for {@code card}, falls back to sensible defaults,
     * sets the divider location, and returns the bottom height used.
     * {@code legacyPromptHeight} is the pre-migration "bottomHeight" value (pass -1 to skip).
     */
    private int applyDividerForCard(String card, int total, int legacyPromptHeight) {
        int saved = NbPreferences.forModule(ClaudeSessionTab.class)
                .getInt(getSavedCardKeyFor(card), -1);
        int bottom = computeBottomHeight(card, total, saved, legacyPromptHeight,
                southCard.getPreferredSize().height);
        int divLoc = total - splitPane.getDividerSize() - bottom;
        LOG.fine(sessionTag + "[applyDivider] card=" + card
                + " total=" + total + " saved=" + saved
                + " legacy=" + legacyPromptHeight
                + " preferred=" + southCard.getPreferredSize().height
                + " bottom=" + bottom + " divLoc=" + divLoc);
        if (divLoc >= 0) splitPane.setDividerLocation(divLoc);
        return bottom;
    }

    /**
     * Pure function: computes the south-panel height for a given card.
     * Extracted for unit testing — no Swing state access.
     *
     * @param card              active card name (CARD_PROMPT or CARD_DIFF)
     * @param total             total splitPane height
     * @param saved             persisted height (negative means not saved)
     * @param legacyPromptHeight "bottomHeight" pref value for backward-compat (negative to skip)
     * @param preferredHeight   southCard preferred height (fallback)
     */
    static int computeBottomHeight(String card, int total, int saved,
                                   int legacyPromptHeight, int preferredHeight) {
        if (saved > 0) return saved;
        if (CARD_DIFF.equals(card)) return total * 2 / 3;
        if (CARD_PROMPT.equals(card) && legacyPromptHeight > 0) return legacyPromptHeight;
        return preferredHeight;
    }

    String getSavedCardKeyFor(String card) {
        if (CARD_PROMPT.equals(card) || card == null) return "bottomHeight";
        return card + "Height";
    }

    void switchSouthCard(String card) {
        if (southCard == null || southCardLayout == null) return;
        activeCard = card;
        southCardLayout.show(southCard, card);
        // Disable only the divider when the choice menu is shown, not the whole
        // splitPane.  setEnabled(false) on the splitPane propagates to all child
        // components including the terminal widget's scrollbar, making it
        // unresponsive.  Disabling only the divider prevents the user from
        // dragging the splitter while leaving the terminal fully interactive.
        if (splitPane.getUI() instanceof javax.swing.plaf.basic.BasicSplitPaneUI ui) {
            ui.getDivider().setEnabled(!CARD_CHOICE.equals(card));
        }
        if (!CARD_CHOICE.equals(card)) {
            // restore divider for this card
            int total = splitPane.getHeight();
            LOG.fine(sessionTag + "[switchSouthCard] card=" + card + " total=" + total);
            if (total > 0) {
                applyDividerForCard(card, total, -1);
            } else {
                SwingUtilities.invokeLater(() -> {
                    int t = splitPane != null ? splitPane.getHeight() : 0;
                    if (t > 0) applyDividerForCard(activeCard, t, -1);
                });
            }
        } else {
            // lock divider for choice menu
            splitPane.validate();
            int total = splitPane.getHeight();
            if (total > 0) {
                int natural = choiceMenuPanel.getPreferredSize().height;
                splitPane.setDividerLocation(total - splitPane.getDividerSize() - natural);
            }
            LOG.fine(sessionTag + "[switchSouthCard CHOICE] total=" + splitPane.getHeight()
                    + " natural=" + choiceMenuPanel.getPreferredSize().height
                    + " choiceVisible=" + choiceMenuPanel.isVisible()
                    + " choiceBounds=" + choiceMenuPanel.getBounds()
                    + " southCardVisible=" + southCard.isVisible()
                    + " southCardBounds=" + southCard.getBounds()
                    + " divLoc=" + splitPane.getDividerLocation()
                    + " " + termScrollState());
            SwingUtilities.invokeLater(() -> LOG.fine(sessionTag + "[switchSouthCard CHOICE post-EDT]"
                    + " choiceShowing=" + choiceMenuPanel.isShowing()
                    + " choiceBounds=" + choiceMenuPanel.getBounds()
                    + " componentCount=" + choiceMenuPanel.getComponentCount()
                    + " " + termScrollState()));
        }
        southCard.revalidate();
        southCard.repaint();
        // Keep the terminal scrolled to the bottom after layout changes caused by
        // setDividerLocation() — JediTerm resets scroll position to top on resize.
        if (terminalWidget != null) {
            SwingUtilities.invokeLater(() -> {
                LOG.fine(sessionTag + "[scrollTerminalToBottom pre] " + termScrollState());
                scrollTerminalToBottom();
                LOG.fine(sessionTag + "[scrollTerminalToBottom post] " + termScrollState());
                SwingUtilities.invokeLater(() ->
                    LOG.fine(sessionTag + "[scrollTerminalToBottom post-post] " + termScrollState()));
            });
        }
    }

    /** Scrolls the JediTerm widget to show the latest output (bottom of scrollback). */
    private void scrollTerminalToBottom() {
        if (terminalWidget == null) return;
        scrollBottomOfComponents(terminalWidget);
    }

    private void scrollBottomOfComponents(java.awt.Container c) {
        for (java.awt.Component child : c.getComponents()) {
            if (child instanceof javax.swing.JScrollBar bar
                    && bar.getOrientation() == javax.swing.JScrollBar.VERTICAL) {
                bar.setValue(bar.getMaximum() - bar.getVisibleAmount());
                return;
            }
            if (child instanceof java.awt.Container sub) {
                scrollBottomOfComponents(sub);
            }
        }
    }

    /**
     * Handles the Save &amp; Switch dialog confirmation.
     *
     * <p>Stops the current session (writing a custom-title if name changed),
     * then either closes the tab or restarts in the same tab with the new mode.
     *
     * @param sessionName new name for the current session (written to JSONL)
     * @param mode        what to do after stopping
     * @param resumeId    session ID to resume (only used for RESUME_SPECIFIC)
     */
    /**
     * Opens the Save &amp; Switch dialog with the given initial mode pre-selected.
     *
     * @param initialMode the session mode to pre-select in the dialog
     */
    /**
     * Whether Session Statistics is available for the current session — only
     * true while the session is using the OpenAI-compatible or ChatGPT
     * Subscription connection type (the only ones the plugin's proxy sees
     * traffic for; see {@link #showSessionStatistics()}).
     */
    private boolean isSessionStatisticsAvailable() {
        return controller.getOpenAIProxyUuid() != null;
    }

    /**
     * Shows the Session Statistics dialog (cumulative cache/usage stats), sourced
     * from the current session's {@code OpenAIProxyConfig} if it's using the
     * OpenAI-compatible or ChatGPT Subscription connection type.
     */
    private void showSessionStatistics() {
        String uuid = controller.getOpenAIProxyUuid();
        java.util.function.Supplier<io.github.nbplugins.claudecodegui.openaiproxy.OpenAIProxyConfig> supplier = () -> {
            if (uuid == null) return null;
            io.github.nbplugins.claudecodegui.ClaudeCodeInstaller installer =
                    org.openide.util.Lookup.getDefault().lookup(io.github.nbplugins.claudecodegui.ClaudeCodeInstaller.class);
            return installer != null ? installer.getOpenAIProxyConfig(uuid) : null;
        };
        java.awt.Frame mainFrame = org.openide.windows.WindowManager.getDefault().getMainWindow();
        new SessionStatisticsDialog(mainFrame, supplier).setVisible(true);
    }

    public void openSwitchDialog(SessionMode initialMode) {
        File workingDir = currentOrPendingDirectory();
        if (workingDir == null) return;

        // The controller captured the effective config dir and session ID at launch,
        // so the running session's name and ID are read from that same store.
        Path runningConfigDir = currentOrPendingConfigDir();
        String currentId = controller.resolveActiveSessionId();
        SavedSession current = currentId != null
                ? ClaudeSessionStore.findSession(workingDir.toPath(), runningConfigDir, currentId)
                : null;
        String currentName = prefillSessionName(current);

        final ClaudeSessionTab self = this;
        final Path configDir = dialogSessionListConfigDir(
                ClaudeProfileStore.findByName(selectorPanel.getSelectedProfileName()),
                ClaudeCodePreferences.getProfilesDir(), runningConfigDir);
        java.awt.Frame mainFrame = org.openide.windows.WindowManager.getDefault().getMainWindow();
        SaveAndSwitchDialog dialog = new SaveAndSwitchDialog(
                mainFrame,
                currentName,
                // The exclusion removes the running conversation from the list by
                // ID alone. Only a list of the same store holds that exact
                // conversation: another store (the profile's storage directory
                // may have been changed in Options) can contain a copy under the
                // same ID, and hiding it would leave the list without it.
                excludedSessionId(currentId, configDir, runningConfigDir),
                workingDir.toPath(),
                configDir,
                initialMode,
                (name, mode, resumeId) ->
                        SwingUtilities.invokeLater(() -> self.onSaveAndSwitch(name, mode, resumeId))
        );
        dialog.setDefaultCloseOperation(javax.swing.WindowConstants.DISPOSE_ON_CLOSE);
        dialog.setVisible(true);
    }

    /**
     * Returns the session ID the switch dialog must hide from its list: the
     * running conversation, but only when the listed store is the store the
     * running process writes to. Session IDs are only unique within a store,
     * so a different store's file with the same ID is an unrelated (possibly
     * copied) conversation and has to stay selectable.
     *
     * @param currentId     the running session's ID, or {@code null}
     * @param listedStore   store the dialog lists sessions from
     * @param runningStore  store the running session writes to
     * @return the ID to exclude, or {@code null}
     */
    static String excludedSessionId(String currentId, Path listedStore, Path runningStore) {
        if (currentId == null) return null;
        return sameStore(listedStore, runningStore) ? currentId : null;
    }

    private static boolean sameStore(Path first, Path second) {
        if (first == null || second == null) return first == null && second == null;
        return first.toAbsolutePath().normalize()
                .equals(second.toAbsolutePath().normalize());
    }

    /**
     * Returns the name to pre-fill in the Save &amp; Switch dialog for the current
     * session: its custom title, else its slug, else an empty string.  The raw
     * session ID is never offered as a name.
     *
     * @param session current session, or {@code null}
     * @return pre-fill value; never {@code null}
     */
    static String prefillSessionName(SavedSession session) {
        if (session == null) return "";
        String title = session.customTitle();
        if (title != null && !title.isBlank() && !title.equals(session.sessionId())) {
            return title;
        }
        String slug = session.slug();
        return slug != null && !slug.isBlank() ? slug : "";
    }

    /**
     * Package-private for tests: whether this tab already serves {@code dir},
     * including a launch that is still being prepared. During that window the
     * model still names the previous project (or none), so looking only at
     * {@link #getWorkingDirectory()} would let a second "Open with Claude Code"
     * create another tab and start another process for the same project.
     *
     * @param dir working directory to look for
     * @return {@code true} if this tab is (or is about to be) a session for it
     */
    boolean servesDirectory(File dir) {
        return dir != null && dir.equals(currentOrPendingDirectory());
    }

    /**
     * Working directory handed to the prompt input for {@code @}-references to
     * files pasted, dropped or completed while a launch is still being prepared.
     *
     * <p>The model still names the previous project until the process starts,
     * so the pending launch's directory must win; otherwise a file from the new
     * project would be stored as a path that only resolves inside the old one.
     *
     * @return absolute path of the directory the prompt will run in, or
     *         {@code null} when no directory is known yet
     */
    String currentOrPendingDirectoryPath() {
        File dir = currentOrPendingDirectory();
        return dir != null ? dir.getAbsolutePath() : null;
    }

    /**
     * Directory the Save &amp; Switch dialog and restart actions operate on: the
     * launch still being prepared (if any), otherwise the running session's.
     *
     * <p>{@code model.getWorkingDirectory()} is only updated when the process
     * starts, so during a pending launch it still names the previous project.
     */
    private File currentOrPendingDirectory() {
        File pending = pendingLaunchDir;
        return pending != null ? pending : model.getWorkingDirectory();
    }

    /**
     * Effective Claude config dir matching {@link #currentOrPendingDirectory()}.
     *
     * @return the running session's config dir, else the pending launch's;
     *         {@code null} only when this tab has not prepared a launch yet
     */
    private Path currentOrPendingConfigDir() {
        Path active = controller.getActiveConfigDir();
        return active != null ? active : pendingLaunchConfigDir;
    }

    /**
     * Config directory a launch of {@code profile} will actually use.
     *
     * <p>Resolved exactly as {@link ClaudeProcess} resolves it for the process:
     * the profile's storage dir, then any {@code CLAUDE_CONFIG_DIR} from the
     * profile's extra environment variables. While the launch is pending the
     * Save &amp; Switch dialog must list that same store, or it would offer a
     * conversation the replacement process cannot resume.
     *
     * @param profile     profile of the pending launch; may be {@code null}
     * @param profilesDir base directory for profile config dirs
     * @return the effective config dir; the default store when nothing else is configured
     */
    static Path resolveLaunchConfigDir(ClaudeProfile profile, Path profilesDir) {
        // Not skipped for Default: its extra environment variables may set
        // CLAUDE_CONFIG_DIR, and the launched process resolves it from there.
        return ClaudeProcess.resolveConfigDir(profile, profilesDir);
    }

    /**
     * Config directory whose conversations the Save &amp; Switch dialog lists.
     *
     * <p>The dialog belongs to the running session, but "Resume specific" starts
     * a replacement process that reloads the selected profile from
     * {@link ClaudeProfileStore}. If the profile's storage directory was changed
     * in Options after this session started, the replacement writes to the new
     * directory; listing the one captured at launch would offer conversations
     * that process cannot resume. The running session's own name is still read
     * from its captured directory.
     *
     * @param profile          profile the replacement launch will use; may be {@code null}
     * @param profilesDir      base directory for profile config dirs
     * @param runningConfigDir config dir of the running session, used when the
     *                         launch directory cannot be resolved
     * @return the config dir the replacement launch will use
     */
    static Path dialogSessionListConfigDir(ClaudeProfile profile, Path profilesDir,
                                           Path runningConfigDir) {
        Path launchDir = resolveLaunchConfigDir(profile, profilesDir);
        return launchDir != null ? launchDir : runningConfigDir;
    }

    public void onSaveAndSwitch(String sessionName, SessionMode mode, String resumeId) {
        File dir = currentOrPendingDirectory();
        String profileName = selectorPanel.getSelectedProfileName();
        String extraCliArgs = selectorPanel.getExtraCliArgs();

        // Stop and rename
        controller.stopAndRename(sessionName);
        cleanupChatLayout();

        if (mode == SessionMode.CLOSE_ONLY) {
            doCloseTab();
            return;
        }

        if (mode == SessionMode.RESTART_ADVANCED) {
            return; // selector already shown by cleanupChatLayout()
        }

        // Restart with new mode
        if (dir != null) {
            restartSession(dir, profileName, extraCliArgs, mode, resumeId);
        }
    }

    /** Restarts the session with the chosen mode. Protected to allow overriding in tests. */
    protected void restartSession(File dir, String profileName, String extraCliArgs,
                                  SessionMode mode, String resumeId) {
        startSession(dir, profileName, extraCliArgs, mode, resumeId);
    }

    /** Closes this tab. Protected to allow overriding in tests. */
    protected void doCloseTab() {
        close();
    }

    private void stopProcess() {
        controller.stopProcess();
        cleanupChatLayout();
    }

    /** Tears down the chat UI layout after the PTY has already been stopped. */
    private void cleanupChatLayout() {
        // The layout is gone: a launch whose preparation is still running would
        // otherwise attach its process to the closed, detached widget.
        startRequestSeq++;
        pendingLaunchDir = null;
        pendingLaunchConfigDir = null;
        // Requests of the stopped session must not outlive it: answered later,
        // their Cancel would interrupt the next session of this directory
        abandonPendingRequests();
        if (terminalWidget != null) {
            terminalWidget.close();
            terminalWidget = null;
        }
        choiceMenuPanel.dismiss();
        promptPanel.reset();
        if (pendingDiffOnClose != null) {
            try { pendingDiffOnClose.run(); } catch (Exception ex) { /* ignore */ }
            pendingDiffOnClose = null;
        }
        if (splitPane != null) {
            remove(splitPane);
            splitPane       = null;
            southCard       = null;
            southCardLayout = null;
            activeCard      = null;
            currentDiffCard = null;
        }
        if (errorPanel != null) {
            remove(errorPanel);
            errorPanel = null;
        }
        selectorPanel.setVisible(true);
        selectorPanel.unlock();
        // Reflect the name just saved by stopAndRename() in the session list.
        selectorPanel.refreshSessionList();
        add(selectorPanel, BorderLayout.CENTER);
        statusBar.setVisible(false);
        currentLifecycle = null;
        stateLabel.setText("Ready");
        versionLabel.setText("");
        planLabel.setText("");
        revalidate();
        repaint();
    }

    // -------------------------------------------------------------------------
    // Input delegation
    // -------------------------------------------------------------------------

    private void sendPrompt(String text) {
        model.addPromptToHistory(text);
        controller.sendPrompt(text);
    }

    private void cancelPrompt() {
        controller.cancelPrompt();
    }

    private void requestFocusOnInput() {
        if (CARD_CHOICE.equals(activeCard) || CARD_DIFF.equals(activeCard)) return;
        if (promptPanel.isVisible()) {
            promptPanel.requestFocusOnInputArea();
        } else if (terminalWidget != null) {
            terminalWidget.requestFocusInWindow();
        }
    }

    // -------------------------------------------------------------------------
    // Embedded diff support
    // -------------------------------------------------------------------------

    /**
     * Shows an embedded diff inside the session tab's south area.
     *
     * @param outsideProject  whether the file is outside the project
     * @param outsideWarning  warning text to show when outside project
     * @param toolbar         the diff view's toolbar (may be empty)
     * @param diffComponent   the diff view component
     * @param permPanel       the permission panel
     * @param onTabClose      called if the session tab is closed before a decision
     * @return {@code true} if the diff was shown; {@code false} if the session is not active
     *         or another request still waits in the panel, which must not be replaced
     */
    public boolean showEmbeddedDiff(boolean outsideProject, String outsideWarning,
            javax.swing.JToolBar toolbar, java.awt.Component diffComponent,
            FileDiffPermissionPanel permPanel, Runnable onTabClose) {
        if (southCard == null || currentDiffCard != null) return false;

        if (toolbar != null) {
            toolbar.setFloatable(false);
        }
        if (outsideProject) {
            permPanel.showWarning(outsideWarning);
        }

        JPanel diffCard = new JPanel(new BorderLayout());
        if (toolbar != null) {
            diffCard.add(toolbar, BorderLayout.NORTH);
        }
        diffCard.add(diffComponent, BorderLayout.CENTER);
        diffCard.add(permPanel,     BorderLayout.SOUTH);

        currentDiffCard = diffCard;
        southCard.add(currentDiffCard, CARD_DIFF);

        pendingDiffOnClose = onTabClose;
        switchSouthCard(CARD_DIFF);
        revalidate();
        repaint();
        SwingUtilities.invokeLater(permPanel::requestAcceptFocus);
        return true;
    }

    /**
     * Closes the requests Claude gave up on when it was interrupted. With several
     * sessions in one directory it cannot be told which one a request is from,
     * so they are left alone.
     */
    private void abandonPendingRequests() {
        File directory = model.getWorkingDirectory();
        if (directory == null) return;
        for (TopComponent other : TopComponent.getRegistry().getOpened()) {
            if (other != this && other instanceof ClaudeSessionTab tab && tab.isSessionActive()
                    && directory.equals(tab.getWorkingDirectory())) {
                return;
            }
        }
        io.github.nbplugins.claudecodegui.mcp.NetBeansMCPHandler.abandonHookRequests(directory.toPath());
    }

    /** The card under a request that has just been answered: a menu may be waiting there. */
    private String cardAfterRequest() {
        boolean menuShown = model.getActiveChoiceMenu() != null
                && !io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences.CHOICE_MENU_HIDE_MENU.equals(
                        io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences.getChoiceMenuFocusMode());
        return menuShown ? CARD_CHOICE : CARD_PROMPT;
    }

    /**
     * Hides the embedded diff and switches back to the card it covered.
     */
    public void hideEmbeddedDiff() {
        pendingDiffOnClose = null;
        if (southCard == null) return;
        // A choice menu shown in the meantime stays on top
        if (CARD_DIFF.equals(activeCard)) switchSouthCard(cardAfterRequest());
        if (currentDiffCard != null) {
            southCard.remove(currentDiffCard);
            currentDiffCard = null;
        }
        revalidate();
        repaint();
    }

    // -------------------------------------------------------------------------
    // Status bar helpers
    // -------------------------------------------------------------------------

    private void onEditModeComboChanged() {
        if (updatingCombo) return;
        int idx = editModeCombo.getSelectedIndex();
        EditMode mode = EditModeItems.modeAt(editModeCombo, idx);
        if (mode != null) controller.onEditModeComboChanged(mode);
    }

    private void onModelComboChanged() {
        int idx = modelCombo.getSelectedIndex();
        if (idx < 0) return;
        controller.switchModel(idx);
    }

    /** Package-private for testing only. */
    int editModeItemCount() { return editModeCombo.getItemCount(); }

    private static JPanel makeSep() {
        JPanel sep = new JPanel();
        sep.setLayout(new BoxLayout(sep, BoxLayout.X_AXIS));
        sep.setOpaque(false);
        JPanel dark = new JPanel();
        dark.setOpaque(true);
        dark.setBackground(UIManager.getColor("controlShadow"));
        dark.setMaximumSize(new Dimension(1, 16));
        dark.setPreferredSize(new Dimension(1, 16));
        JPanel light = new JPanel();
        light.setOpaque(true);
        light.setBackground(UIManager.getColor("controlHighlight"));
        light.setMaximumSize(new Dimension(1, 16));
        light.setPreferredSize(new Dimension(1, 16));
        sep.add(dark);
        sep.add(light);
        sep.setMaximumSize(new Dimension(2, 16));
        sep.setPreferredSize(new Dimension(2, 16));
        return sep;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** Collects scroll-related state of the JediTerm terminal widget for diagnostics. */
    private String termScrollState() {
        if (terminalWidget == null) return "terminalWidget=null";
        StringBuilder sb = new StringBuilder();
        sb.append("termSize=").append(terminalWidget.getSize());
        sb.append(" termEnabled=").append(terminalWidget.isEnabled());
        walkScrollComponents(terminalWidget, sb, 0);
        return sb.toString();
    }

    private void walkScrollComponents(java.awt.Container c, StringBuilder sb, int depth) {
        for (java.awt.Component child : c.getComponents()) {
            if (child instanceof javax.swing.JScrollBar bar) {
                sb.append(" scrollBar[enabled=").append(bar.isEnabled())
                  .append(",val=").append(bar.getValue())
                  .append(",min=").append(bar.getMinimum())
                  .append(",max=").append(bar.getMaximum())
                  .append(",vis=").append(bar.getVisibleAmount())
                  .append("]");
            }
            if (child instanceof java.awt.Container sub && depth < 5) {
                walkScrollComponents(sub, sb, depth + 1);
            }
        }
    }

    private List<String> getScreenLines() {
        if (terminalWidget == null) return java.util.Collections.emptyList();
        TerminalTextBuffer buf = terminalWidget.getTerminalTextBuffer();
        if (buf == null) return java.util.Collections.emptyList();
        if (!buf.tryLock()) return java.util.Collections.emptyList();
        try {
            return buf.getScreenBuffer().getLineTexts();
        } catch (NullPointerException e) {
            // JediTerm's LinesStorage may return null entries during terminal
            // initialization. Return empty so pollScreenState retries next tick.
            return java.util.Collections.emptyList();
        } finally {
            buf.unlock();
        }
    }

    private static final RequestProcessor DISPLAY_NAME_RP =
            new RequestProcessor("ClaudeSessionTab-displayName", 1, true);

    private void updateDisplayName(File dir) {
        // Cancel any previous generation of polling / listeners.
        int gen = displayNameGeneration.incrementAndGet();
        if (trackedProjectInfo != null && projectNameListener != null) {
            trackedProjectInfo.removePropertyChangeListener(projectNameListener);
            trackedProjectInfo = null;
            projectNameListener = null;
        }

        String name = ClaudeSessionSelectorPanel.resolveTabLabel(dir);
        setDisplayName(name);
        setToolTipText(dir != null ? dir.getAbsolutePath() : "New Claude Code session");

        if (dir == null) return;

        // Subscribe directly to the ProjectInformation from the project's own Lookup
        // (bypassing the proxy returned by ProjectUtils.getInformation) so we hear
        // PROP_DISPLAY_NAME when NbMavenProject reloads the pom.xml from disk.
        for (Project p : OpenProjects.getDefault().getOpenProjects()) {
            File projDir = FileUtil.toFile(p.getProjectDirectory());
            if (dir.equals(projDir)) {
                ProjectInformation pi = p.getLookup().lookup(ProjectInformation.class);
                if (pi != null) {
                    trackedProjectInfo = pi;
                    projectNameListener = evt -> {
                        if (ProjectInformation.PROP_DISPLAY_NAME.equals(evt.getPropertyName())
                                && !tabClosed) {
                            SwingUtilities.invokeLater(() -> {
                                if (!tabClosed) {
                                    String fresh = ClaudeSessionSelectorPanel.resolveTabLabel(dir);
                                    if (!fresh.equals(getDisplayName())) {
                                        setDisplayName(fresh);
                                    }
                                }
                            });
                        }
                    };
                    pi.addPropertyChangeListener(projectNameListener);
                }
                break;
            }
        }

        // Fallback: poll periodically (no time limit) in case PROP_DISPLAY_NAME is never fired.
        // Maven projects load from cache initially; the real name may arrive minutes later.
        schedulePoll(dir, gen);
    }

    private void schedulePoll(File dir, int gen) {
        DISPLAY_NAME_RP.schedule(() -> {
            if (tabClosed || displayNameGeneration.get() != gen) return;
            SwingUtilities.invokeLater(() -> {
                if (tabClosed || displayNameGeneration.get() != gen) return;
                String fresh = ClaudeSessionSelectorPanel.resolveTabLabel(dir);
                if (!fresh.equals(getDisplayName())) {
                    setDisplayName(fresh);
                    LOG.fine("Tab name updated by poll: " + fresh);
                }
            });
            schedulePoll(dir, gen);
        }, 15, TimeUnit.SECONDS);
    }
}

package io.github.nbplugins.claudecodegui.ui;

import io.github.nbplugins.claudecodegui.model.EditMode;
import io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import javax.swing.BorderFactory;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import org.openide.windows.TopComponent;
import org.openide.windows.WindowManager;

/**
 * Asks the user about a Bash command that the file edit guard cannot follow. Shows the script and the whole command above the same
 * {@link FileDiffPermissionPanel} that file changes use, placed the same way.
 */
public final class CommandPermissionOpener {

    private static final String MESSAGE =
            "The plugin cannot tell whether this command edits files. Allow it?";

    private CommandPermissionOpener() {}

    /**
     * Opens the permission request on the EDT. All callbacks are invoked on the EDT.
     *
     * @param script      the script or command the question is about
     * @param command     the whole Bash command
     * @param tabName     display name of the tab
     * @param projectRoot session root directory, used to find the session tab
     * @param onAccept    called when the user allows the command
     * @param onDecline   called with the (possibly empty) reason when the user declines
     * @param onCancel    called when the user clicks Cancel
     * @param onClose     called when the tab is closed without a decision
     * @param answered    completes when the request is answered by any route, such as a timeout
     */
    public static void open(String script, String command, String tabName, String projectRoot,
                            Runnable onAccept, Consumer<String> onDecline,
                            Runnable onCancel, Runnable onClose, CompletionStage<?> answered) {
        SwingUtilities.invokeLater(() -> {
            ClaudeSessionTab sessionTab = findSessionTab(projectRoot);
            String path = projectRoot != null ? projectRoot : "";
            AtomicBoolean decided = new AtomicBoolean(false);
            Runnable[] close = { null };
            Consumer<Runnable> decide = action -> {
                decided.set(true);
                action.run();
                close[0].run();
                FileDiffOpener.activateSessionForFile(path);
            };

            FileDiffPermissionPanel permPanel = new FileDiffPermissionPanel(
                    () -> decide.accept(onAccept),
                    reason -> decide.accept(() -> onDecline.accept(reason)),
                    sessionTab == null ? null : () -> {
                        sessionTab.setEditMode(EditMode.ACCEPT_EDITS);
                        decide.accept(onAccept);
                    },
                    sessionTab == null ? null : () -> decide.accept(onCancel),
                    sessionTab == null ? null : path);

            JPanel content = content(script, command);

            if (!ClaudeCodePreferences.isOpenDiffInSeparateTab() && sessionTab != null) {
                close[0] = sessionTab::hideEmbeddedDiff;
                boolean shown = sessionTab.showEmbeddedDiff(false, null, null, content, permPanel,
                        () -> {
                            if (!decided.get()) {
                                onClose.run();
                                FileDiffOpener.activateSessionForFile(path);
                            }
                        });
                if (shown) {
                    FileDiffOpener.dismissWhenAnswered(answered, decided, close[0]);
                    return;
                }
            }

            TopComponent tc = new FileDiffOpener.DiffTopComponent(
                    new Runnable[] { () -> { } }, decided, onClose, path);
            close[0] = tc::close;
            tc.setDisplayName(tabName);
            tc.setLayout(new BorderLayout());
            tc.add(content, BorderLayout.CENTER);
            tc.add(permPanel, BorderLayout.SOUTH);
            io.github.nbplugins.claudecodegui.ui.common.UiUtils.dockAndOpen(
                    tc, ClaudeCodePreferences.getFileDiffDockMode());
            tc.requestActive();
            SwingUtilities.invokeLater(permPanel::requestAcceptFocus);
            FileDiffOpener.dismissWhenAnswered(answered, decided, close[0]);
        });
    }

    /** Builds the message, script and command view. */
    static JPanel content(String script, String command) {
        String text = script.stripTrailing();
        if (!text.equals(command.stripTrailing())) {
            text += "\n\n----- Whole command -----\n\n" + command;
        }
        JTextArea area = new JTextArea(text);
        area.setEditable(false);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, area.getFont().getSize()));
        area.setCaretPosition(0);

        JLabel message = new JLabel(MESSAGE, UIManager.getIcon("OptionPane.warningIcon"), JLabel.LEADING);
        message.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));

        JScrollPane scroll = new JScrollPane(area);
        scroll.setPreferredSize(new Dimension(600, 300));

        JPanel panel = new JPanel(new BorderLayout());
        panel.add(message, BorderLayout.NORTH);
        panel.add(scroll, BorderLayout.CENTER);
        return panel;
    }

    /** Returns the session running in the deepest directory that contains {@code projectRoot}. */
    static ClaudeSessionTab findSessionTab(String projectRoot) {
        if (projectRoot == null) return null;
        List<ClaudeSessionTab> tabs = new ArrayList<>();
        List<File> directories = new ArrayList<>();
        for (TopComponent tc : WindowManager.getDefault().getRegistry().getOpened()) {
            if (tc instanceof ClaudeSessionTab tab && tab.getWorkingDirectory() != null) {
                tabs.add(tab);
                directories.add(tab.getWorkingDirectory());
            }
        }
        int index = closestSession(projectRoot, directories,
                tabs.stream().map(ClaudeSessionTab::isSessionActive).toList());
        return index < 0 ? null : tabs.get(index);
    }

    /**
     * As {@link #closestDirectory}, choosing among the running sessions first: a
     * stopped tab keeps its directory but cannot have sent the request.
     */
    static int closestSession(String sessionRoot, List<File> directories, List<Boolean> active) {
        List<Integer> running = IntStream.range(0, directories.size()).filter(active::get).boxed().toList();
        int index = closestDirectory(sessionRoot, running.stream().map(directories::get).toList());
        return index >= 0 ? running.get(index) : closestDirectory(sessionRoot, directories);
    }

    /**
     * Returns the index of the deepest directory that is the session root or
     * contains it, or {@code -1}. Sessions may run in nested directories, so the
     * first ancestor found is not necessarily the requesting session.
     */
    static int closestDirectory(String sessionRoot, List<File> directories) {
        int best = -1;
        int depth = -1;
        for (int i = 0; i < directories.size(); i++) {
            String directory = directories.get(i).getAbsolutePath();
            int names = directories.get(i).toPath().toAbsolutePath().normalize().getNameCount();
            if (names > depth && FileDiffOpener.isFileUnderDirectory(sessionRoot, directory)) {
                best = i;
                depth = names;
            }
        }
        return best;
    }
}

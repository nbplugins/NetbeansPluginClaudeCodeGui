package io.github.nbplugins.claudecodegui.process;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Claude Code's own state file, usually {@code .claude.json}. It holds the login
 * and the history, and Claude Code rewrites it itself, so the plugin only ever
 * adds to it: the text is kept byte for byte, Claude Code's lock is taken and
 * the file is replaced atomically.
 */
final class ClaudeStateFile {

    /** Whether the diff panel opens by itself; {@code /diff} still toggles it. */
    private static final String DIFF_PANEL_KEY = "diffSidebarOpen";

    private ClaudeStateFile() {
    }

    /**
     * @param env        environment of the claude process
     * @param workingDir directory the process starts in; relative paths of the
     *                   environment are relative to it
     * @return the state file that process uses
     */
    static Path path(Map<String, String> env, String workingDir) {
        return path(env, workingDir, System.getProperty("os.name", "").startsWith("Windows"));
    }

    static Path path(Map<String, String> env, String workingDir, boolean windows) {
        // As Node resolves the home directory: HOME is ignored on Windows
        String home = env.get(windows ? "USERPROFILE" : "HOME");
        if (home == null || home.isBlank()) {
            home = System.getProperty("user.home");
        }
        String configured = env.get("CLAUDE_CONFIG_DIR");
        boolean isDefault = configured == null || configured.isBlank();
        Path session = Path.of(workingDir);
        Path config = session.resolve(isDefault ? Path.of(home, ".claude") : Path.of(configured));
        // An older file that Claude Code still prefers, unless it is empty
        Path legacy = config.resolve(".config.json");
        if (legacy.toFile().length() > 0) {
            return legacy;
        }
        return (isDefault ? session.resolve(home) : config).resolve(".claude.json");
    }

    /**
     * Keeps Claude Code's diff panel closed unless the file already says how it
     * should be: a value set by the user or by Claude Code is never changed. An
     * empty file, or a missing one with backups, is not touched either: Claude
     * Code then tells the user how to restore it.
     *
     * @param file the state file, see {@link #path}
     * @throws IOException if the file cannot be read, parsed, locked or written;
     *         it is then left as it is
     */
    static synchronized void hideDiffPanel(Path file) throws IOException {
        if (Files.isSymbolicLink(file) && !Files.exists(file)) {
            throw new IOException("it is a link to a missing file");
        }
        if (contentWithKey(file) == null) {
            return;
        }
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path target = Files.exists(file) ? file.toRealPath() : file;
        // The locks Claude Code holds while it saves the file: one per path it
        // opens the file by, so a link and its target have their own
        Set<Path> locks = new LinkedHashSet<>();
        locks.add(dir.resolve(file.getFileName() + ".lock"));
        if (Files.isSymbolicLink(file)) {
            locks.add(target.resolveSibling(target.getFileName() + ".lock"));
        }
        List<Path> taken = new ArrayList<>();
        try {
            for (Path lock : locks) {
                try {
                    Files.createDirectory(lock);
                } catch (FileAlreadyExistsException e) {
                    throw new IOException("it is locked by a running claude", e);
                }
                taken.add(lock);
            }
            // Read again: it may have been saved before the lock was taken
            String updated = contentWithKey(file);
            if (updated != null) {
                replace(target, updated);
            }
        } finally {
            for (Path lock : taken) {
                Files.deleteIfExists(lock);
            }
        }
    }

    /** The content to write, or {@code null} if the file is to stay as it is. */
    private static String contentWithKey(Path file) throws IOException {
        boolean exists = Files.exists(file);
        if (!exists && hasBackups(file.toAbsolutePath().getParent())) {
            return null;
        }
        String content = exists ? Files.readString(file, StandardCharsets.UTF_8) : "{}";
        String bom = content.startsWith("\uFEFF") ? "\uFEFF" : "";
        String json = content.substring(bom.length());
        if (json.isBlank()) {
            return null;
        }
        var root = ClaudeProcess.parseSettings(json);
        if (root.has(DIFF_PANEL_KEY)) {
            return null;
        }

        String member = "\"" + DIFF_PANEL_KEY + "\": false";
        String updated;
        if (root.isEmpty()) {
            updated = "{\n  " + member + "\n}\n";
        } else {
            // First member, indented like the one that follows it
            int open = json.indexOf('{') + 1;
            int next = open;
            while (Character.isWhitespace(json.charAt(next))) {
                next++;
            }
            String space = json.substring(open, next);
            updated = json.substring(0, open) + space + member + "," + json.substring(open);
        }
        return bom + updated;
    }

    /** Backups are beside the file or in {@code backups/} of the config directory. */
    private static boolean hasBackups(Path dir) throws IOException {
        for (Path backups : new Path[] {dir, dir.resolve("backups"), dir.resolve(".claude/backups")}) {
            if (Files.isDirectory(backups)) {
                try (DirectoryStream<Path> found =
                        Files.newDirectoryStream(backups, ".claude.json.backup*")) {
                    if (found.iterator().hasNext()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void replace(Path file, String content) throws IOException {
        // Readable by the owner only, like the file claude writes
        Path temp = Files.createTempFile(file.toAbsolutePath().getParent(), ".claude.json.", ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            var attributes = Files.getFileAttributeView(file, PosixFileAttributeView.class);
            if (attributes != null && Files.exists(file)) {
                Files.setPosixFilePermissions(temp, attributes.readAttributes().permissions());
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}

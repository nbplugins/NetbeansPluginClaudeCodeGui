package io.github.nbplugins.claudecodegui.process;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.Map;

/**
 * Claude Code's own state file, {@code .claude.json}. It holds the login and the
 * history, and Claude Code rewrites it itself, so the plugin only ever adds to
 * it: the text is kept byte for byte and replaced atomically.
 */
final class ClaudeStateFile {

    /** Whether the diff panel opens by itself; {@code /diff} still toggles it. */
    private static final String DIFF_PANEL_KEY = "diffSidebarOpen";

    private ClaudeStateFile() {
    }

    /**
     * @param env environment of the claude process
     * @return the state file that process uses
     */
    static Path path(Map<String, String> env) {
        String config = env.get("CLAUDE_CONFIG_DIR");
        if (config != null && !config.isBlank()) {
            return Path.of(config, ".claude.json");
        }
        String home = env.getOrDefault("HOME",
                env.getOrDefault("USERPROFILE", System.getProperty("user.home")));
        return Path.of(home, ".claude.json");
    }

    /**
     * Keeps Claude Code's diff panel closed unless the file already says how it
     * should be: a value set by the user or by Claude Code is never changed.
     *
     * @param file the state file, see {@link #path}
     * @throws IOException if the file cannot be read, parsed or written; it is
     *         then left as it is
     */
    static synchronized void hideDiffPanel(Path file) throws IOException {
        boolean exists = Files.exists(file);
        String content = exists ? Files.readString(file, StandardCharsets.UTF_8) : "";
        String bom = content.startsWith("\uFEFF") ? "\uFEFF" : "";
        String json = content.substring(bom.length());
        boolean empty = json.isBlank();
        if (!empty) {
            var root = ClaudeProcess.parseSettings(json);
            if (root.has(DIFF_PANEL_KEY)) {
                return;
            }
            empty = root.isEmpty();
        }

        String member = "\"" + DIFF_PANEL_KEY + "\": false";
        String updated;
        if (empty) {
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
        replace(exists ? file.toRealPath() : file, bom + updated);
    }

    private static void replace(Path file, String content) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        // Readable by the owner only, like the file claude writes
        Path temp = Files.createTempFile(dir, ".claude.json.", ".tmp");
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

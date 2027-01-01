package io.github.nbplugins.claudecodegui.process;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ClaudeStateFile}.
 */
class ClaudeStateFileTest {

    @TempDir
    Path dir;

    private String hideIn(String content) throws IOException {
        Path file = dir.resolve(".claude.json");
        Files.writeString(file, content, StandardCharsets.UTF_8);
        ClaudeStateFile.hideDiffPanel(file);
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    @Test
    void onlyTheKeyIsAddedToTheText() throws IOException {
        assertEquals("{\n  \"diffSidebarOpen\": false,\n  \"a\": [1, 2],\n  \"b\" : 1e-7\n}",
                hideIn("{\n  \"a\": [1, 2],\n  \"b\" : 1e-7\n}"));
        assertEquals("{\r\n\t\"diffSidebarOpen\": false,\r\n\t\"a\": 1\r\n}\r\n",
                hideIn("{\r\n\t\"a\": 1\r\n}\r\n"));
        assertEquals("{\"diffSidebarOpen\": false,\"a\":1}", hideIn("{\"a\":1}"));
        assertEquals("\uFEFF{\"diffSidebarOpen\": false,\"a\":1}", hideIn("\uFEFF{\"a\":1}"));
    }

    @Test
    void emptyObjectGetsTheKeyButAnEmptyFileIsLeftToClaude() throws IOException {
        String expected = "{\n  \"diffSidebarOpen\": false\n}\n";
        assertEquals("", hideIn(""));
        assertEquals("\n", hideIn("\n"));
        assertEquals(expected, hideIn("{}"));
        assertEquals(expected, hideIn("{\n}\n"));
    }

    @Test
    void existingValueIsKept() throws IOException {
        for (String content : new String[] {
                "{\"diffSidebarOpen\":true}", "{\"diffSidebarOpen\": false, \"a\": 1}"}) {
            assertEquals(content, hideIn(content));
        }
    }

    @Test
    void unreadableFileIsLeftUntouched() throws IOException {
        Path file = dir.resolve(".claude.json");
        for (String content : new String[] {"{ // c\n}", "{}\nleftover", "[]", "{\"a\": 1,}"}) {
            Files.writeString(file, content, StandardCharsets.UTF_8);
            assertThrows(IOException.class, () -> ClaudeStateFile.hideDiffPanel(file), content);
            assertEquals(content, Files.readString(file, StandardCharsets.UTF_8));
        }
    }

    @Test
    void missingFileAndDirectoryAreCreated() throws IOException {
        Path file = dir.resolve("config/.claude.json");

        ClaudeStateFile.hideDiffPanel(file);

        assertEquals("{\n  \"diffSidebarOpen\": false\n}\n",
                Files.readString(file, StandardCharsets.UTF_8));
        try (var files = Files.list(file.getParent())) {
            assertEquals(1, files.count(), "no temporary file is left behind");
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // POSIX permissions and symlinks
    void permissionsAndSymlinkSurviveTheRewrite() throws IOException {
        Path target = Files.writeString(dir.resolve("real.json"), "{\"a\":1}");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r-----"));
        Path link = Files.createSymbolicLink(dir.resolve(".claude.json"), target);

        ClaudeStateFile.hideDiffPanel(link);

        assertTrue(Files.isSymbolicLink(link));
        assertEquals("{\"diffSidebarOpen\": false,\"a\":1}", Files.readString(target));
        assertEquals("rw-r-----",
                PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
    }

    @Test
    void missingFileWithBackupsIsNotCreated() throws IOException {
        for (String backups : new String[] {".", "backups", ".claude/backups"}) {
            Path home = dir.resolve(backups.replace("/", "-"));
            Files.createDirectories(home.resolve(backups));
            Files.writeString(home.resolve(backups).resolve(".claude.json.backup.1"), "{}");

            ClaudeStateFile.hideDiffPanel(home.resolve(".claude.json"));

            assertFalse(Files.exists(home.resolve(".claude.json")), backups);
            assertFalse(Files.exists(home.resolve(".claude.json.lock")), backups);
        }
    }

    @Test
    void lockedFileIsLeftToItsOwner() throws IOException {
        Path file = Files.writeString(dir.resolve(".claude.json"), "{\"a\":1}");
        Path lock = Files.createDirectory(dir.resolve(".claude.json.lock"));

        assertThrows(IOException.class, () -> ClaudeStateFile.hideDiffPanel(file));

        assertEquals("{\"a\":1}", Files.readString(file));
        assertTrue(Files.isDirectory(lock), "someone else's lock stays");
    }

    @Test
    void lockDoesNotMatterWhenThereIsNothingToWrite() throws IOException {
        String content = "{\"diffSidebarOpen\": true}";
        Path file = Files.writeString(dir.resolve(".claude.json"), content);
        Files.createDirectory(dir.resolve(".claude.json.lock"));

        assertDoesNotThrow(() -> ClaudeStateFile.hideDiffPanel(file));

        assertEquals(content, Files.readString(file));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // symlinks and POSIX permissions
    void ownLockIsReleasedWhenTheWriteFails() throws IOException {
        // The lock is made beside the link, the new content beside the target
        Path readOnly = Files.createDirectory(dir.resolve("target"));
        Path target = Files.writeString(readOnly.resolve("real.json"), "{\"a\":1}");
        Path link = Files.createSymbolicLink(dir.resolve(".claude.json"), target);
        assertTrue(readOnly.toFile().setWritable(false));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(readOnly)); // root

            assertThrows(IOException.class, () -> ClaudeStateFile.hideDiffPanel(link));

            assertFalse(Files.exists(dir.resolve(".claude.json.lock")));
            assertEquals("{\"a\":1}", Files.readString(target));
        } finally {
            readOnly.toFile().setWritable(true);
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // symlinks
    void danglingSymlinkIsNotReplaced() throws IOException {
        Path link = Files.createSymbolicLink(dir.resolve(".claude.json"), dir.resolve("unmounted"));

        assertThrows(IOException.class, () -> ClaudeStateFile.hideDiffPanel(link));

        assertTrue(Files.isSymbolicLink(link));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // symlinks
    void symlinkedFileIsNotWrittenWhileItsTargetIsLocked() throws IOException {
        Path targetDir = Files.createDirectory(dir.resolve("target"));
        Path target = Files.writeString(targetDir.resolve("real.json"), "{\"a\":1}");
        Path link = Files.createSymbolicLink(dir.resolve(".claude.json"), target);
        // Held by a session that uses the target path
        Path lock = Files.createDirectory(targetDir.resolve("real.json.lock"));

        assertThrows(IOException.class, () -> ClaudeStateFile.hideDiffPanel(link));

        assertEquals("{\"a\":1}", Files.readString(target));
        assertTrue(Files.isDirectory(lock), "someone else's lock stays");
        assertFalse(Files.exists(dir.resolve(".claude.json.lock")), "our own is released");
    }

    @Test
    void relativeConfigDirIsResolvedAsTheSessionSeesIt() throws IOException {
        Map<String, String> env = Map.of("CLAUDE_CONFIG_DIR", "cfg");

        assertEquals(dir.resolve("cfg/.claude.json"), ClaudeStateFile.path(env, dir.toString()));

        Path legacy = Files.createDirectories(dir.resolve("cfg")).resolve(".config.json");
        Files.writeString(legacy, "{}");
        assertEquals(legacy, ClaudeStateFile.path(env, dir.toString()));
    }

    @Test
    void pathFollowsTheProcessEnvironment() {
        // Absolute on every platform, unlike a literal such as /home/u
        Path home = dir.resolve("home");
        Path profile = dir.resolve("win");
        Path cfg = dir.resolve("cfg");
        Map<String, String> homes = Map.of("HOME", home.toString(), "USERPROFILE", profile.toString());
        assertEquals(home.resolve(".claude.json"), path(homes, false));
        assertEquals(profile.resolve(".claude.json"), path(homes, true));
        assertEquals(cfg.resolve(".claude.json"),
                path(Map.of("CLAUDE_CONFIG_DIR", cfg.toString(), "HOME", home.toString()), false));
        assertEquals(home.resolve(".claude.json"),
                path(Map.of("CLAUDE_CONFIG_DIR", "", "HOME", home.toString()), false));
        assertEquals(Path.of(System.getProperty("user.home"), ".claude.json"),
                path(Map.of("HOME", ""), false));
    }

    /** The session directory does not matter for absolute paths. */
    private Path path(Map<String, String> env, boolean windows) {
        return ClaudeStateFile.path(env, dir.resolve("session").toString(), windows);
    }

    @Test
    void olderConfigFileWinsUnlessEmpty() throws IOException {
        Map<String, String> home = Map.of("HOME", dir.toString());
        Map<String, String> profile = Map.of("CLAUDE_CONFIG_DIR", dir.resolve("p").toString());
        Path inHome = Files.createDirectories(dir.resolve(".claude")).resolve(".config.json");
        Path inProfile = Files.createDirectories(dir.resolve("p")).resolve(".config.json");

        Files.writeString(inHome, "");
        assertEquals(dir.resolve(".claude.json"), path(home, false));

        Files.writeString(inHome, "{}");
        Files.writeString(inProfile, "{}");
        assertEquals(inHome, path(home, false));
        assertEquals(inProfile, path(profile, false));
    }
}

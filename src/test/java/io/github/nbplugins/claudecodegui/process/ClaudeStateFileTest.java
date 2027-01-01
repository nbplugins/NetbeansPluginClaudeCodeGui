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
    void emptyContentGetsAnObjectWithTheKey() throws IOException {
        String expected = "{\n  \"diffSidebarOpen\": false\n}\n";
        assertEquals(expected, hideIn(""));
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
    void pathFollowsTheProcessEnvironment() {
        assertEquals(Path.of("/cfg", ".claude.json"), ClaudeStateFile.path(
                Map.of("CLAUDE_CONFIG_DIR", "/cfg", "HOME", "/home/u")));
        assertEquals(Path.of("/home/u", ".claude.json"), ClaudeStateFile.path(
                Map.of("CLAUDE_CONFIG_DIR", "", "HOME", "/home/u")));
        assertEquals(Path.of("/users/w", ".claude.json"), ClaudeStateFile.path(
                Map.of("USERPROFILE", "/users/w")));
        assertEquals(Path.of(System.getProperty("user.home"), ".claude.json"),
                ClaudeStateFile.path(Map.of()));
    }
}

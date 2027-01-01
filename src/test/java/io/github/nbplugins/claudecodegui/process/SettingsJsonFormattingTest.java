package io.github.nbplugins.claudecodegui.process;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Rewriting {@code settings.local.json} must keep the user's formatting.
 */
class SettingsJsonFormattingTest {

    private static final String USER = """
            {
              "env": {
                "A": "1"
              },
              "sandbox": {},
              "extra": []
            }
            """;

    @TempDir
    Path dir;

    private Path write(String content) throws IOException {
        Path cfg = dir.resolve(".claude/settings.local.json");
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, content, StandardCharsets.UTF_8);
        return cfg;
    }

    private static String read(Path cfg) throws IOException {
        return Files.readString(cfg, StandardCharsets.UTF_8);
    }

    @Test
    void mergeAndCleanupKeepTheUsersFormatting() throws IOException {
        Path cfg = write(USER);

        ClaudeProcess.writeSettingsLocalJson(dir.toString(), 28991, null);
        String merged = read(cfg);
        assertTrue(merged.startsWith(USER.substring(0, USER.length() - "\n}\n".length()) + ",\n  \"hooks\": {\n"),
                merged);
        assertTrue(merged.endsWith("\n}\n"), merged);

        ClaudeProcess.cleanupSettingsLocalJson(dir.toString());
        assertEquals(USER, read(cfg));
    }

    @Test
    void indentAndLineEndingsAreTakenFromTheFile() throws IOException {
        String user = "{\r\n\t\"env\": {\r\n\t\t\"A\": \"1\"\r\n\t}\r\n}";
        Path cfg = write(user);

        ClaudeProcess.writeSettingsLocalJson(dir.toString(), 28991, null);
        String merged = read(cfg);
        assertTrue(merged.contains("\r\n\t\"hooks\": {\r\n\t\t\"PreToolUse\": ["), merged);
        assertFalse(merged.replace("\r\n", "").contains("\n"), merged);
        assertFalse(merged.endsWith("\n"), merged);

        ClaudeProcess.cleanupSettingsLocalJson(dir.toString());
        assertEquals(user, read(cfg));
    }

    @Test
    void newAndSingleLineFilesAreWrittenMultiline() throws IOException {
        ClaudeProcess.writeSettingsLocalJson(dir.toString(), 28991, null);
        Path cfg = dir.resolve(".claude/settings.local.json");
        assertTrue(read(cfg).startsWith("{\n  \"hooks\": {\n"), read(cfg));

        write("{\"env\":{\"A\":\"1\"}}");
        ClaudeProcess.writeSettingsLocalJson(dir.toString(), 28991, null);
        assertTrue(read(cfg).startsWith("{\n  \"env\": {\n    \"A\": \"1\"\n  },\n"), read(cfg));
        assertTrue(read(cfg).endsWith("\n}\n"), read(cfg));
    }

    @Test
    void arraysWithContentKeepTheirLayout() throws IOException {
        String user = """
                {
                  "permissions": {
                    "allow": [
                      "Bash(ls:*)",
                      "Read"
                    ],
                    "deny": [
                      "WebFetch"
                    ]
                  }
                }
                """;
        Path cfg = write(user);

        ClaudeProcess.writeSettingsLocalJson(dir.toString(), 28991, null);
        ClaudeProcess.cleanupSettingsLocalJson(dir.toString());

        assertEquals(user, read(cfg));
    }

    @Test
    void unreadableFilesAreLeftUntouched() throws IOException {
        for (String user : new String[] {
                "{\n  // note\n  \"a\": 1\n}\n",
                "{\n  \"a\": 1,\n}\n",
                "{\n  \"a\": 1\n}\nleftover\n",
                "{\n  \"hooks\": null\n}\n",
                "{\n  \"permissions\": []\n}\n",
                "[]\n"}) {
            Path cfg = write(user);

            assertThrows(IOException.class,
                    () -> ClaudeProcess.writeSettingsLocalJson(dir.toString(), 28991, null), user);
            assertEquals(user, read(cfg));

            assertThrows(IOException.class,
                    () -> ClaudeProcess.cleanupSettingsLocalJson(dir.toString()), user);
            assertEquals(user, read(cfg));
        }
    }

    @Test
    void byteOrderMarkIsAcceptedAndKept() throws IOException {
        String user = "\uFEFF" + USER;
        Path cfg = write(user);
        Object owner = new Object();

        ClaudeProcess.writeSettingsLocalJson(dir.toString(), 28991, null);
        ClaudeProcess.applyPlanModeSetting(dir.toString(), true, owner);
        assertTrue(read(cfg).startsWith("\uFEFF{\n"), read(cfg));
        ClaudeProcess.restorePlanModeSetting(dir.toString(), owner);
        ClaudeProcess.cleanupSettingsLocalJson(dir.toString());

        assertEquals(user, read(cfg));
    }

    @Test
    void irregularFilesDoNotMisleadTheStyleDetection() throws IOException {
        // The first indented line is a nested one
        Path cfg = write("{ \"env\": {\n    \"A\": \"1\"\n  },\n  \"b\": 1\n}\n");
        ClaudeProcess.writeSettingsLocalJson(dir.toString(), 28991, null);
        assertTrue(read(cfg).contains("\n  \"b\": 1,\n"), read(cfg));

        // One stray CRLF in an LF file
        write("{\r\n  \"a\": 1,\n  \"b\": 2\n}\n");
        ClaudeProcess.writeSettingsLocalJson(dir.toString(), 28991, null);
        assertFalse(read(cfg).contains("\r"), read(cfg));

        // Several lines without any indent, no final newline
        write("{\n\"a\": 1\n}");
        ClaudeProcess.writeSettingsLocalJson(dir.toString(), 28991, null);
        assertTrue(read(cfg).startsWith("{\n  \"a\": 1,\n"), read(cfg));
        assertFalse(read(cfg).endsWith("\n"), read(cfg));
    }

    @Test
    void planModeSettingKeepsTheUsersFormatting() throws IOException {
        Path cfg = write(USER);
        Object owner = new Object();

        ClaudeProcess.applyPlanModeSetting(dir.toString(), true, owner);
        assertTrue(read(cfg).contains(
                "\n  \"enabledPlugins\": {\n    \"cc-plugin-plan@builtin\": false\n  }\n}\n"), read(cfg));

        ClaudeProcess.restorePlanModeSetting(dir.toString(), owner);
        assertEquals(USER, read(cfg));
    }
}

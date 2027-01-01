package io.github.nbplugins.claudecodegui.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClaudeProcessPlanModeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KEY = "cc-plugin-plan@builtin";

    @TempDir
    Path dir;

    private Path cfg() {
        return dir.resolve(".claude").resolve("settings.local.json");
    }

    private void write(String json) throws IOException {
        Files.createDirectories(cfg().getParent());
        Files.writeString(cfg(), json);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void absentKeyIsWrittenThenFileRemoved(boolean enabled) throws IOException {
        ClaudeProcess.applyPlanModeSetting(dir.toString(), enabled, this);
        assertEquals(!enabled, MAPPER.readTree(cfg().toFile()).get("enabledPlugins").get(KEY).asBoolean());
        ClaudeProcess.restorePlanModeSetting(dir.toString(), this);
        assertFalse(Files.exists(cfg()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "true,true", "true,false", "false,true", "false,false"})
    void userValueAndOtherEntriesAreRestored(String userAndSetting) throws IOException {
        String[] p = userAndSetting.split(",");
        String original = "{\"model\":\"x\",\"enabledPlugins\":{\"other@m\":true,\""
                + KEY + "\":" + p[0] + "}}";
        write(original);
        boolean enabled = Boolean.parseBoolean(p[1]);

        ClaudeProcess.applyPlanModeSetting(dir.toString(), enabled, this);
        ClaudeProcess.applyPlanModeSetting(dir.toString(), enabled, this);
        assertEquals(!enabled, MAPPER.readTree(cfg().toFile()).get("enabledPlugins").get(KEY).asBoolean());

        ClaudeProcess.restorePlanModeSetting(dir.toString(), this);
        assertEquals(MAPPER.readTree(original), MAPPER.readTree(cfg().toFile()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[]"})
    void unreadableFileIsLeftAlone(String content) throws IOException {
        write(content);
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> ClaudeProcess.applyPlanModeSetting(dir.toString(), true, this));
        assertEquals(content, Files.readString(cfg()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void overrideStaysUntilLastSessionReleasesIt(boolean firstStopsFirst) throws IOException {
        Object first = new Object();
        Object second = new Object();
        ClaudeProcess.applyPlanModeSetting(dir.toString(), true, first);
        ClaudeProcess.applyPlanModeSetting(dir.toString(), true, second);
        Object stopped = firstStopsFirst ? first : second;

        ClaudeProcess.restorePlanModeSetting(dir.toString(), stopped);
        ClaudeProcess.restorePlanModeSetting(dir.toString(), stopped);
        assertFalse(MAPPER.readTree(cfg().toFile()).get("enabledPlugins").get(KEY).asBoolean());

        ClaudeProcess.restorePlanModeSetting(dir.toString(), firstStopsFirst ? second : first);
        assertFalse(Files.exists(cfg()));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // creating a symbolic link needs extra rights there
    void differentSpellingsOfOneDirectoryShareTheOverride() throws IOException {
        Path project = Files.createDirectory(dir.resolve("project"));
        Path link = Files.createSymbolicLink(dir.resolve("link"), project);
        Path file = project.resolve(".claude").resolve("settings.local.json");
        String[] spellings = {project.toString(), project + "/.", link.toString()};

        for (String spelling : spellings) {
            ClaudeProcess.applyPlanModeSetting(spelling, true, spelling);
        }
        ClaudeProcess.restorePlanModeSetting(spellings[0], spellings[0]);
        ClaudeProcess.restorePlanModeSetting(spellings[1], spellings[1]);
        assertFalse(MAPPER.readTree(file.toFile()).get("enabledPlugins").get(KEY).asBoolean());

        ClaudeProcess.restorePlanModeSetting(spellings[2], spellings[2]);
        assertFalse(Files.exists(file));
    }

    private boolean value() throws IOException {
        return MAPPER.readTree(cfg().toFile()).get("enabledPlugins").get(KEY).asBoolean();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void valueLeftByADeadIdeIsNotTakenForTheUsers(boolean enabledBefore) throws IOException {
        ClaudeProcess.applyPlanModeSetting(dir.toString(), enabledBefore, "old");
        ClaudeProcess.forgetPlanModeSettings();

        ClaudeProcess.applyPlanModeSetting(dir.toString(), true, "new");
        ClaudeProcess.restorePlanModeSetting(dir.toString(), "new");

        assertFalse(Files.exists(cfg()));
    }

    @Test
    void shutdownRestoresWhatSessionsStillHold() throws IOException {
        ClaudeProcess.applyPlanModeSetting(dir.toString(), true, "open tab");
        ClaudeProcess.restoreAllPlanModeSettings();
        assertFalse(Files.exists(cfg()));
    }

    @Test
    void valueChangedDuringTheSessionIsKept() throws IOException {
        ClaudeProcess.applyPlanModeSetting(dir.toString(), true, this);
        write("{\"enabledPlugins\":{\"" + KEY + "\":true}}");
        ClaudeProcess.restorePlanModeSetting(dir.toString(), this);
        assertTrue(value());
    }

    @Test
    void failedRestoreKeepsTheOriginalValue() throws IOException {
        write("{\"enabledPlugins\":{\"" + KEY + "\":true}}");
        ClaudeProcess.applyPlanModeSetting(dir.toString(), true, this);
        String written = Files.readString(cfg());
        write("half written");
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> ClaudeProcess.restorePlanModeSetting(dir.toString(), this));

        write(written);
        ClaudeProcess.restoreAllPlanModeSettings();
        assertTrue(value());
    }

    @Test
    void failedStartReleasesTheOverride() {
        String previous = ClaudeCodePreferences.getClaudeExecutablePath();
        ClaudeCodePreferences.setClaudeExecutablePath(dir.resolve("no-such-claude").toString());
        ClaudeCodePreferences.setDiffPanelHidden(false); // not the developer's ~/.claude.json
        try {
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                    () -> new ClaudeProcess().start(dir.toString(), null));
            assertFalse(Files.exists(cfg()));
        } finally {
            ClaudeCodePreferences.setClaudeExecutablePath(previous);
            ClaudeCodePreferences.setDiffPanelHidden(ClaudeCodePreferences.DEFAULT_HIDE_DIFF_PANEL);
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS) // relies on POSIX permissions
    void failedWriteKeepsTheEarlierRecord() throws IOException {
        ClaudeProcess.applyPlanModeSetting(dir.toString(), true, "first");
        assertTrue(cfg().toFile().setWritable(false));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(cfg())); // root
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                    () -> ClaudeProcess.applyPlanModeSetting(dir.toString(), false, "second"));
        } finally {
            cfg().toFile().setWritable(true);
        }

        ClaudeProcess.restorePlanModeSetting(dir.toString(), "first");

        assertFalse(Files.exists(cfg()));
    }

    @Test
    void damagedRecordIsIgnored() throws IOException {
        java.nio.file.Path file = dir.toRealPath().resolve(".claude").resolve("settings.local.json");
        String key = java.util.UUID.nameUUIDFromBytes(
                file.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        ClaudeCodePreferences.setPlanOverrideRecord(key, "{\"writ");

        ClaudeProcess.applyPlanModeSetting(dir.toString(), true, this);
        assertFalse(value());

        ClaudeProcess.restorePlanModeSetting(dir.toString(), this);
        assertFalse(Files.exists(cfg()));
    }
}

package io.github.nbplugins.claudecodegui.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
}

package io.github.nbplugins.claudecodegui.process;

import io.github.nbplugins.claudecodegui.settings.ClaudeProfile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * What the user is told when {@code settings.local.json} cannot be updated,
 * at session start and stop.
 */
class SettingsWarningTest {

    private record Warning(String title, String details) {
    }

    private final List<Warning> warnings = new ArrayList<>();
    private final Object owner = new Object();

    @TempDir
    Path dir;

    /** Drops what a failed restore leaves in memory and in the preferences. */
    @AfterEach
    void forgetOverrides() throws IOException {
        if (Files.isDirectory(dir.resolve(".claude"))) {
            Files.deleteIfExists(dir.resolve(".claude/settings.local.json"));
        }
        ClaudeProcess.restoreAllPlanModeSettings();
    }

    private Path write(byte[] content) throws IOException {
        Path cfg = dir.resolve(".claude/settings.local.json");
        Files.createDirectories(cfg.getParent());
        Files.write(cfg, content);
        return cfg;
    }

    private Path write(String content) throws IOException {
        return write(content.getBytes(StandardCharsets.UTF_8));
    }

    private void install(Integer port, ClaudeProfile profile) {
        ClaudeProcess.installSettings(dir.toString(), port, profile, true, owner,
                (title, details) -> warnings.add(new Warning(title, details)));
    }

    private void remove() {
        ClaudeProcess.removeSettings(dir.toString(), owner,
                (title, details) -> warnings.add(new Warning(title, details)));
    }

    private static Stream<Arguments> unreadable() {
        return Stream.of(
                arguments("{ // note\n}", "invalid JSON at line 1"),
                arguments("{}\nleftover", "invalid JSON at line 2"),
                arguments("{\"hooks\": null}", "a setting has an unexpected type"),
                arguments("[]", "it does not hold a JSON object"));
    }

    @ParameterizedTest
    @MethodSource("unreadable")
    void startWarnsInPlainWordsAndTouchesNothing(String content, String reason) throws IOException {
        Path cfg = write(content);

        install(28991, null);

        assertEquals(content, Files.readString(cfg, StandardCharsets.UTF_8));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).title().contains(dir.getFileName().toString()), warnings.toString());
        String details = warnings.get(0).details();
        assertTrue(details.contains(reason), details);
        assertTrue(details.contains(cfg.toString()), details);
        assertFalse(details.contains("com.fasterxml"), details);
        assertFalse(details.contains("API key"), details);

        // Nothing of ours is in the file, so stopping has nothing to report
        remove();
        assertEquals(1, warnings.size(), warnings.toString());
        assertEquals(content, Files.readString(cfg, StandardCharsets.UTF_8));
    }

    @Test
    void invalidEncodingIsNamed() throws IOException {
        write(new byte[] {'{', '"', (byte) 0xC0, '"', '}'});

        install(28991, null);

        assertTrue(warnings.get(0).details().contains("it is not valid UTF-8"), warnings.toString());
        assertArrayEquals(new byte[] {'{', '"', (byte) 0xC0, '"', '}'},
                Files.readAllBytes(dir.resolve(".claude/settings.local.json")));
    }

    @Test
    void startMentionsTheApiKeyThatIsNotDelivered() throws IOException {
        write("{ // note\n}");
        ClaudeProfile profile = new ClaudeProfile();
        profile.setApiKey("sk-test");

        install(28991, profile);

        assertTrue(warnings.get(0).details().contains("API key"), warnings.toString());
        assertFalse(warnings.get(0).details().contains("sk-test"), warnings.toString());
    }

    @Test
    void planModeFailureIsReportedWithoutTheMcpServer() throws IOException {
        write("{ // note\n}");

        install(null, null);

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).details().contains("plan mode"), warnings.toString());
    }

    @Test
    void stopWarnsWhenThePluginsEntriesStayBehind() throws IOException {
        ClaudeProfile profile = new ClaudeProfile();
        profile.setApiKey("sk-test");
        install(28991, profile);
        assertTrue(warnings.isEmpty(), warnings.toString());
        Path cfg = dir.resolve(".claude/settings.local.json");
        String broken = "// note\n" + Files.readString(cfg, StandardCharsets.UTF_8);
        write(broken);

        remove();

        assertEquals(broken, Files.readString(cfg, StandardCharsets.UTF_8));
        assertEquals(1, warnings.size(), warnings.toString());
        String details = warnings.get(0).details();
        assertTrue(details.contains("could not be updated"), details);
        assertTrue(details.contains("apiKeyHelper"), details);
        assertTrue(details.contains("start and stop a session"), details);
        assertFalse(details.contains("sk-test"), details);
    }

    @Test
    void stopAdviceDoesNotTellToRemoveTheUsersOwnSetting() throws IOException {
        Path cfg = write("{\"enabledPlugins\": {\"cc-plugin-plan@builtin\": true}}");
        install(28991, null);
        write("// note\n" + Files.readString(cfg, StandardCharsets.UTF_8));

        remove();

        String details = warnings.get(0).details();
        assertFalse(details.contains("cc-plugin-plan"), details);
        assertFalse(details.contains("API key"), details);

        // The advice works: once fixed, the next session cleans up by itself
        write(Files.readString(cfg, StandardCharsets.UTF_8).substring("// note\n".length()));
        install(28991, null);
        remove();
        assertEquals(1, warnings.size(), warnings.toString());
        String cleaned = Files.readString(cfg, StandardCharsets.UTF_8);
        assertFalse(cleaned.contains("127.0.0.1"), cleaned);
        assertTrue(cleaned.contains("\"cc-plugin-plan@builtin\": true"), cleaned);
    }

    @Test
    void readOnlyFileIsReportedAsNotUpdated() throws IOException {
        Path cfg = write("{}");
        assertTrue(cfg.toFile().setWritable(false));
        try {
            assumeFalse(Files.isWritable(cfg));

            install(28991, null);

            String details = warnings.get(0).details();
            assertTrue(details.contains("could not be updated: access denied."), details);
        } finally {
            cfg.toFile().setWritable(true);
        }
    }

    @Test
    void reasonsThatAreNotAboutTheContentAreNamed() throws IOException {
        Files.writeString(dir.resolve(".claude"), "a file, not a directory");

        install(28991, null);

        String details = warnings.get(0).details();
        assertTrue(details.contains("a file is in the way of the .claude directory"), details);
    }

    @Test
    void textThatCannotBeWrittenIsNotBlamedOnTheEncodingOfTheFile() throws IOException {
        write("{\"a\": \"\\ud83d\"}");

        install(28991, null);

        String details = warnings.get(0).details();
        assertTrue(details.contains("cannot be written as UTF-8"), details);
    }

    @Test
    void cleanSessionWarnsNothing() {
        install(28991, null);
        remove();

        assertTrue(warnings.isEmpty(), warnings.toString());
        assertFalse(Files.exists(dir.resolve(".claude/settings.local.json")));
    }
}

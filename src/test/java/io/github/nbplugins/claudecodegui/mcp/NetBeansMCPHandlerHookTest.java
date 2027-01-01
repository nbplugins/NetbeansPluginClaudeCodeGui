package io.github.nbplugins.claudecodegui.mcp;

import io.github.nbplugins.claudecodegui.model.ClaudeSessionModel;
import io.github.nbplugins.claudecodegui.model.EditMode;
import io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences;
import io.github.nbplugins.claudecodegui.settings.FileEditGuardMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link NetBeansMCPHandler#handlePreToolUse} auto-allow logic.
 *
 * <p>Verifies the fast-path decisions made before opening a diff dialog:
 * <ul>
 *   <li>{@link EditMode#BYPASS_PERMISSIONS} — auto-allows everything</li>
 *   <li>{@link EditMode#ACCEPT_EDITS} — auto-allows only files inside {@code cwd}</li>
 *   <li>Other modes — fall through (in test: future never completes via dialog)</li>
 * </ul>
 *
 * <p>The handler under test is constructed via {@link #handler}, which wraps the
 * real {@link NetBeansMCPHandler} but throws if a diff dialog would be opened
 * (i.e. we never expect the slow path in these tests).
 */
class NetBeansMCPHandlerHookTest {

    private static final String CWD       = "/tmp/test-project";
    private static final String FILE_INSIDE  = "/tmp/test-project/src/Foo.java";
    private static final String FILE_OUTSIDE = "/tmp/other-project/Bar.java";

    private NetBeansMCPHandler handler;

    @BeforeEach
    void setUp() {
        ClaudeSessionModel.EDIT_MODE_REGISTRY.clear();
        ClaudeCodePreferences.setFileEditGuardMode(FileEditGuardMode.GUARD);
        handler = new NetBeansMCPHandler();
    }

    @AfterEach
    void tearDown() {
        ClaudeCodePreferences.setFileEditGuardMode(ClaudeCodePreferences.DEFAULT_FILE_EDIT_GUARD);
        ClaudeSessionModel.EDIT_MODE_REGISTRY.clear();
    }

    // -------------------------------------------------------------------------
    // bypassPermissions — auto-allow regardless of file location
    // -------------------------------------------------------------------------

    @Test
    void bypassPermissionsAutoAllowsFileInsideProject() throws Exception {
        ClaudeSessionModel.EDIT_MODE_REGISTRY.put(CWD, EditMode.BYPASS_PERMISSIONS);

        CompletableFuture<String> future = handler.handlePreToolUse(editJson(FILE_INSIDE));

        // Future must complete immediately (no dialog)
        assertTrue(future.isDone(), "Future must be completed immediately in bypassPermissions mode");
        String result = future.get(1, TimeUnit.SECONDS);
        assertTrue(result.contains("\"allow\""), "Response must be allow, got: " + result);
    }

    @Test
    void bypassPermissionsAutoAllowsFileOutsideProject() throws Exception {
        ClaudeSessionModel.EDIT_MODE_REGISTRY.put(CWD, EditMode.BYPASS_PERMISSIONS);

        CompletableFuture<String> future = handler.handlePreToolUse(editJson(FILE_OUTSIDE));

        assertTrue(future.isDone(), "Future must be completed immediately in bypassPermissions mode");
        String result = future.get(1, TimeUnit.SECONDS);
        assertTrue(result.contains("\"allow\""),
                "bypassPermissions must allow files outside project, got: " + result);
    }

    // -------------------------------------------------------------------------
    // auto mode — auto-allow regardless of location
    // -------------------------------------------------------------------------

    @Test
    void autoModeAutoAllowsFileInsideProject() throws Exception {
        ClaudeSessionModel.EDIT_MODE_REGISTRY.put(CWD, EditMode.AUTO);

        CompletableFuture<String> future = handler.handlePreToolUse(editJson(FILE_INSIDE));

        assertTrue(future.isDone(), "Future must be completed immediately in auto mode");
        String result = future.get(1, TimeUnit.SECONDS);
        assertTrue(result.contains("\"allow\""), "auto mode must allow files inside project, got: " + result);
    }

    @Test
    void autoModeAutoAllowsFileOutsideProject() throws Exception {
        ClaudeSessionModel.EDIT_MODE_REGISTRY.put(CWD, EditMode.AUTO);

        CompletableFuture<String> future = handler.handlePreToolUse(editJson(FILE_OUTSIDE));

        assertTrue(future.isDone(), "Future must be completed immediately in auto mode");
        String result = future.get(1, TimeUnit.SECONDS);
        assertTrue(result.contains("\"allow\""),
                "auto mode must allow files outside project (unconditional), got: " + result);
    }

    // -------------------------------------------------------------------------
    // acceptEdits — auto-allow only inside cwd
    // -------------------------------------------------------------------------

    @Test
    void acceptEditsAutoAllowsFileInsideProject() throws Exception {
        ClaudeSessionModel.EDIT_MODE_REGISTRY.put(CWD, EditMode.ACCEPT_EDITS);

        CompletableFuture<String> future = handler.handlePreToolUse(editJson(FILE_INSIDE));

        assertTrue(future.isDone(), "Future must be completed immediately for file inside cwd");
        String result = future.get(1, TimeUnit.SECONDS);
        assertTrue(result.contains("\"allow\""), "Response must be allow, got: " + result);
    }

    @Test
    void acceptEditsDoesNotAutoAllowFileOutsideProject() throws Exception {
        ClaudeSessionModel.EDIT_MODE_REGISTRY.put(CWD, EditMode.ACCEPT_EDITS);

        CompletableFuture<String> future = handler.handlePreToolUse(editJson(FILE_OUTSIDE));

        // In headless tests FileDiffOpener.open() cannot open a tab → exception caught →
        // returns hookAskJson(). Either way the response must NOT be "allow".
        assertTrue(future.isDone());
        String result = future.get(1, TimeUnit.SECONDS);
        assertFalse(result.contains("\"allow\""),
                "acceptEdits must not auto-allow files outside project, got: " + result);
    }

    // -------------------------------------------------------------------------
    // No registry entry → fall through to diff dialog
    // -------------------------------------------------------------------------

    @Test
    void noRegistryEntryDoesNotAutoAllow() throws Exception {
        // No entry for CWD — default mode: must not auto-allow
        CompletableFuture<String> future = handler.handlePreToolUse(editJson(FILE_INSIDE));

        // In headless tests FileDiffOpener.open() cannot open a tab → exception caught →
        // returns hookAskJson(). Either way the response must NOT be "allow".
        assertTrue(future.isDone());
        String result = future.get(1, TimeUnit.SECONDS);
        assertFalse(result.contains("\"allow\""),
                "Without a registry entry the handler must not auto-allow, got: " + result);
    }

    // -------------------------------------------------------------------------
    // bypassPermissions — hook cwd is a subdirectory of the registered session root
    // -------------------------------------------------------------------------

    @Test
    void bypassPermissionsAutoAllowsWhenHookCwdIsSubdirectory() throws Exception {
        // Session was started at CWD; Claude cd'd into a subdirectory and sends hook with that cwd
        ClaudeSessionModel.EDIT_MODE_REGISTRY.put(CWD, EditMode.BYPASS_PERMISSIONS);
        String subCwd = CWD + "/submodules/Kotlin";

        CompletableFuture<String> future = handler.handlePreToolUse(editJsonWithCwd(FILE_INSIDE, subCwd));

        assertTrue(future.isDone(), "Future must be completed immediately in bypassPermissions mode even with subdirectory cwd");
        String result = future.get(1, TimeUnit.SECONDS);
        assertTrue(result.contains("\"allow\""),
                "bypassPermissions must auto-allow when hook cwd is a subdirectory of registered session root, got: " + result);
    }

    @Test
    void acceptEditsAutoAllowsInsideProjectWhenHookCwdIsSubdirectory() throws Exception {
        ClaudeSessionModel.EDIT_MODE_REGISTRY.put(CWD, EditMode.ACCEPT_EDITS);
        String subCwd = CWD + "/submodules/Kotlin";

        CompletableFuture<String> future = handler.handlePreToolUse(editJsonWithCwd(FILE_INSIDE, subCwd));

        assertTrue(future.isDone(), "Future must be completed immediately for file inside project when hook cwd is subdirectory");
        String result = future.get(1, TimeUnit.SECONDS);
        assertTrue(result.contains("\"allow\""),
                "acceptEdits must auto-allow files inside project even when hook cwd is a subdirectory, got: " + result);
    }

    // -------------------------------------------------------------------------
    // Bash: the file edit guard
    // -------------------------------------------------------------------------

    @Test
    void ordinaryBashGetsNoDecisionInEveryMode() throws Exception {
        for (EditMode mode : EditMode.values()) {
            assertEquals("{}", bash("ls", mode), mode.key());
        }
    }

    @Test
    void shellEditIsRejectedInPlanAndManualModes() throws Exception {
        assertTrue(bash("sed -i s/a/b/ f.txt", EditMode.DEFAULT).contains("\"deny\""));
        assertTrue(bash("sed -i s/a/b/ f.txt", EditMode.PLAN).contains("\"deny\""));
    }

    @Test
    void shellEditPassesInPermissiveModes() throws Exception {
        assertEquals("{}", bash("sed -i s/a/b/ f.txt", EditMode.ACCEPT_EDITS));
        assertEquals("{}", bash("sed -i s/a/b/ f.txt", EditMode.AUTO));
        assertEquals("{}", bash("sed -i s/a/b/ f.txt", EditMode.BYPASS_PERMISSIONS));
    }

    @Test
    void bulkEditIsRejectedOnlyByTheStrictGuard() throws Exception {
        assertEquals("{}", bash("sed -i s/a/b/ *.txt", EditMode.DEFAULT));
        ClaudeCodePreferences.setFileEditGuardMode(FileEditGuardMode.STRICT);
        assertTrue(bash("sed -i s/a/b/ *.txt", EditMode.DEFAULT).contains("\"deny\""));
    }

    @Test
    void guardIsInactiveWhenOffOrPromptOnly() throws Exception {
        for (FileEditGuardMode guard : new FileEditGuardMode[] {FileEditGuardMode.OFF, FileEditGuardMode.PROMPT}) {
            ClaudeCodePreferences.setFileEditGuardMode(guard);
            assertEquals("{}", bash("sed -i s/a/b/ f.txt", EditMode.DEFAULT), guard.name());
        }
    }

    @Test
    void rejectionMentionsMassChangesOnlyWhenTheyAreAllowed() throws Exception {
        assertTrue(bash("sed -i s/a/b/ f.txt", EditMode.DEFAULT)
                .contains("\"Use the Edit or Write tool, except for small mass changes of the same kind\""));
        ClaudeCodePreferences.setFileEditGuardMode(FileEditGuardMode.STRICT);
        assertTrue(bash("sed -i s/a/b/ f.txt", EditMode.DEFAULT).contains("\"Use the Edit or Write tool\""));
    }

    @Test
    void guardIsInactiveInAPermissionModeItDoesNotKnow() throws Exception {
        assertEquals("{}", bash("sed -i s/a/b/ f.txt", "dontAsk"));
    }

    private String bash(String command, EditMode mode) throws Exception {
        return bash(command, mode.key());
    }

    private String bash(String command, String mode) throws Exception {
        String json = "{\"tool_name\":\"Bash\",\"tool_input\":{\"command\":\"" + command + "\"},"
                + "\"cwd\":\"" + CWD + "\",\"permission_mode\":\"" + mode + "\"}";
        return handler.handlePreToolUse(json).get(1, TimeUnit.SECONDS);
    }

    // -------------------------------------------------------------------------
    // helpers
    // -------------------------------------------------------------------------

    private static String editJson(String filePath) {
        return editJsonWithCwd(filePath, CWD);
    }

    private static String editJsonWithCwd(String filePath, String cwd) {
        return "{\"tool_name\":\"Edit\","
                + "\"tool_input\":{\"file_path\":\"" + filePath + "\","
                + "\"old_string\":\"x\",\"new_string\":\"y\"},"
                + "\"cwd\":\"" + cwd + "\"}";
    }
}

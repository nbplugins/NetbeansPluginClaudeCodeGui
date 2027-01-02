package io.github.nbplugins.claudecodegui.process;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import io.github.nbplugins.claudecodegui.model.SessionMode;
import io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences;
import io.github.nbplugins.claudecodegui.settings.FileEditGuardMode;
import io.github.nbplugins.claudecodegui.settings.ClaudeProfile;
import io.github.nbplugins.claudecodegui.settings.ClaudeProfileStore;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.openide.awt.NotificationDisplayer;
import org.openbeans.claude.netbeans.ClaudeCodeStatusService;
import org.openide.util.Lookup;

/**
 * Manages a Claude Code CLI session as an interactive PTY process.
 *
 * <p>The process is launched without {@code --print} so that the full Claude
 * TUI (ink/React) runs inside the PTY.  The caller embeds a JediTerm terminal
 * widget that renders the TUI natively.
 *
 * <p><b>settings.local.json lifecycle</b>
 * <p>Before starting the PTY, the plugin writes
 * {@code {workingDir}/.claude/settings.local.json} to register itself as an
 * MCP server and to install a {@code PreToolUse} hook.  The write is a
 * <em>merge</em>: existing user content (other MCP servers, other hooks) is
 * preserved; only the plugin's own keys are added or updated.
 *
 * <p>When the session stops, the plugin removes its keys from the file.  If
 * the file becomes empty after the cleanup it is deleted entirely (this is the
 * normal case when the file did not exist before the session started).  If the
 * file contained user content that content is left intact.
 */
public final class ClaudeProcess {

    private static final Logger LOG =
            Logger.getLogger(ClaudeProcess.class.getName());

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Matcher string the plugin registers in PreToolUse hooks. */
    static final String OUR_HOOK_MATCHER = "Edit|Write|MultiEdit|Bash";

    /** Matcher registered by earlier plugin versions; removed on merge and cleanup. */
    static final String OLD_HOOK_MATCHER = "Edit|Write|MultiEdit";

    /** Matcher for Stop and PermissionRequest hooks (match all). */
    static final String OUR_STOP_MATCHER = ".*";

    /** Key the plugin registers under {@code mcpServers}. */
    static final String OUR_MCP_KEY = "netbeans";

    /** MCP tools the plugin adds to {@code permissions.allow}. */
    static final List<String> OUR_ALLOWED_TOOLS = List.of(
            "mcp__netbeans__show_markdown",
            "mcp__netbeans__show_markdown_file"
    );

    /** Creates a new, idle {@code ClaudeProcess} instance. */
    public ClaudeProcess() {}

    private volatile PtyProcess ptyProcess;
    private String lastCommand = "";

    /** Working directory of the current session; {@code null} when stopped. */
    private volatile String workingDir;

    /** Temp file holding the --mcp-config JSON; {@code null} when not in use. */
    private volatile Path mcpConfigTempFile;

    /** UUID of the active OpenAI proxy session; {@code null} when not using OpenAI proxy. */
    private volatile String openAIProxyUuid;

    /**
     * Effective {@code CLAUDE_CONFIG_DIR} used by the running process (never
     * {@code null} while a process is running).  Defaults to {@code ~/.claude}.
     */
    private volatile Path effectiveConfigDir;

    /**
     * Starts a Claude CLI PTY process in the given working directory using
     * the Default profile (no extra env vars injected).
     *
     * @param workingDir absolute path to the session working directory
     * @return the started {@link PtyProcess}
     * @throws IllegalArgumentException if {@code workingDir} is blank
     * @throws IOException              if the process cannot be launched
     */
    public PtyProcess start(String workingDir) throws IOException {
        return start(workingDir, null);
    }

    /**
     * Starts a Claude CLI PTY process in the given working directory with
     * the supplied connection profile.
     *
     * <p>The profile contributes:
     * <ul>
     *   <li>{@code CLAUDE_CONFIG_DIR} — set to the profile's isolated config
     *       directory for non-Default profiles; not set for the Default profile.</li>
     *   <li>Auth env vars ({@code ANTHROPIC_API_KEY}, etc.) based on the
     *       profile's connection type.</li>
     *   <li>Proxy env vars based on the profile's proxy mode.</li>
     *   <li>Any extra env vars configured on the profile.</li>
     * </ul>
     *
     * @param workingDir absolute path to the session working directory
     * @param profile    connection profile to apply; {@code null} uses Default behaviour
     * @return the started {@link PtyProcess}
     * @throws IllegalArgumentException if {@code workingDir} is blank
     * @throws IOException              if the process cannot be launched
     */
    public PtyProcess start(String workingDir, ClaudeProfile profile) throws IOException {
        return start(workingDir, profile, "");
    }

    /**
     * Starts a Claude CLI PTY process with extra CLI arguments appended to the command.
     *
     * @param workingDir    absolute path to the session working directory
     * @param profile       connection profile; {@code null} uses Default behaviour
     * @param extraCliArgs  extra CLI arguments string (may be blank)
     * @return the started {@link PtyProcess}
     * @throws IllegalArgumentException if {@code workingDir} is blank
     * @throws IOException              if the process cannot be launched
     */
    public PtyProcess start(String workingDir, ClaudeProfile profile, String extraCliArgs) throws IOException {
        return start(workingDir, profile, extraCliArgs, SessionMode.NEW, null);
    }

    /**
     * Starts a Claude CLI PTY process with session mode support.
     *
     * @param workingDir      absolute path to the session working directory
     * @param profile         connection profile; {@code null} uses Default behaviour
     * @param extraCliArgs    extra CLI arguments string (may be blank)
     * @param mode            how to start: NEW, CONTINUE_LAST, or RESUME_SPECIFIC
     * @param resumeSessionId session ID to resume (only used when mode is RESUME_SPECIFIC)
     * @return the started {@link PtyProcess}
     * @throws IllegalArgumentException if {@code workingDir} is blank
     * @throws IOException              if the process cannot be launched
     */
    public PtyProcess start(String workingDir, ClaudeProfile profile, String extraCliArgs,
                            SessionMode mode, String resumeSessionId) throws IOException {
        if (workingDir == null || workingDir.isBlank()) {
            throw new IllegalArgumentException("workingDir must not be blank");
        }

        // stop() cleans up the previous session's settings.local.json (if any)
        stop();
        this.workingDir = workingDir;

        String executable = ClaudeCodePreferences.resolveClaudeExecutable();

        Map<String, String> env = buildEnv(profile, ClaudeCodePreferences.getProfilesDir());
        effectiveConfigDir = configDirFrom(env);

        if (ClaudeCodePreferences.isDiffPanelHidden()) {
            try {
                ClaudeStateFile.hideDiffPanel(ClaudeStateFile.path(env, workingDir));
            } catch (IOException e) {
                LOG.warning("Could not hide the diff panel in .claude.json: "
                        + SettingsWarnings.reason(e));
            }
        }

        // OpenAI proxy: register session and inject ANTHROPIC_BASE_URL pointing to internal proxy
        if (profile != null
                && profile.getConnectionType() == ClaudeProfile.ConnectionType.OPENAI_PROXY) {
            ClaudeCodeStatusService mcpSvc = Lookup.getDefault().lookup(ClaudeCodeStatusService.class);
            if (mcpSvc != null && mcpSvc.isServerRunning()) {
                String uuid = UUID.randomUUID().toString();
                io.github.nbplugins.claudecodegui.settings.ProxyConfiguration proxyConfig =
                        io.github.nbplugins.claudecodegui.settings.ProxyConfiguration.from(profile);
                if (mcpSvc instanceof io.github.nbplugins.claudecodegui.ClaudeCodeInstaller installer) {
                    // Prefer the profile-id-aware overload so the proxy can look up
                    // per-model experimental prompt-caching settings.
                    installer.registerOpenAIProxy(uuid, profile.getBaseUrl(), profile.getApiKey(),
                            proxyConfig, profile.getId());
                } else {
                    mcpSvc.registerOpenAIProxy(uuid, profile.getBaseUrl(), profile.getApiKey(), proxyConfig);
                }
                openAIProxyUuid = uuid;
                env.put("ANTHROPIC_BASE_URL",
                        "http://127.0.0.1:" + mcpSvc.getServerPort() + "/openai-proxy/" + uuid);
                env.put("ANTHROPIC_AUTH_TOKEN", "sk-proxy-internal");
                disableAutoModeServerCheck(env);
                LOG.info("OpenAI proxy registered: uuid=" + uuid
                        + ", profile=" + profile.getName()
                        + ", target=" + profile.getBaseUrl());
            } else {
                LOG.warning("OpenAI proxy: MCP server not running — proxy cannot be started");
            }
        }

        // ChatGPT subscription: pre-emptively refresh the OAuth token, register the
        // session, and inject ANTHROPIC_BASE_URL pointing to the internal Codex proxy.
        if (profile != null
                && profile.getConnectionType() == ClaudeProfile.ConnectionType.OPENAI_SUBSCRIPTION) {
            ClaudeCodeStatusService mcpSvc = Lookup.getDefault().lookup(ClaudeCodeStatusService.class);
            if (mcpSvc != null && mcpSvc.isServerRunning()) {
                try {
                    String accessToken = new io.github.nbplugins.claudecodegui.chatgptauth.ChatGptTokenManager()
                            .getValidAccessToken(profile);
                    String uuid = UUID.randomUUID().toString();
                    mcpSvc.registerChatgptSubscriptionProxy(uuid, profile.getId(), accessToken,
                            profile.getChatgptAccountId(),
                            io.github.nbplugins.claudecodegui.settings.ProxyConfiguration.from(profile));
                    openAIProxyUuid = uuid;
                    env.put("ANTHROPIC_BASE_URL",
                            "http://127.0.0.1:" + mcpSvc.getServerPort() + "/openai-proxy/" + uuid);
                    env.put("ANTHROPIC_AUTH_TOKEN", "sk-proxy-internal");
                    disableAutoModeServerCheck(env);
                    LOG.info("ChatGPT subscription proxy registered: uuid=" + uuid
                            + ", profile=" + profile.getName());
                } catch (io.github.nbplugins.claudecodegui.chatgptauth.OAuthException e) {
                    LOG.warning("ChatGPT subscription auth failed at session start: " + e.getMessage());
                    throw new IOException("ChatGPT sign-in expired — please re-authenticate in Profile settings: "
                            + e.getMessage(), e);
                }
            } else {
                LOG.warning("ChatGPT subscription proxy: MCP server not running — proxy cannot be started");
            }
        }

        boolean apiKeyHelper = profile != null && !profile.getApiKey().isBlank() && profile.getBaseUrl().isBlank()
                && profile.getConnectionType() != ClaudeProfile.ConnectionType.OPENAI_PROXY
                && profile.getConnectionType() != ClaudeProfile.ConnectionType.OPENAI_SUBSCRIPTION;
        LOG.info("Starting Claude: profile=" + (profile != null ? profile.getName() + " (" + profile.getConnectionType() + ")" : "Default")
                + ", apiKeyHelper=" + (apiKeyHelper ? "SET" : "NOT SET")
                + ", ANTHROPIC_AUTH_TOKEN=" + (!env.getOrDefault("ANTHROPIC_AUTH_TOKEN", "").isBlank() ? "SET" : "NOT SET")
                + ", ANTHROPIC_BASE_URL=" + env.getOrDefault("ANTHROPIC_BASE_URL", "(not set)")
                + ", CLAUDE_CONFIG_DIR=" + env.getOrDefault("CLAUDE_CONFIG_DIR", "(inherited)")
                + ", HTTP_PROXY="  + env.getOrDefault("HTTP_PROXY",  env.getOrDefault("http_proxy",  "(not set)"))
                + ", HTTPS_PROXY=" + env.getOrDefault("HTTPS_PROXY", env.getOrDefault("https_proxy", "(not set)"))
                + ", NO_PROXY="    + env.getOrDefault("NO_PROXY",    env.getOrDefault("no_proxy",    "(not set)"))
                + ", sessionMode=" + mode
                + (mode == SessionMode.RESUME_SPECIFIC ? ", resumeId=" + resumeSessionId : ""));

        List<String> cmd = new ArrayList<>();
        cmd.add(executable);
        ClaudeCodeStatusService mcp = Lookup.getDefault().lookup(ClaudeCodeStatusService.class);
        LOG.fine("MCP service lookup: " + (mcp == null ? "null" : mcp.getClass().getName())
                + ", running=" + (mcp != null && mcp.isServerRunning())
                + ", port=" + (mcp != null ? mcp.getServerPort() : -1));
        if (mcp != null && mcp.isServerRunning()) {
            int port = mcp.getServerPort();
            if (io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences.isMcpEnabled()) {
                // Pass MCP server config via --mcp-config (Claude 2.x no longer reads
                // mcpServers from settings.local.json; --mcp-config works in TUI mode).
                // On Windows, inline JSON gets quote-stripped by CreateProcess, so we
                // write to a temp file and pass the file path instead.
                cmd.add("--mcp-config");
                try {
                    Path tmpCfg = writeMcpConfigTempFile(port);
                    mcpConfigTempFile = tmpCfg;
                    cmd.add(tmpCfg.toAbsolutePath().toString());
                    LOG.info("Passing --mcp-config via temp file: " + tmpCfg);
                } catch (IOException e) {
                    LOG.warning("Could not write --mcp-config temp file, falling back to inline JSON: " + e.getMessage());
                    cmd.add(buildMcpConfigJson(port));
                    LOG.info("Passing --mcp-config with netbeans SSE server on port " + port);
                }
            } else {
                LOG.info("MCP integration disabled by user preference; skipping --mcp-config");
            }
        }

        // The plan mode setting applies to every session, with or without the MCP server
        installSettings(workingDir,
                mcp != null && mcp.isServerRunning() ? mcp.getServerPort() : null,
                profile, ClaudeCodePreferences.isPlanModeEnabled(), this, ClaudeProcess::notifyUser);

        boolean started = false;
        try {
            PtyProcess process = launch(cmd, env, workingDir, extraCliArgs, mode, resumeSessionId);
            started = true;
            return process;
        } finally {
            if (!started) {
                releasePlanModeSetting(); // no process, so no exit will release it
            }
        }
    }

    private PtyProcess launch(List<String> cmd, Map<String, String> env, String workingDir,
                              String extraCliArgs, SessionMode mode, String resumeSessionId)
            throws IOException {
        appendSessionFlags(cmd, workingDir, env, extraCliArgs, mode, resumeSessionId);
        applyFileEditGuard(cmd, env, ClaudeCodePreferences.getFileEditGuardMode());

        lastCommand = toShellCommand(cmd);
        LOG.info("Claude command: " + lastCommand + " (dir: " + workingDir + ")");
        PtyProcessBuilder builder = new PtyProcessBuilder(cmd.toArray(new String[0]))
                .setEnvironment(env)
                .setDirectory(workingDir)
                .setInitialColumns(120)
                .setInitialRows(40)
                .setConsole(false)
                .setRedirectErrorStream(true);

        PtyProcess p;
        try {
            p = builder.start();
        } catch (IOException ptyEx) {
            // pty4j's exec_pty() often yields "Exec_tty error:Unknown reason" even for
            // mundane failures (binary not found, no execute permission). Run the same
            // command via plain ProcessBuilder — purely to get a meaningful errno message
            // from the JVM — then rethrow that exception instead.
            try {
                new ProcessBuilder(cmd.toArray(new String[0]))
                        .directory(new java.io.File(workingDir))
                        .start()
                        .destroyForcibly();
            } catch (IOException betterEx) {
                throw betterEx;
            }
            throw ptyEx;
        }
        ptyProcess = p;
        LOG.fine("Claude PTY started, pid=" + p.pid());
        return p;
    }

    /** Returns the last command attempted to start, as a space-joined string. */
    public String getLastCommand() { return lastCommand; }

    /**
     * Returns the UUID of the active OpenAI-compatible proxy session (see
     * {@code /openai-proxy/{uuid}/...}), or {@code null} if the current session
     * isn't using the OpenAI-compatible or ChatGPT Subscription connection type.
     * Used by the Session Statistics dialog to look up cumulative usage stats.
     */
    public String getOpenAIProxyUuid() { return openAIProxyUuid; }

    /**
     * Appends extra CLI args and session-mode flags to {@code cmd}.
     *
     * <p>Package-private for unit testing.
     *
     * @param cmd             command list to append to (already contains executable and MCP flags)
     * @param workingDir      working directory (used to check for existing sessions)
     * @param env             environment map (used to resolve {@code CLAUDE_CONFIG_DIR})
     * @param extraCliArgs    extra CLI arguments string (may be blank)
     * @param mode            session mode
     * @param resumeSessionId session ID for RESUME_SPECIFIC mode
     */
    void appendSessionFlags(List<String> cmd, String workingDir, Map<String, String> env,
                            String extraCliArgs, SessionMode mode, String resumeSessionId) {
        List<String> extra = parseArgs(extraCliArgs);
        if (!extra.isEmpty()) {
            cmd.addAll(extra);
            LOG.info("Extra CLI args appended: " + extra);
        }

        if (mode == SessionMode.CONTINUE_LAST) {
            Path claudeConfigDir = configDirFrom(env);
            if (ClaudeSessionStore.hasAnySessions(Path.of(workingDir), claudeConfigDir)) {
                cmd.add("--continue");
                LOG.fine("Session mode: --continue (existing session found)");
            } else {
                LOG.fine("Session mode: CONTINUE_LAST — no sessions found, starting new");
            }
        } else if (mode == SessionMode.RESUME_SPECIFIC
                && resumeSessionId != null && !resumeSessionId.isBlank()) {
            cmd.add("--resume");
            cmd.add(resumeSessionId);
            LOG.fine("Session mode: --resume " + resumeSessionId);
        }
    }

    /**
     * Instructs Claude to edit files with Edit/Write and turns off the
     * directive that makes it work through Bash (undocumented variable; a value
     * already set by the user is kept). An {@code --append-system-prompt} given
     * in the extra CLI arguments is joined with the instruction, because the
     * CLI honours only one, the last. They are joined by a space: on Windows a
     * newline would cut the command line of {@code claude.cmd}.
     *
     * @param cmd  command line, already containing the extra CLI arguments
     * @param env  environment of the child process
     * @param mode the file edit guard setting
     */
    static void applyFileEditGuard(List<String> cmd, Map<String, String> env, FileEditGuardMode mode) {
        String instruction = mode.instruction();
        if (instruction == null) return;
        env.putIfAbsent("CLAUDE_CODE_THRIFTY_SONIC", "0");

        String flag = "--append-system-prompt";
        for (int i = cmd.size() - 1; i >= 0; i--) {
            if (cmd.get(i).equals(flag) && i + 1 < cmd.size()) {
                cmd.set(i + 1, cmd.get(i + 1) + " " + instruction);
                return;
            }
            if (cmd.get(i).startsWith(flag + "=")) {
                cmd.set(i, cmd.get(i) + " " + instruction);
                return;
            }
        }
        cmd.add(flag);
        cmd.add(instruction);
    }

    private static boolean isOurHookMatcher(String matcher) {
        return OUR_HOOK_MATCHER.equals(matcher) || OLD_HOOK_MATCHER.equals(matcher);
    }

    /**
     * Stops the current PTY process and cleans up {@code settings.local.json}.
     *
     * <p>Cleanup removes only the plugin's own keys ({@code mcpServers.netbeans}
     * and the {@code PreToolUse} hook entry with matcher
     * {@value #OUR_HOOK_MATCHER}).  User-provided keys are left untouched.
     * If the file becomes empty after cleanup it is deleted.
     */
    /**
     * Kills the PTY process only — does NOT delete settings.local.json or the
     * temp MCP config file.  File cleanup is deferred to {@link #stop()}.
     *
     * <p>Use this when the error panel is about to be shown and files must stay
     * alive until the user dismisses the panel.
     */
    public void killOnly() {
        PtyProcess p = ptyProcess;
        if (p != null && p.isAlive()) {
            p.destroy();
            try {
                if (!p.waitFor(3, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                p.destroyForcibly();
            }
        }
        ptyProcess = null;
        // workingDir and mcpConfigTempFile intentionally NOT cleared — deferred to stop()
    }

    public void stop() {
        killOnly();

        // Deregister OpenAI proxy session if active
        String proxyUuid = openAIProxyUuid;
        openAIProxyUuid = null;
        if (proxyUuid != null) {
            ClaudeCodeStatusService mcpSvc = Lookup.getDefault().lookup(ClaudeCodeStatusService.class);
            if (mcpSvc != null) {
                mcpSvc.deregisterOpenAIProxy(proxyUuid);
                LOG.fine("OpenAI proxy deregistered: uuid=" + proxyUuid);
            }
        }

        Path tmp = mcpConfigTempFile;
        mcpConfigTempFile = null;
        if (tmp != null) {
            try {
                Files.deleteIfExists(tmp);
                LOG.fine("Deleted --mcp-config temp file: " + tmp);
            } catch (IOException e) { /* ignore */ }
        }

        String dir = workingDir;
        workingDir = null;
        if (dir != null) {
            removeSettings(dir, this, ClaudeProcess::notifyUser);
        }
    }

    private static void notifyUser(String title, String details) {
        NotificationDisplayer.getDefault().notify(title,
                NotificationDisplayer.Priority.HIGH.getIcon(), details, null,
                NotificationDisplayer.Priority.HIGH);
    }

    /**
     * Adds the plugin's entries and the plan mode setting to the session's
     * {@code settings.local.json}. A file that cannot be updated is left as it
     * is, and the user is told what the session goes without.
     *
     * @param workingDir  the session working directory
     * @param port        the MCP/hook server port, or {@code null} if it is not running
     * @param profile     the connection profile, may be {@code null}
     * @param planEnabled whether plan mode is enabled
     * @param owner       the session, see {@link #applyPlanModeSetting}
     * @param warn        receives the title and the text of a warning
     */
    static void installSettings(String workingDir, Integer port, ClaudeProfile profile,
                                boolean planEnabled, Object owner,
                                BiConsumer<String, String> warn) {
        if (port != null) {
            try {
                writeSettingsLocalJson(workingDir, port, profile);
            } catch (IOException e) {
                LOG.warning("Could not write .claude/settings.local.json: " + SettingsWarnings.reason(e));
                warn.accept(SettingsWarnings.title(workingDir),
                        SettingsWarnings.notAdded(workingDir, e, usesApiKeyHelper(profile)));
                return; // the plan mode setting must not rewrite the file either
            }
        }
        try {
            applyPlanModeSetting(workingDir, planEnabled, owner);
        } catch (IOException e) {
            LOG.warning("Could not apply the plan mode setting: " + SettingsWarnings.reason(e));
            warn.accept(SettingsWarnings.title(workingDir),
                    SettingsWarnings.planModeNotApplied(workingDir, e));
        }
    }

    /**
     * Takes back what {@link #installSettings} added. Warns if entries of the
     * plugin have to stay in a file that cannot be updated.
     *
     * @param workingDir the session working directory
     * @param owner      the session that has stopped
     * @param warn       receives the title and the text of a warning
     */
    static void removeSettings(String workingDir, Object owner, BiConsumer<String, String> warn) {
        IOException planFailure = null;
        IOException cleanupFailure = null;
        try {
            restorePlanModeSetting(workingDir, owner);
        } catch (IOException e) {
            LOG.warning("Could not restore the plan mode setting: " + SettingsWarnings.reason(e));
            planFailure = e;
        }
        try {
            cleanupSettingsLocalJson(workingDir);
        } catch (IOException e) {
            LOG.warning("Could not clean up .claude/settings.local.json: " + SettingsWarnings.reason(e));
            cleanupFailure = e;
        }
        if (planFailure == null && cleanupFailure == null) {
            return;
        }
        String content = "";
        try {
            // Any bytes decode as Latin-1, and the entries looked for are ASCII
            content = Files.readString(Path.of(workingDir, ".claude", "settings.local.json"),
                    StandardCharsets.ISO_8859_1);
        } catch (IOException e) {
            LOG.warning("Could not read .claude/settings.local.json: " + e.getMessage());
        }
        boolean hooks = content.contains("127.0.0.1") && content.contains("/permission-request");
        if (hooks || planFailure != null) {
            warn.accept(SettingsWarnings.title(workingDir), SettingsWarnings.notRemoved(workingDir,
                    cleanupFailure != null ? cleanupFailure : planFailure,
                    hooks && content.contains("\"apiKeyHelper\"")));
        }
    }

    /** Whether the profile's API key reaches claude through this settings file. */
    private static boolean usesApiKeyHelper(ClaudeProfile profile) {
        return profile != null && !profile.getApiKey().isBlank() && profile.getBaseUrl().isBlank();
    }

    /**
     * Runs {@code claude --version} as a separate (non-PTY) process and returns the first line
     * of its stdout output, or an empty string on any error.
     *
     * @return version string, e.g. {@code "1.0.20 (Claude Code)"}
     */
    public String readVersion() {
        String executable = ClaudeCodePreferences.resolveClaudeExecutable();
        try {
            Process p = new ProcessBuilder(executable, "--version")
                    .redirectErrorStream(true)
                    .start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line = reader.readLine();
                p.waitFor(5, TimeUnit.SECONDS);
                return line != null ? line.trim() : "";
            }
        } catch (Exception e) {
            LOG.warning("readVersion failed: " + e.getMessage());
            return "";
        }
    }

    /**
     * Returns {@code true} while a PTY process is alive.
     *
     * @return {@code true} if the process is running
     */
    public boolean isRunning() {
        PtyProcess p = ptyProcess;
        return p != null && p.isAlive();
    }

    // -------------------------------------------------------------------------
    // settings.local.json — write (merge)
    // -------------------------------------------------------------------------

    /**
     * Merges the plugin's MCP server and PreToolUse hook into
     * {@code {workingDir}/.claude/settings.local.json}.
     *
     * <p>If the file already exists its content is preserved: only
     * {@code mcpServers.netbeans} and the {@code PreToolUse} entry with matcher
     * {@value #OUR_HOOK_MATCHER} are added or updated; all other keys remain
     * unchanged.  If the file does not exist it is created.
     *
     * @param workingDir the session working directory
     * @param port       the port the MCP SSE server is listening on
     * @throws IOException if the file cannot be written
     */
    static synchronized void writeSettingsLocalJson(String workingDir, int port, ClaudeProfile profile) throws IOException {
        Path claudeDir = Path.of(workingDir, ".claude");
        Files.createDirectories(claudeDir);
        Path cfg = claudeDir.resolve("settings.local.json");

        String existing = Files.exists(cfg)
                ? Files.readString(cfg, StandardCharsets.UTF_8)
                : "{}";

        String merged = mergeSettingsJson(existing, port, profile);
        Files.writeString(cfg, merged, StandardCharsets.UTF_8);
        LOG.info("settings.local.json written (merged): " + cfg.toAbsolutePath());
    }

    /**
     * Merges the plugin's entries into {@code existingJson} and returns the
     * resulting JSON string.
     *
     * <p>Specifically:
     * <ul>
     *   <li>{@code mcpServers.netbeans} is set to the SSE URL for {@code port}.</li>
     *   <li>Any existing {@code hooks.PreToolUse} entry whose {@code matcher}
     *       equals {@value #OUR_HOOK_MATCHER} is replaced with a fresh entry
     *       pointing to the hook URL for {@code port}.  Other entries are kept.</li>
     * </ul>
     *
     * @param existingJson current file content (may be {@code "{}"} for a new file)
     * @param port         the MCP/hook server port
     * @return merged JSON string
     * @throws IOException if {@code existingJson} cannot be parsed or is not shaped
     *         like a settings file, so it must not be overwritten
     */
    static String mergeSettingsJson(String existingJson, int port, ClaudeProfile profile)
            throws IOException {
        try {
            ObjectNode root = existingJson == null || existingJson.isBlank()
                    ? MAPPER.createObjectNode()
                    : parseSettings(existingJson);

            // Remove stale mcpServers.netbeans written by plugin < 0.19.22
            if (root.has("mcpServers")) {
                ObjectNode mcpServers = (ObjectNode) root.get("mcpServers");
                mcpServers.remove(OUR_MCP_KEY);
                if (mcpServers.isEmpty()) {
                    root.remove("mcpServers");
                }
            }

            // --- hooks.PreToolUse ---
            ObjectNode hooks = root.has("hooks")
                    ? (ObjectNode) root.get("hooks")
                    : MAPPER.createObjectNode();
            ArrayNode preToolUse = hooks.has("PreToolUse")
                    ? (ArrayNode) hooks.get("PreToolUse")
                    : MAPPER.createArrayNode();

            // Remove our old entry, keep others
            ArrayNode filtered = MAPPER.createArrayNode();
            for (JsonNode entry : preToolUse) {
                String matcher = entry.has("matcher") ? entry.get("matcher").asText() : "";
                if (!isOurHookMatcher(matcher)) {
                    filtered.add(entry);
                }
            }

            // Add fresh entry for this port.
            // Use 127.0.0.1, NOT localhost: on systems where localhost resolves to ::1 (IPv6)
            // first, claude-code's HTTP client (Bun) connects to ::1:PORT, but Jetty's
            // ServerConnector binds to 0.0.0.0 (IPv4 only) and refuses the connection.
            // 127.0.0.1 is always IPv4 and requires no DNS resolution.
            ObjectNode ourEntry = MAPPER.createObjectNode();
            ourEntry.put("matcher", OUR_HOOK_MATCHER);
            ArrayNode hooksArr = MAPPER.createArrayNode();
            ObjectNode httpHook = MAPPER.createObjectNode();
            httpHook.put("type", "http");
            httpHook.put("url", "http://127.0.0.1:" + port + "/hook");
            hooksArr.add(httpHook);
            ourEntry.set("hooks", hooksArr);
            filtered.add(ourEntry);

            hooks.set("PreToolUse", filtered);

            // --- hooks.Stop ---
            ObjectNode stopEntry = MAPPER.createObjectNode();
            stopEntry.put("matcher", OUR_STOP_MATCHER);
            ArrayNode stopHooksArr = MAPPER.createArrayNode();
            ObjectNode stopHook = MAPPER.createObjectNode();
            stopHook.put("type", "http");
            stopHook.put("url", "http://127.0.0.1:" + port + "/stop");
            stopHooksArr.add(stopHook);
            stopEntry.set("hooks", stopHooksArr);
            ArrayNode stopArr = MAPPER.createArrayNode();
            stopArr.add(stopEntry);
            hooks.set("Stop", stopArr);

            // --- hooks.PermissionRequest ---
            ObjectNode permEntry = MAPPER.createObjectNode();
            permEntry.put("matcher", OUR_STOP_MATCHER);
            ArrayNode permHooksArr = MAPPER.createArrayNode();
            ObjectNode permHook = MAPPER.createObjectNode();
            permHook.put("type", "http");
            permHook.put("url", "http://127.0.0.1:" + port + "/permission-request");
            permHooksArr.add(permHook);
            permEntry.set("hooks", permHooksArr);
            ArrayNode permArr = MAPPER.createArrayNode();
            permArr.add(permEntry);
            hooks.set("PermissionRequest", permArr);

            root.set("hooks", hooks);

            // --- permissions.allow ---
            ObjectNode permissions = root.has("permissions")
                    ? (ObjectNode) root.get("permissions")
                    : MAPPER.createObjectNode();
            ArrayNode allow = permissions.has("allow")
                    ? (ArrayNode) permissions.get("allow")
                    : MAPPER.createArrayNode();
            for (String tool : OUR_ALLOWED_TOOLS) {
                boolean found = false;
                for (JsonNode n : allow) {
                    if (tool.equals(n.asText())) { found = true; break; }
                }
                if (!found) allow.add(tool);
            }
            permissions.set("allow", allow);
            if (!permissions.has("deny")) {
                permissions.set("deny", MAPPER.createArrayNode());
            }
            root.set("permissions", permissions);

            // apiKeyHelper for CLAUDE_API (only apiKey set, no baseUrl)
            if (usesApiKeyHelper(profile)) {
                String key = profile.getApiKey().replace("\"", "\\\"");
                root.put("apiKeyHelper", "echo " + key);
            } else {
                root.remove("apiKeyHelper");
            }

            return StyledJsonWriter.write(root, existingJson);

        } catch (ClassCastException e) {
            throw new IOException("a setting has an unexpected type", e);
        }
    }

    // -------------------------------------------------------------------------
    // settings.local.json — plan mode
    // -------------------------------------------------------------------------

    /**
     * Built-in Claude Code plugin that replaces plan mode: disabling it enables
     * plan mode, and vice versa.
     */
    private static final String PLAN_PLUGIN = "cc-plugin-plan@builtin";

    /** The plan plugin override of one {@code settings.local.json}. */
    private static final class PlanOverride {
        /** Value to put back; empty if the key was absent. */
        private Optional<JsonNode> original;
        /** Value the plugin wrote last. */
        private boolean written;
        /** Sessions that still need the override. */
        private final Set<Object> owners = new HashSet<>();

        private PlanOverride(Optional<JsonNode> original, boolean written) {
            this.original = original;
            this.written = written;
        }
    }

    /**
     * Overrides of this IDE run, guarded by {@code ClaudeProcess.class}. Each one is
     * also stored in the preferences until it is undone, see {@link #storePlanOverride}.
     */
    private static final Map<Path, PlanOverride> PLAN_OVERRIDES = new HashMap<>();

    /**
     * Writes {@code enabledPlugins["cc-plugin-plan@builtin"]} to
     * {@code {workingDir}/.claude/settings.local.json}: {@code false} to enable plan
     * mode, {@code true} to disable it. The user's own value is remembered for
     * {@link #restorePlanModeSetting}: if the file still holds what the plugin wrote
     * earlier, even in a previous IDE run, the value remembered then is kept.
     *
     * @param workingDir  the session working directory
     * @param planEnabled whether plan mode is enabled
     * @param owner       the session that needs the override
     * @throws IOException if the file cannot be read, parsed or written
     */
    static synchronized void applyPlanModeSetting(String workingDir, boolean planEnabled,
                                                  Object owner) throws IOException {
        Path cfg = planSettingsPath(workingDir);
        String previous = Files.exists(cfg) ? Files.readString(cfg, StandardCharsets.UTF_8) : null;
        ObjectNode root = previous != null ? readSettingsObject(cfg) : MAPPER.createObjectNode();
        ObjectNode plugins = root.get("enabledPlugins") instanceof ObjectNode node
                ? node : root.putObject("enabledPlugins");
        Optional<JsonNode> current = Optional.ofNullable(plugins.get(PLAN_PLUGIN));

        PlanOverride known = PLAN_OVERRIDES.get(cfg);
        PlanOverride earlier = known != null ? known : loadPlanOverride(cfg);
        Optional<JsonNode> original = earlier != null && isValue(current, earlier.written)
                ? earlier.original : current;
        PlanOverride override = known != null ? known : new PlanOverride(original, !planEnabled);

        String key = planRecordKey(cfg);
        String previousRecord = ClaudeCodePreferences.getPlanOverrideRecord(key);
        // Stored before the file is written, in case the IDE dies in between
        storePlanOverride(cfg, new PlanOverride(original, !planEnabled));
        try {
            plugins.put(PLAN_PLUGIN, !planEnabled);
            Files.createDirectories(cfg.getParent());
            Files.writeString(cfg, StyledJsonWriter.write(root, previous), StandardCharsets.UTF_8);
        } catch (IOException e) {
            // The file still holds what the previous record describes
            ClaudeCodePreferences.setPlanOverrideRecord(key, previousRecord);
            throw e;
        }
        override.original = original;
        override.written = !planEnabled;
        override.owners.add(owner);
        PLAN_OVERRIDES.put(cfg, override);
    }

    /**
     * Releases {@code owner}'s claim on the override; the last release puts back
     * what {@link #applyPlanModeSetting} replaced, unless the value was changed by
     * someone else meanwhile. Does nothing if {@code owner} holds no claim.
     * Deletes the file if nothing else remains in it.
     *
     * @param workingDir the session working directory
     * @param owner      the session that no longer needs the override
     * @throws IOException if the file cannot be read, parsed, written or deleted;
     *         the remembered value is then kept
     */
    static synchronized void restorePlanModeSetting(String workingDir, Object owner)
            throws IOException {
        Path cfg = planSettingsPath(workingDir);
        PlanOverride override = PLAN_OVERRIDES.get(cfg);
        if (override == null || !override.owners.remove(owner) || !override.owners.isEmpty()) {
            return;
        }
        undoPlanOverride(cfg, override);
    }

    /** Undoes every override still in place; for IDE shutdown, when sessions are not stopped. */
    public static synchronized void restoreAllPlanModeSettings() {
        for (Map.Entry<Path, PlanOverride> entry : new ArrayList<>(PLAN_OVERRIDES.entrySet())) {
            try {
                undoPlanOverride(entry.getKey(), entry.getValue());
            } catch (IOException e) {
                LOG.warning("Could not restore the plan mode setting: " + SettingsWarnings.reason(e));
            }
        }
    }

    /** Package-private for tests: drops the in-memory state, as an IDE crash would. */
    static synchronized void forgetPlanModeSettings() {
        PLAN_OVERRIDES.clear();
    }

    private static void undoPlanOverride(Path cfg, PlanOverride override) throws IOException {
        if (Files.exists(cfg)) {
            ObjectNode root = readSettingsObject(cfg);
            if (root.get("enabledPlugins") instanceof ObjectNode plugins
                    && isValue(Optional.ofNullable(plugins.get(PLAN_PLUGIN)), override.written)) {
                if (override.original.isPresent()) {
                    plugins.set(PLAN_PLUGIN, override.original.get());
                } else {
                    plugins.remove(PLAN_PLUGIN);
                    if (plugins.isEmpty()) {
                        root.remove("enabledPlugins");
                    }
                }
                if (root.isEmpty()) {
                    Files.delete(cfg);
                } else {
                    String previous = Files.readString(cfg, StandardCharsets.UTF_8);
                    Files.writeString(cfg, StyledJsonWriter.write(root, previous), StandardCharsets.UTF_8);
                }
            }
        }
        PLAN_OVERRIDES.remove(cfg);
        ClaudeCodePreferences.setPlanOverrideRecord(planRecordKey(cfg), null);
    }

    private static boolean isValue(Optional<JsonNode> node, boolean value) {
        return node.isPresent() && node.get().isBoolean() && node.get().asBoolean() == value;
    }

    private static void storePlanOverride(Path cfg, PlanOverride override) throws IOException {
        ObjectNode record = MAPPER.createObjectNode().put("written", override.written);
        override.original.ifPresent(value -> record.set("original", value));
        ClaudeCodePreferences.setPlanOverrideRecord(planRecordKey(cfg),
                MAPPER.writeValueAsString(record));
    }

    private static PlanOverride loadPlanOverride(Path cfg) {
        String record = ClaudeCodePreferences.getPlanOverrideRecord(planRecordKey(cfg));
        if (record == null) {
            return null;
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(record);
        } catch (JsonProcessingException e) {
            LOG.warning("Ignoring a damaged plan mode record for " + cfg + ": " + e.getMessage());
            return null; // the next store overwrites it
        }
        return new PlanOverride(Optional.ofNullable(node.get("original")),
                node.path("written").asBoolean());
    }

    /** A preference key for {@code cfg}: paths can exceed the key length limit. */
    private static String planRecordKey(Path cfg) {
        return UUID.nameUUIDFromBytes(cfg.toString().getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * Releases this session's plan mode override without the rest of the cleanup
     * done by {@link #stop()}; for a process that exited on its own.
     */
    public void releasePlanModeSetting() {
        String dir = workingDir;
        if (dir == null) {
            return;
        }
        try {
            restorePlanModeSetting(dir, this);
        } catch (IOException e) {
            LOG.warning("Could not restore the plan mode setting: " + SettingsWarnings.reason(e));
        }
    }

    /**
     * Returns the settings file of {@code workingDir} under one identity, however
     * the directory is spelled, so that all its sessions share one override.
     */
    private static Path planSettingsPath(String workingDir) {
        Path dir = Path.of(workingDir);
        try {
            dir = dir.toRealPath();
        } catch (IOException e) {
            dir = dir.toAbsolutePath().normalize();
        }
        return dir.resolve(".claude").resolve("settings.local.json");
    }

    private static ObjectNode readSettingsObject(Path cfg) throws IOException {
        return parseSettings(Files.readString(cfg, StandardCharsets.UTF_8));
    }

    /**
     * Parses a settings file, with or without a byte order mark. Anything that a
     * rewrite would lose, including text after the object, is an error.
     */
    static ObjectNode parseSettings(String content) throws IOException {
        String json = content.startsWith("\uFEFF") ? content.substring(1) : content;
        if (MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(json) instanceof ObjectNode root) {
            return root;
        }
        throw new IOException("it does not hold a JSON object");
    }

    // -------------------------------------------------------------------------
    // settings.local.json — cleanup
    // -------------------------------------------------------------------------

    /**
     * Removes the plugin's keys from {@code {workingDir}/.claude/settings.local.json}.
     *
     * <p>If the file does not exist this method does nothing.  Otherwise:
     * <ul>
     *   <li>If the file is empty after removing our keys it is deleted (the
     *       normal case when it was created entirely by the plugin).</li>
     *   <li>If the file still contains user-provided content it is written back
     *       without our keys.</li>
     * </ul>
     *
     * @param workingDir the session working directory
     * @throws IOException if the file cannot be read, written, or deleted
     */
    static synchronized void cleanupSettingsLocalJson(String workingDir) throws IOException {
        Path cfg = Path.of(workingDir, ".claude", "settings.local.json");
        if (!Files.exists(cfg)) {
            return;
        }
        String existing = Files.readString(cfg, StandardCharsets.UTF_8);
        String cleaned = cleanedSettingsJson(existing);
        if (cleaned == null) {
            Files.delete(cfg);
            LOG.info("settings.local.json deleted (was plugin-only): " + cfg.toAbsolutePath());
        } else {
            Files.writeString(cfg, cleaned, StandardCharsets.UTF_8);
            LOG.info("settings.local.json cleaned (user content preserved): " + cfg.toAbsolutePath());
        }
    }

    /**
     * Returns a copy of {@code existingJson} with the plugin's keys removed,
     * or {@code null} if nothing remains after the removal.
     *
     * <p>The plugin's keys are:
     * <ul>
     *   <li>{@code mcpServers.netbeans}</li>
     *   <li>The {@code hooks.PreToolUse} array entry whose {@code matcher}
     *       equals {@value #OUR_HOOK_MATCHER}</li>
     * </ul>
     *
     * <p>A {@code null} return value signals that the file should be deleted
     * (i.e., it contained only the plugin's entries and is now effectively
     * {@code {}}).
     *
     * @param existingJson current file content
     * @return cleaned JSON string, or {@code null} to indicate «delete the file»
     * @throws IOException if {@code existingJson} cannot be parsed or is not shaped
     *         like a settings file, so it must be left as it is
     */
    static String cleanedSettingsJson(String existingJson) throws IOException {
        try {
            ObjectNode root = parseSettings(existingJson);

            // Remove stale mcpServers.netbeans (backward compat with plugin < 0.19.22)
            if (root.has("mcpServers")) {
                ObjectNode mcpServers = (ObjectNode) root.get("mcpServers");
                mcpServers.remove(OUR_MCP_KEY);
                if (mcpServers.isEmpty()) {
                    root.remove("mcpServers");
                }
            }

            // Remove our hook entries
            if (root.has("hooks")) {
                ObjectNode hooks = (ObjectNode) root.get("hooks");
                if (hooks.has("PreToolUse")) {
                    ArrayNode preToolUse = (ArrayNode) hooks.get("PreToolUse");
                    ArrayNode filtered = MAPPER.createArrayNode();
                    for (JsonNode entry : preToolUse) {
                        String matcher = entry.has("matcher") ? entry.get("matcher").asText() : "";
                        if (!isOurHookMatcher(matcher)) {
                            filtered.add(entry);
                        }
                    }
                    if (filtered.isEmpty()) {
                        hooks.remove("PreToolUse");
                    } else {
                        hooks.set("PreToolUse", filtered);
                    }
                }
                hooks.remove("Stop");
                hooks.remove("PermissionRequest");
                if (hooks.isEmpty()) {
                    root.remove("hooks");
                }
            }

            root.remove("apiKeyHelper");

            // Remove our tools from permissions.allow
            if (root.has("permissions")) {
                ObjectNode permissions = (ObjectNode) root.get("permissions");
                if (permissions.has("allow")) {
                    ArrayNode allow = (ArrayNode) permissions.get("allow");
                    ArrayNode filteredAllow = MAPPER.createArrayNode();
                    for (JsonNode n : allow) {
                        if (!OUR_ALLOWED_TOOLS.contains(n.asText())) {
                            filteredAllow.add(n);
                        }
                    }
                    if (filteredAllow.isEmpty()) {
                        permissions.remove("allow");
                    } else {
                        permissions.set("allow", filteredAllow);
                    }
                }
                // Remove empty deny array that we added during merge
                JsonNode deny = permissions.get("deny");
                if (deny != null && deny.isArray() && deny.isEmpty()) {
                    permissions.remove("deny");
                }
                if (permissions.isEmpty()) {
                    root.remove("permissions");
                }
            }

            return root.isEmpty() ? null : StyledJsonWriter.write(root, existingJson);

        } catch (ClassCastException e) {
            throw new IOException("a setting has an unexpected type", e);
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    /**
     * Builds the environment map for a new PTY process.
     *
     * <p>Starts from a copy of {@link System#getenv()}, then:
     * <ol>
     *   <li>Sets {@code TERM=xterm-256color}.</li>
     *   <li>If {@code profile} is non-null and non-Default, sets
     *       {@code CLAUDE_CONFIG_DIR} to the profile's isolated config
     *       directory under {@code profilesDir}.</li>
     *   <li>Applies the profile's auth, proxy, and extra env vars via
     *       {@link ClaudeProfile#toEnvVars()}.</li>
     * </ol>
     *
     * <p>This method is {@code static} so that it can be unit-tested without
     * instantiating a {@link ClaudeProcess}.
     *
     * @param profile     profile to apply; {@code null} means Default (no extra vars)
     * @param profilesDir base directory for profile config dirs
     * @return mutable env map ready to pass to {@link PtyProcessBuilder}
     */
    /**
     * Tells Claude Code not to ask the far end of {@code ANTHROPIC_BASE_URL} to
     * perform auto mode's server-side classifier checks.
     *
     * <p>The OpenAI-proxy and ChatGPT-subscription connection types point
     * {@code ANTHROPIC_BASE_URL} at this plugin's own local servlet, which
     * fully translates every request into a non-Anthropic API (OpenAI Chat
     * Completions or the Codex Responses API). That backend has no concept of
     * Anthropic's {@code safeguards} request field / {@code safeguard_results}
     * response field, so the server-side check can never succeed here. Without
     * this override, Claude Code would still try it, fall back, and show a
     * one-time "session isn't eligible" notice every session; classifier
     * requests are billed identically either way, so this only removes the
     * interruption.
     *
     * <p>Uses {@code putIfAbsent} so a value the user already set explicitly
     * (e.g. via a profile's extra env vars, applied by {@link #buildEnv}
     * before this runs) is left untouched.
     *
     * @param env mutable env map being built for the child process
     */
    static void disableAutoModeServerCheck(Map<String, String> env) {
        env.putIfAbsent("CLAUDE_CODE_AUTO_MODE_SERVER", "0");
    }

    static Map<String, String> buildEnv(ClaudeProfile profile, java.nio.file.Path profilesDir) {
        Map<String, String> env = new HashMap<>(System.getenv());
        env.put("TERM", "xterm-256color");

        if (profile != null && !profile.isDefault()) {
            // Set isolated CLAUDE_CONFIG_DIR for this profile, unless the resolved
            // directory is the same as the default (~/.claude) — in that case Claude
            // already uses that directory without any override.
            java.nio.file.Path configDir = ClaudeProfileStore.resolveStorageDir(profile, profilesDir);
            java.nio.file.Path defaultClaudeDir = java.nio.file.Path.of(System.getProperty("user.home"), ".claude");
            if (!configDir.toAbsolutePath().equals(defaultClaudeDir.toAbsolutePath())) {
                env.put("CLAUDE_CONFIG_DIR", configDir.toAbsolutePath().toString());
                try {
                    java.nio.file.Files.createDirectories(configDir);
                } catch (java.io.IOException e) {
                    LOG.warning("Could not create profile config dir " + configDir + ": " + e.getMessage());
                }
            }
        }

        if (profile != null) {
            // Merge auth / proxy / extra vars (overwrites env-inherited values)
            env.putAll(profile.toEnvVars());
        }

        // Ensure localhost is excluded from proxy to protect MCP SSE server
        ensureLocalhostInNoProxy(env);

        return env;
    }

    /**
     * Resolves the effective {@code CLAUDE_CONFIG_DIR} from an environment map.
     *
     * @param env environment map used for the child process
     * @return the configured directory, or {@code ~/.claude} when not overridden
     */
    static java.nio.file.Path configDirFrom(Map<String, String> env) {
        String configDirStr = env.get("CLAUDE_CONFIG_DIR");
        return configDirStr != null && !configDirStr.isBlank()
                ? java.nio.file.Path.of(configDirStr)
                : java.nio.file.Path.of(System.getProperty("user.home"), ".claude");
    }

    /**
     * Resolves the config dir the given profile will use once started.
     *
     * <p>This mirrors {@link #buildEnv} (including profile extra env vars), so it
     * can be used to inspect the session store before the process is launched.
     *
     * @param profile     connection profile; {@code null} for Default
     * @param profilesDir base directory for profile config dirs
     * @return effective config dir of a session started with this profile
     */
    public static java.nio.file.Path resolveConfigDir(ClaudeProfile profile, java.nio.file.Path profilesDir) {
        return configDirFrom(buildEnv(profile, profilesDir));
    }

    /**
     * Returns the effective config dir of the current (or most recent) process.
     *
     * @return resolved config dir, or {@code null} if no process was started yet
     */
    public java.nio.file.Path getConfigDir() {
        return effectiveConfigDir;
    }

    private static void ensureLocalhostInNoProxy(Map<String, String> env) {
        // Normalize lowercase no_proxy → NO_PROXY (Linux systems may use either)
        if (!env.containsKey("NO_PROXY") && env.containsKey("no_proxy")) {
            env.put("NO_PROXY", env.get("no_proxy"));
        }

        String httpProxy  = env.getOrDefault("HTTP_PROXY",  env.getOrDefault("http_proxy",  ""));
        String httpsProxy = env.getOrDefault("HTTPS_PROXY", env.getOrDefault("https_proxy", ""));
        if (httpProxy.isBlank() && httpsProxy.isBlank()) return; // no proxy active, nothing to do

        String noProxy = env.getOrDefault("NO_PROXY", "");
        List<String> required = List.of("localhost", "127.0.0.1");
        List<String> missing = required.stream()
                .filter(h -> !noProxy.contains(h))
                .collect(java.util.stream.Collectors.toList());
        if (missing.isEmpty()) return;

        String updated = noProxy.isBlank()
                ? String.join(",", missing)
                : noProxy + "," + String.join(",", missing);
        env.put("NO_PROXY", updated);
        LOG.fine("Auto-added to NO_PROXY: " + missing + " → NO_PROXY=" + updated);
    }

    /**
     * Builds a minimal {@code settings.local.json} from scratch for the given port.
     * Used as a fallback when the existing file cannot be parsed.
     */
    /**
     * Converts a command list to a shell-pasteable string.
     * Arguments that contain spaces, quotes, or other shell-special characters
     * are quoted so the result can be pasted directly into a terminal.
     * On Windows, double-quotes inside an argument are doubled ("").
     * On other platforms, they are backslash-escaped (\").
     */
    static String toShellCommand(List<String> cmd) {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        return toShellCommand(cmd, windows);
    }

    static String toShellCommand(List<String> cmd, boolean windows) {
        StringBuilder sb = new StringBuilder();
        for (String arg : cmd) {
            if (sb.length() > 0) sb.append(' ');
            boolean needsQuoting = arg.isEmpty() || arg.chars().anyMatch(c ->
                    c == ' ' || c == '\t' || c == '"' || c == '\'' || c == '\\' ||
                    c == '{' || c == '}' || c == '(' || c == ')' ||
                    c == '&' || c == '|' || c == '<' || c == '>');
            if (!needsQuoting) {
                sb.append(arg);
            } else if (windows) {
                sb.append('"').append(arg.replace("\"", "\"\"")).append('"');
            } else {
                sb.append('"').append(arg.replace("\"", "\\\"")).append('"');
            }
        }
        return sb.toString();
    }

    /**
     * Writes the MCP config JSON to a temp file and returns its path.
     * The file is registered for deletion on JVM exit as a safety net.
     */
    static Path writeMcpConfigTempFile(int port) throws IOException {
        Path tmp = Files.createTempFile("claude-mcp-config-", ".json");
        tmp.toFile().deleteOnExit();
        Files.writeString(tmp, buildMcpConfigJson(port), StandardCharsets.UTF_8);
        return tmp;
    }

    /**
     * Builds the JSON string to pass as {@code --mcp-config} to the Claude CLI.
     */
    static String buildMcpConfigJson(int port) {
        return "{\"mcpServers\":{\"" + OUR_MCP_KEY + "\":{\"type\":\"sse\",\"url\":\"http://127.0.0.1:" + port + "/sse\"}}}";
    }

    /**
     * Parses a CLI argument string into a list of tokens.
     * Splits on whitespace; double-quoted tokens are treated as a single token
     * (quotes are stripped). Returns an empty list for blank input.
     *
     * @param args the argument string; may be {@code null} or blank
     * @return list of parsed tokens; never {@code null}
     */
    static List<String> parseArgs(String args) {
        List<String> result = new ArrayList<>();
        if (args == null || args.isBlank()) return result;
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        for (char c : args.toCharArray()) {
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (c == ' ' && !inQuotes) {
                if (!current.isEmpty()) {
                    result.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) result.add(current.toString());
        return result;
    }
}

package io.github.nbplugins.claudecodegui.settings;

/**
 * How strongly the plugin makes Claude edit files with Edit/Write, so that the
 * IDE can show a diff.
 */
public enum FileEditGuardMode {

    /** Nothing is done. */
    OFF("Off"),
    /** Claude is only instructed in the system prompt. */
    PROMPT("Prompt only"),
    /** Instruction plus rejection of single-file shell edits. */
    GUARD("Prompt and guard"),
    /** Instruction plus rejection of all detected shell edits. */
    STRICT("Prompt and strict guard");

    private static final String BASE =
            "Create and modify files only with the Edit and Write tools, not through Bash. ";

    private final String label;

    FileEditGuardMode(String label) {
        this.label = label;
    }

    /** @return {@code true} if shell commands are checked before they run */
    public boolean guards() {
        return this == GUARD || this == STRICT;
    }

    /** @return the system prompt addition, or {@code null} for {@link #OFF} */
    public String instruction() {
        return switch (this) {
            case OFF -> null;
            case PROMPT, GUARD -> BASE + "Use scripts only for mass changes of the same kind.";
            case STRICT -> BASE + "For mass changes, ask the user to switch to accept-edits mode.";
        };
    }

    /** @return what Claude is told when the guard rejects a command */
    public String rejectReason() {
        String reason = "Use the Edit or Write tool";
        // Only the strict guard rejects mass changes too
        return this == STRICT ? reason : reason + ", except for small mass changes of the same kind";
    }

    @Override
    public String toString() {
        return label;
    }
}

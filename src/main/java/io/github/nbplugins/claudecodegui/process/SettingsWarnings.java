package io.github.nbplugins.claudecodegui.process;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.MalformedInputException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/** Texts of the warnings about a {@code settings.local.json} that cannot be updated. */
final class SettingsWarnings {

    private SettingsWarnings() {
    }

    static String title(String workingDir) {
        Path name = Path.of(workingDir).getFileName();
        return "Claude Code: settings not updated in " + (name == null ? workingDir : name);
    }

    /** At session start: none of the plugin's settings were added. */
    static String notAdded(String workingDir, IOException e, boolean apiKey) {
        return notUpdated(workingDir, e)
                + " The plugin's settings were not added for this session: file changes may not"
                + " open in the IDE diff and the plan mode setting is not applied."
                + (apiKey ? " The profile's API key is not used either." : "");
    }

    /** At session start, without the MCP server. */
    static String planModeNotApplied(String workingDir, IOException e) {
        return notUpdated(workingDir, e) + " The plan mode setting is not applied.";
    }

    /** At session stop: the plugin's entries stay in the file. */
    static String notRemoved(String workingDir, IOException e, boolean apiKeyHelper) {
        return notUpdated(workingDir, e) + " The plugin's entries are still in it"
                + (apiKeyHelper ? ", including apiKeyHelper with your API key in plain text" : "")
                + ". Fix the file, then start and stop a session to remove them automatically.";
    }

    private static String notUpdated(String workingDir, IOException e) {
        return Path.of(workingDir, ".claude", "settings.local.json")
                + " could not be updated: " + reason(e) + ".";
    }

    /** Why, in words that never quote the file: it may hold secrets. */
    static String reason(IOException e) {
        if (e instanceof JsonProcessingException json) {
            JsonLocation at = json.getLocation();
            return at == null ? "invalid JSON"
                    : "invalid JSON at line " + at.getLineNr() + ", column " + at.getColumnNr();
        }
        if (e instanceof MalformedInputException) {
            return "it is not valid UTF-8";
        }
        if (e instanceof CharacterCodingException) {
            return "it holds text that cannot be written as UTF-8";
        }
        // These carry only a path as their message
        if (e instanceof AccessDeniedException) {
            return "access denied";
        }
        if (e instanceof NoSuchFileException) {
            return "a file or directory is missing";
        }
        if (e instanceof FileAlreadyExistsException) {
            return "a file is in the way of the .claude directory";
        }
        return e.getMessage();
    }
}

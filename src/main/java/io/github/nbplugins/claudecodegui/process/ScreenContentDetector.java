package io.github.nbplugins.claudecodegui.process;

import io.github.nbplugins.claudecodegui.model.ChoiceMenuModel;
import io.github.nbplugins.claudecodegui.model.EditMode;
import io.github.nbplugins.claudecodegui.settings.ClaudeCodePreferences;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects numbered-menu prompts by scanning the rendered terminal screen
 * (JediTerm's TerminalTextBuffer), not the raw PTY stream.
 *
 * <p>Reading the rendered screen avoids false aborts caused by cursor-movement
 * sequences (e.g. {@code ESC[15A}) that Claude uses to update spinner lines
 * above the menu while the menu is still waiting for input.
 *
 * <p>This class is stateless — call {@link #detectChoiceMenu(List)} at any time.
 */
public final class ScreenContentDetector {

    /** Creates a new detector with default state. */
    public ScreenContentDetector() {}

    private static final Logger LOG = Logger.getLogger(ScreenContentDetector.class.getName());

    private String tag = "";

    /**
     * Sets a session tag used as a log prefix for debugging.
     *
     * @param tag the tag string, or {@code null} to clear
     */
    public void setSessionTag(String tag) {
        this.tag = tag == null ? "" : tag;
    }

    /**
     * Matches a numbered-menu option line in either of two forms:
     * <ul>
     *   <li>{@code ❯ 1. Yes} — selected option (cursor glyph + number + dot)</li>
     *   <li>{@code 2. Yes, allow...} — non-selected option (number + dot)</li>
     * </ul>
     * Leading whitespace is allowed (produced by ESC[1C cursor-forward expansion).
     */
    private static final Pattern OPTION_LINE =
            Pattern.compile("^\\s*(\u276F|\u25B6|>|\u2191|\u2193)?\\s*\\d+\\.\\s*.+");

    /**
     * Matches the "hidden items" line of a scrolling menu, e.g. {@code … +7 models}
     * (also {@code ... +7 models}).
     */
    private static final Pattern HIDDEN_ITEMS_LINE =
            Pattern.compile("^(\u2026|\\.\\.\\.)\\s*\\+\\d+\\s+\\S.*");

    /** Matches an option line that carries the Ink cursor glyph (selected item). */
    private static final Pattern CURSOR_LINE =
            Pattern.compile("^\\s*[\u276F\u25B6>]\\s*\\d+\\.\\s*.+");

    /**
     * Spinner characters Claude shows in the footer when a tool is running.
     * Braille spinner: ⠋ ⠙ ⠹ ⠸ ⠼ ⠴ ⠦ ⠧ ⠇ ⠏
     */
    private static final String SPINNER_CHARS = "\u280B\u2819\u2839\u2838\u283C\u2834\u2826\u2827\u2807\u280F";

    /** Pattern matching a plan file name in the status bar (e.g. "PLAN.md" or "plan.md"). */
    private static final Pattern PLAN_NAME_PATTERN =
            Pattern.compile("\\b([\\w\\-]+\\.md)\\b", Pattern.CASE_INSENSITIVE);

    /**
     * Pattern matching a plan name in Claude's separator line, e.g.
     * "──────── create-hello-world-script ──" (U+2500 box-drawing dashes).
     */
    private static final Pattern PLAN_NAME_DASHES_PATTERN =
            Pattern.compile("\u2500{2,}\\s+([\\w][\\w\\-]*)\\s+\u2500+");

    /**
     * Matches permission-prompt options that embed a text-input hint after a comma:
     * "Yes, and tell Claude what to do next" \u2192 group 1 = "Yes", group 2 = "and tell Claude what to do next".
     * The phrase "tell Claude" is the key discriminator: it indicates the user must supply text,
     * unlike "Yes, and don't ask again for: ..." which is a normal boolean option.
     */
    private static final Pattern AND_TELL_CLAUDE_PATTERN =
            Pattern.compile("^(.*?),\\s+(and tell Claude\\b.*)$", Pattern.CASE_INSENSITIVE);

    // -------------------------------------------------------------------------
    // Session state
    // -------------------------------------------------------------------------

    /** Represents Claude's current activity state (legacy — use {@link DetectedSessionState}). */
    public enum SessionState {
        /** Claude is idle and ready for a new prompt. */
        READY,
        /** Claude is currently processing a request. */
        WORKING
    }

    /**
     * Richer session state returned by TTY-layout-based detection.
     * Unlike the legacy {@link SessionState}, this enum includes {@link #UNKNOWN}
     * for blank or transitioning screens where the state cannot be determined.
     */
    public enum DetectedSessionState {
        /** Claude is idle and ready for a new prompt (input prompt area visible, no interrupt footer). */
        READY,
        /** Claude is currently processing a request. */
        WORKING,
        /** Screen is blank or transitioning — state cannot be determined. */
        UNKNOWN
    }

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    /**
     * Scan the visible screen lines for a numbered menu prompt.
     *
     * <p>The algorithm searches from the bottom of the screen upward for a
     * contiguous block of numbered-option lines, then uses the line immediately
     * above that block as the question text.
     *
     * @param screenLines lines from {@code TerminalTextBuffer.getScreenBuffer().getLineTexts()}
     * @return a detected {@link ChoiceMenuModel}, or empty if no numbered menu is visible
     */
    public Optional<ChoiceMenuModel> detectChoiceMenu(List<String> screenLines) {
        if (screenLines == null || screenLines.isEmpty()) return Optional.empty();

        // Find the last option line (bottom-most) on screen
        int lastOptionRow = -1;
        for (int i = screenLines.size() - 1; i >= 0; i--) {
            if (OPTION_LINE.matcher(screenLines.get(i).trim()).matches()) {
                lastOptionRow = i;
                break;
            }
        }
        if (lastOptionRow < 0) return detectUnnumberedChoiceMenu(screenLines);
        LOG.fine(tag + "[ScreenContentDetector] lastOptionRow=" + lastOptionRow
                + " line=" + screenLines.get(lastOptionRow).trim());

        // Walk upward to collect all contiguous option lines.
        // Allow up to 3 consecutive "continuation" lines (non-option, non-blank)
        // to handle wrapped option text that overflows to the next screen line.
        // Stop as soon as we encounter option "1." — it is always the first item of the
        // menu, so anything above it belongs to a previous context.
        //
        // optionRows[i] stores the screen-line index of each option (parallel to options list).
        List<ChoiceMenuModel.Option> options = new ArrayList<>();
        List<Integer> optionRows = new ArrayList<>();
        int firstOptionRow = lastOptionRow;
        int continuationCount = 0;
        for (int i = lastOptionRow; i >= 0; i--) {
            String trimmed = screenLines.get(i).trim();
            if (OPTION_LINE.matcher(trimmed).matches()) {
                ChoiceMenuModel.Option opt = extractOption(trimmed, options.size() + 1);
                options.add(0, opt);
                optionRows.add(0, i);
                firstOptionRow = i;
                continuationCount = 0;
                // Option "1" is always the first — stop collecting here
                if ("1".equals(opt.response())) break;
            } else if (isSeparatorLine(trimmed)) {
                // structural separator between option groups — don't count toward continuationCount
            } else if (!trimmed.isBlank()) {
                continuationCount++;
                if (continuationCount > 8) {
                    LOG.fine(tag + "[ScreenContentDetector] stopped upward scan at row " + i
                            + " (continuationCount>8): " + trimmed);
                    break;
                }
            }
        }

        // A scrolling picker can render a preview/scroll-hint row ("↑ 5. Sonnet 5.5")
        // above the real row with the same number ("❯ 5. Sonnet 5.5 ✔ ..."). Keep only
        // one option per response number, preferring the cursor/checked/full row.
        boolean sawScrollMarkerRow = false;
        for (int row : optionRows) {
            String raw = screenLines.get(row).trim();
            if (raw.startsWith("↑") || raw.startsWith("↓")) sawScrollMarkerRow = true;
        }
        List<ChoiceMenuModel.Option> uniqueOptions = new ArrayList<>();
        List<Integer> uniqueRows = new ArrayList<>();
        for (int oi = 0; oi < options.size(); oi++) {
            ChoiceMenuModel.Option opt = options.get(oi);
            int row = optionRows.get(oi);
            int existing = -1;
            for (int j = 0; j < uniqueOptions.size(); j++) {
                if (uniqueOptions.get(j).response().equals(opt.response())) {
                    existing = j;
                    break;
                }
            }
            if (existing < 0) {
                uniqueOptions.add(opt);
                uniqueRows.add(row);
            } else if (isPreferredOptionRow(screenLines, row, opt,
                    uniqueRows.get(existing), uniqueOptions.get(existing))) {
                uniqueOptions.set(existing, opt);
                uniqueRows.set(existing, row);
            }
        }
        options = uniqueOptions;
        optionRows = uniqueRows;
        if (!optionRows.isEmpty()) {
            firstOptionRow = optionRows.get(0);
            lastOptionRow = optionRows.get(optionRows.size() - 1);
        }

        // Collect per-option description: the first candidate line immediately below each
        // option line that looks like an intentional description (not a wrapped continuation
        // of the option text, not a hint line, not a separator).
        // A description line must:
        //   - be non-blank and non-separator
        //   - not be another option line
        //   - not be a keyboard-hint line (contains "·" or starts with "Esc"/"Tab"/"Enter")
        //   - have a shorter leading-whitespace indent than a deeply-wrapped continuation
        //     (continuation wraps are typically indented to align with the option text start,
        //      so they have large indent; description lines have moderate indent ≤ 8 spaces)
        for (int oi = 0; oi < options.size(); oi++) {
            int optRow = optionRows.get(oi);
            int nextOptRow = (oi + 1 < optionRows.size()) ? optionRows.get(oi + 1) : lastOptionRow + 4;
            for (int j = optRow + 1; j < Math.min(nextOptRow, screenLines.size()); j++) {
                String raw = screenLines.get(j);
                String line = raw.trim();
                if (line.isBlank()) break;
                if (OPTION_LINE.matcher(line).matches()) break;
                if (HIDDEN_ITEMS_LINE.matcher(line).matches()) break;
                // Skip keyboard-hint lines; "shift+tab to approve" also marks the option
                // as requiring free-text input (hasTextInput=true).
                if (isHintLine(line)) {
                    if (line.toLowerCase().startsWith("shift+tab")) {
                        ChoiceMenuModel.Option prev = options.get(oi);
                        options.set(oi, new ChoiceMenuModel.Option(
                                prev.display(), prev.response(), prev.description(),
                                prev.checked(), prev.hasCheckbox(), true));
                    }
                    break;
                }
                // Skip separator lines
                if (isSeparatorLine(line)) break;
                // Description must be indented (at least 1 leading space) and not too deeply
                // indented (> 8 spaces = wrapped continuation of the option text itself).
                int indent = raw.length() - raw.stripLeading().length();
                if (indent == 0 || indent > 8) break;
                ChoiceMenuModel.Option prev = options.get(oi);
                options.set(oi, new ChoiceMenuModel.Option(
                        prev.display(), prev.response(), line, prev.checked(), prev.hasCheckbox()));
                break;
            }
        }

        if (options.isEmpty()) return Optional.empty();
        LOG.fine(tag + "[ScreenContentDetector] collected options=" + options
                + " firstOptionRow=" + firstOptionRow);

        // Bug 1 guard: a single option with no Esc/cancel/amend hint in the
        // 3 lines below lastOptionRow is likely an echoed previous selection,
        // not a real menu. Real menus always have ≥2 options OR show a hint.
        if (options.size() == 1) {
            boolean hasHint = false;
            for (int i = lastOptionRow + 1; i < Math.min(lastOptionRow + 4, screenLines.size()); i++) {
                String lower = screenLines.get(i).toLowerCase();
                if (lower.contains("esc") || lower.contains("cancel") || lower.contains("amend")) {
                    hasHint = true;
                    break;
                }
            }
            if (!hasHint) {
                LOG.fine(tag + "[ScreenContentDetector] rejected: single option with no hint");
                return Optional.empty();
            }
        }

        // First non-blank line above the first option is the question, except for a
        // scroll-hint preview row that duplicates an already-collected option number.
        String question = "";
        for (int i = firstOptionRow - 1; i >= 0; i--) {
            String line = screenLines.get(i).trim();
            if (line.isBlank()) continue;
            if (isSeparatorLine(line)) break;
            if (OPTION_LINE.matcher(line).matches() && isDetectedOptionNumber(line, options)) {
                continue;
            }
            question = line;
            break;
        }

        // Guard: Claude Code Ink menus always show a cursor glyph (❯ / ▶ / >) on the
        // currently-selected option. Numbered lists in Claude's own output never have
        // a cursor, so requiring one eliminates false positives entirely.
        boolean hasCursor = false;
        int cursorNumber = 0;
        for (int i = firstOptionRow; i <= lastOptionRow; i++) {
            if (CURSOR_LINE.matcher(screenLines.get(i).trim()).matches()) {
                hasCursor = true;
                cursorNumber = parseOptionNumber(screenLines.get(i).trim());
                break;
            }
        }
        if (!hasCursor) {
            LOG.fine(tag + "[ScreenContentDetector] rejected: no cursor glyph found");
            return Optional.empty();
        }

        // Guard: if a separator line exists below the last option, a real menu always has
        // at least one option line below that separator (e.g. "6. Chat about this" in
        // interview-style menus). An echoed user prompt has no options below the separator
        // that frames the input prompt ❯. Applies only when a separator is actually found.
        int firstSepBelow = -1;
        for (int i = lastOptionRow + 1; i < screenLines.size(); i++) {
            if (isSeparatorLine(screenLines.get(i).trim())) { firstSepBelow = i; break; }
        }
        if (firstSepBelow >= 0) {
            boolean hasOptionBelowSep = false;
            for (int i = firstSepBelow + 1; i < screenLines.size(); i++) {
                if (OPTION_LINE.matcher(screenLines.get(i).trim()).matches()) {
                    hasOptionBelowSep = true; break;
                }
            }
            if (!hasOptionBelowSep) {
                LOG.fine(tag + "[ScreenContentDetector] rejected: separator at row "
                        + firstSepBelow + " with no options below: "
                        + screenLines.get(firstSepBelow).trim());
                return Optional.empty();
            }
        }

        LOG.fine(tag + "[ScreenContentDetector] detected prompt: \"" + question + "\" options=" + options);
        // Scrolling menu: Claude marks hidden items with a leading ↑ / ↓ on the edge option
        // and/or a "… +N models" line below the list.
        boolean scrollable = sawScrollMarkerRow
                || screenLines.get(firstOptionRow).trim().startsWith("\u2191")
                || screenLines.get(lastOptionRow).trim().startsWith("\u2193");
        for (int i = lastOptionRow + 1; !scrollable && i < Math.min(lastOptionRow + 4, screenLines.size()); i++) {
            if (HIDDEN_ITEMS_LINE.matcher(screenLines.get(i).trim()).matches()) scrollable = true;
        }
        return Optional.of(new ChoiceMenuModel(question, options, 0, scrollable, cursorNumber));
    }

    /**
     * Reads the bottom-most option carrying the cursor glyph and the line above the option
     * list, without the guards of {@link #detectChoiceMenu(List)}. Meant for recognising a
     * half-drawn frame of an already detected menu, never for detecting a new one.
     *
     * @param screenLines rendered screen lines
     * @return a menu holding only the cursor option, or empty if no option has the cursor
     *         or a separator or input prompt follows it (the option is then only history)
     */
    public Optional<ChoiceMenuModel> detectCursorOption(List<String> screenLines) {
        if (screenLines == null) return Optional.empty();
        for (int i = screenLines.size() - 1; i >= 0; i--) {
            String line = screenLines.get(i).trim();
            // A half-drawn dialog has nothing but its own lines below the cursor option.
            if (isSeparatorLine(line) || isSeparatorLineWithLabel(line)
                    || INPUT_PROMPT.matcher(line).find()) {
                return Optional.empty();
            }
            if (!CURSOR_LINE.matcher(line).matches()) continue;
            String question = "";
            for (int q = i - 1; q >= 0; q--) {
                String above = screenLines.get(q).trim();
                if (above.isBlank()) continue;
                if (!isSeparatorLine(above)) question = above;
                break;
            }
            return Optional.of(new ChoiceMenuModel(question, List.of(extractOption(line, 1)), 0));
        }
        return Optional.empty();
    }

    /**
     * Whether a duplicate-row candidate (same response number) should replace the
     * existing one: a cursor/checked row beats a scroll-hint preview, then the longer
     * display wins.
     */
    private static boolean isPreferredOptionRow(List<String> screenLines, int row,
                                                ChoiceMenuModel.Option opt,
                                                int existingRow, ChoiceMenuModel.Option existing) {
        String line = screenLines.get(row).trim();
        String existingLine = screenLines.get(existingRow).trim();
        boolean cursor = CURSOR_LINE.matcher(line).matches();
        boolean existingCursor = CURSOR_LINE.matcher(existingLine).matches();
        if (cursor != existingCursor) return cursor;
        boolean check = line.contains("✔");
        boolean existingCheck = existingLine.contains("✔");
        if (check != existingCheck) return check;
        return opt.display().length() > existing.display().length();
    }

    /** Whether a trimmed option line's number matches one of the collected option responses. */
    private static boolean isDetectedOptionNumber(String trimmedOptionLine,
                                                  List<ChoiceMenuModel.Option> options) {
        int number = parseOptionNumber(trimmedOptionLine);
        if (number <= 0) return false;
        String text = String.valueOf(number);
        for (ChoiceMenuModel.Option option : options) {
            if (text.equals(option.response())) return true;
        }
        return false;
    }

    /** Returns the menu number of a trimmed option line, or 0 if it cannot be parsed. */
    static int parseOptionNumber(String trimmedOptionLine) {
        try {
            return Integer.parseInt(extractOption(trimmedOptionLine, 0).response());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // -------------------------------------------------------------------------
    // Unnumbered menu detection
    // -------------------------------------------------------------------------

    /**
     * Scan the visible screen lines for an unnumbered menu prompt (e.g. the {@code /resume}
     * session picker).
     *
     * <p>Unnumbered menus have no {@code N.} option prefix. Each option occupies two
     * consecutive non-blank lines (main text + metadata/description). The selected option is
     * prefixed with {@code ❯} (no indent); all others are indented with leading spaces.
     * A search box (box-drawing borders + ⌕) and a title line appear above the options.
     * A footer hint line containing {@code ·} and navigation keywords appears at the bottom.
     *
     * <p>Responses are encoded as {@code "ARROW:N"} (0-based index). The controller
     * navigates to option N using arrow keys then sends {@code \r}.
     *
     * @param screenLines lines from {@code TerminalTextBuffer.getScreenBuffer().getLineTexts()}
     * @return a detected {@link ChoiceMenuModel}, or empty if no unnumbered menu is visible
     */
    Optional<ChoiceMenuModel> detectUnnumberedChoiceMenu(List<String> screenLines) {
        if (screenLines == null || screenLines.isEmpty()) return Optional.empty();

        // Step 1: find footer — last non-blank line containing '·' and navigation/Esc keywords
        int footerRow = -1;
        for (int i = screenLines.size() - 1; i >= 0; i--) {
            String line = screenLines.get(i);
            if (line.isBlank()) continue;
            String trimmed = line.trim();
            if (isUnnumberedFooterLine(trimmed)) {
                footerRow = i;
                break;
            }
            // First non-blank line from bottom is not a footer → no unnumbered menu
            break;
        }
        if (footerRow < 0) return Optional.empty();

        // Step 2: walk upward from footer collecting option blocks (pairs: desc + main, bottom-up).
        // Stop when we hit a non-option line (search box, separator, 0-indent title, numbered option).
        // Also stop if we encounter a footer-like line mid-screen (handles mid-render footer redraws).
        List<String> blockMainLines = new ArrayList<>();
        List<String> blockDescLines = new ArrayList<>();
        int stopRow = -1; // row where we stopped (first non-option line above options)

        int i = footerRow - 1;
        boolean firstBlock = true;
        while (i >= 0) {
            if (screenLines.get(i).isBlank()) {
                if (!firstBlock) {
                    // A blank line after at least one option block was already collected marks
                    // the end of the option list (real menu items are never blank-separated from
                    // each other) — stop here instead of skipping through unrelated prose above.
                    stopRow = i;
                    break;
                }
                // Allow a single blank gap between the footer and the first (bottom-most) option.
                while (i >= 0 && screenLines.get(i).isBlank()) i--;
                if (i < 0) break;
            }

            String raw = screenLines.get(i);
            String trimmed = raw.trim();

            // Stop conditions — record stop row for header search
            if (isSeparatorLine(trimmed) || OPTION_LINE.matcher(trimmed).matches()) {
                break; // separator or numbered option → not an unnumbered menu above
            }
            if (isBoxDrawingLine(trimmed) || trimmed.contains("\u2315")) { // ⌕
                // Search box / box border → stop options, continue upward for header
                stopRow = i;
                break;
            }
            if (isUnnumberedFooterLine(trimmed)) {
                // Footer appeared mid-screen (cursor-movement redraw) → treat as footer, stop
                break;
            }
            // Line with no leading indent and no ❯ → title / non-option line
            boolean startsWithCursor = !raw.isEmpty() && "\u276F\u25B6>".indexOf(raw.charAt(0)) >= 0;
            boolean hasIndent = !raw.isEmpty() && Character.isWhitespace(raw.charAt(0));
            if (!startsWithCursor && !hasIndent) {
                // This is the title line itself
                stopRow = i;
                break;
            }

            // Collect this block: desc = current line, main = line above (if non-blank).
            // Only pair the two lines when the lower one carries the metadata separator "·"
            // (e.g. "23 hours ago · bugfix/new-kafka · 1MB") — the shape real 2-line unnumbered
            // entries use. Without that marker, treat the line as its own single-line option so
            // two genuinely separate options (e.g. "No, exit" / "Yes, I trust this folder") don't
            // get fused into one.
            String desc = trimmed;
            String main = null;
            if (desc.indexOf('·') >= 0 && i - 1 >= 0 && !screenLines.get(i - 1).isBlank()) {
                String raw2 = screenLines.get(i - 1);
                String trimmed2 = raw2.trim();
                if (!isSeparatorLine(trimmed2) && !OPTION_LINE.matcher(trimmed2).matches()
                        && !isBoxDrawingLine(trimmed2) && !trimmed2.contains("\u2315")
                        && !isUnnumberedFooterLine(trimmed2)) {
                    main = trimmed2;
                    i--;
                }
            }
            i--;
            if (main == null) {
                // Single-line block — treat as main with no description
                main = desc;
                desc = null;
            }
            blockMainLines.add(0, main);
            blockDescLines.add(0, desc);
            firstBlock = false;
        }

        if (blockMainLines.size() < 2) return Optional.empty();

        // Step 3: build options, detect selected (❯)
        List<ChoiceMenuModel.Option> options = new ArrayList<>();
        int defaultIdx = 0;
        boolean foundCursor = false;
        for (int oi = 0; oi < blockMainLines.size(); oi++) {
            String main = blockMainLines.get(oi);
            String desc = blockDescLines.get(oi);
            if (!main.isEmpty() && "\u276F\u25B6>".indexOf(main.charAt(0)) >= 0) {
                main = main.substring(1).stripLeading();
                if (!foundCursor) {
                    defaultIdx = oi;
                    foundCursor = true;
                }
            }
            options.add(new ChoiceMenuModel.Option(main, "ARROW:" + oi, desc));
        }
        if (!foundCursor) {
            LOG.fine(tag + "[ScreenContentDetector] unnumbered: no cursor glyph found");
            return Optional.empty();
        }

        // Step 4: find header — walk upward from stopRow past search box / box-drawing lines
        String header = "";
        if (stopRow >= 0) {
            for (int h = stopRow; h >= 0; h--) {
                String line = screenLines.get(h).trim();
                if (line.isBlank() || isSeparatorLine(line) || isBoxDrawingLine(line)
                        || line.contains("\u2315")) {
                    continue;
                }
                // First non-blank, non-separator, non-box line above the options region
                header = line;
                break;
            }
        }

        LOG.fine(tag + "[ScreenContentDetector] unnumbered menu: header=\"" + header
                + "\" options=" + options + " defaultIdx=" + defaultIdx);
        return Optional.of(new ChoiceMenuModel(header, options, defaultIdx));
    }

    /**
     * Returns {@code true} if the (trimmed) line is an unnumbered-picker footer hint:
     * contains {@code ·} and at least one of: Esc, cancel, ↑, ↓, Ctrl+.
     */
    private static boolean isUnnumberedFooterLine(String trimmed) {
        if (!trimmed.contains("\u00B7")) return false; // ·
        String lower = trimmed.toLowerCase();
        return lower.contains("esc") || lower.contains("cancel")
                || lower.contains("\u2191") || lower.contains("\u2193")
                || lower.contains("ctrl+");
    }

    /**
     * Returns {@code true} if the (trimmed) line consists primarily of box-drawing characters
     * (╭, ╰, │, ─, ┌, └, etc.) used for search-box borders or similar UI chrome.
     */
    private static boolean isBoxDrawingLine(String trimmed) {
        if (trimmed.isEmpty()) return false;
        char first = trimmed.charAt(0);
        // Box-drawing corner/side characters: ╭ ╰ │ ┌ └ ├ ┤ ╔ ╚ ║
        return first == '\u256D' || first == '\u2570' || first == '\u2502'
                || first == '\u250C' || first == '\u2514' || first == '\u251C'
                || first == '\u2524' || first == '\u2554' || first == '\u255A'
                || first == '\u2551';
    }

    // -------------------------------------------------------------------------
    // New detection methods (Stage 12)
    // -------------------------------------------------------------------------

    /**
     * Detect the Claude CLI edit mode from the rendered screen footer.
     *
     * <p>The bottom-most non-blank line is inspected first. Claude Code 2.1.x renders
     * extra footer lines below the mode indicator while idle (e.g. {@code ● high · /effort}),
     * so the next two lines up are also checked — but only when they start with the
     * mode glyph ({@code ⏸} or {@code ⏵}). Text further up the screen (e.g. a
     * permission-prompt tip or menu option that merely mentions a mode by name) must
     * never be mistaken for the actual mode-footer line.
     *
     * <p>Possible return values:
     * <ul>
     *   <li>{@link EditMode#PLAN} — bottom line contains {@code "plan mode"} or
     *       {@code "plan-mode"}</li>
     *   <li>{@link EditMode#ACCEPT_EDITS} — bottom line contains
     *       {@code "accept edits"}</li>
     *   <li>{@link EditMode#BYPASS_PERMISSIONS} — bottom line contains
     *       {@code "bypass permissions"}; present when Claude was launched with
     *       {@code --dangerously-skip-permissions}</li>
     *   <li>{@link EditMode#AUTO} — bottom line contains {@code "auto mode on"}</li>
     *   <li>{@link EditMode#DEFAULT} — bottom line contains {@code "manual mode on"}, or
     *       (fallback for Claude Code versions that do not emit that text) starts with
     *       {@code "  esc to interrupt"} (two leading spaces)</li>
     *   <li>{@link Optional#empty()} — screen is blank, transitioning, or the bottom line is
     *       not a recognized mode indicator</li>
     * </ul>
     *
     * @param lines rendered screen lines
     * @return detected {@link EditMode}, or empty if unknown
     */
    public Optional<EditMode> detectEditMode(List<String> lines) {
        if (lines == null || lines.isEmpty()) return Optional.empty();
        lines = stripAgentPanel(lines);
        List<String> bottom = bottomNonBlankLines(lines, 3);
        if (bottom.isEmpty()) return Optional.empty();
        Optional<EditMode> mode = editModeFromFooterLine(bottom.get(0));
        if (mode.isPresent()) return mode;
        for (int i = 1; i < bottom.size(); i++) {
            String line = bottom.get(i).strip();
            if (line.startsWith("⏸") || line.startsWith("⏵")) {
                return editModeFromFooterLine(line);
            }
        }
        return Optional.empty();
    }

    /**
     * Cuts off the background-agent panel that newer Claude Code versions render below the
     * mode footer ({@code ● main} followed by one row per agent), so that the footer is again
     * among the bottom lines regardless of how many agents are listed. Only rows below the
     * input prompt are considered, so a {@code ● main} line in the response is never cut.
     */
    static List<String> stripAgentPanel(List<String> lines) {
        int promptRow = -1;
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (INPUT_PROMPT.matcher(lines.get(i).trim()).find()) {
                promptRow = i;
                break;
            }
        }
        for (int i = lines.size() - 1; i > promptRow; i--) {
            if (lines.get(i).strip().startsWith("\u25CF main")) {
                return lines.subList(0, i);
            }
        }
        return lines;
    }

    /** Maps a single mode-footer line to its {@link EditMode}; see {@link #detectEditMode}. */
    private static Optional<EditMode> editModeFromFooterLine(String line) {
        String lower = line.toLowerCase();
        if (lower.contains("plan mode") || lower.contains("plan-mode")) {
            return Optional.of(EditMode.PLAN);
        }
        if (lower.contains("accept edits")) {
            return Optional.of(EditMode.ACCEPT_EDITS);
        }
        if (lower.contains("bypass permissions")) {
            return Optional.of(EditMode.BYPASS_PERMISSIONS);
        }
        if (lower.contains("auto mode on")) {
            return Optional.of(EditMode.AUTO);
        }
        if (lower.contains("manual mode on")) {
            return Optional.of(EditMode.DEFAULT);
        }
        // "  esc to interrupt" with two leading spaces is the reliable Ask/default-mode signal,
        // kept as a fallback for older Claude Code versions that never emit "manual mode on".
        // Without leading spaces the screen is in an unknown / transitioning state.
        if (line.startsWith("  esc to interrupt")) {
            return Optional.of(EditMode.DEFAULT);
        }
        return Optional.empty();
    }

    /**
     * Detect whether Claude is currently working (spinner visible) or ready.
     *
     * @param lines rendered screen lines
     * @return {@link SessionState#WORKING} if a spinner char is visible in the bottom 3 lines,
     *         otherwise {@link SessionState#READY}
     * @deprecated Use {@link #detectSessionState(List)} which returns {@link DetectedSessionState}
     *             and includes an {@code UNKNOWN} state for blank/transitioning screens.
     */
    @Deprecated
    public SessionState detectSessionStateLegacy(List<String> lines) {
        if (lines == null || lines.isEmpty()) return SessionState.READY;
        for (String line : bottomNonBlankLines(lines, 3)) {
            for (char c : SPINNER_CHARS.toCharArray()) {
                if (line.indexOf(c) >= 0) return SessionState.WORKING;
            }
        }
        return SessionState.READY;
    }

    /**
     * Detect Claude's session state using TTY layout heuristics.
     *
     * <p>Algorithm:
     * <ol>
     *   <li>If {@code lines} is null/empty → {@link DetectedSessionState#UNKNOWN}</li>
     *   <li>Search bottom 15 lines for an input-prompt area: a {@code ❯} line that has
     *       a separator line directly above or directly below it.</li>
     *   <li>If input-prompt area found:
     *     <ul>
     *       <li>Footer (bottom 3 non-blank lines) contains a line starting with
     *           {@code "  esc to interrupt"} (two leading spaces) → {@link DetectedSessionState#WORKING}</li>
     *       <li>Otherwise → {@link DetectedSessionState#READY}</li>
     *     </ul>
     *   </li>
     *   <li>If no input-prompt area found:
     *     <ul>
     *       <li>Spinner character in bottom 3 lines → {@link DetectedSessionState#WORKING}</li>
     *       <li>Otherwise → {@link DetectedSessionState#UNKNOWN}</li>
     *     </ul>
     *   </li>
     * </ol>
     *
     * @param lines rendered screen lines from {@code TerminalTextBuffer}
     * @return the detected {@link DetectedSessionState}
     */
    public DetectedSessionState detectSessionState(List<String> lines) {
        if (lines == null || lines.isEmpty()) return DetectedSessionState.UNKNOWN;
        lines = stripAgentPanel(lines);

        // Search all lines (bottom-up) for an input prompt adjacent to a separator line.
        // Claude Code uses the alternate screen buffer and draws content from the top,
        // so the input prompt area may be anywhere, not just in the bottom rows.
        boolean inputPromptAreaFound = false;
        int promptRow = -1;
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i);
            if (INPUT_PROMPT.matcher(line.trim()).find()) {
                boolean separatorAbove = i > 0 && (
                        isSeparatorLine(lines.get(i - 1).trim()) ||
                        PLAN_NAME_DASHES_PATTERN.matcher(lines.get(i - 1).trim()).find() ||
                        isSeparatorLineWithLabel(lines.get(i - 1).trim())
                );
                // Autocomplete popup lines may appear between ❯ and the separator below —
                // scan up to 5 lines down to find it.
                boolean separatorBelow = false;
                for (int j = i + 1; j < lines.size() && j <= i + 5; j++) {
                    if (isSeparatorLine(lines.get(j).trim()) || isSeparatorLineWithLabel(lines.get(j).trim())) {
                        separatorBelow = true;
                        break;
                    }
                }
                if (separatorAbove && separatorBelow) {
                    inputPromptAreaFound = true;
                    promptRow = i;
                    break;
                }
            }
        }

        if (inputPromptAreaFound) {
            // Interactive picker overlay (⌕ = search box in /resume or history picker).
            // The picker is drawn over the screen while the input prompt area remains in
            // the buffer — detect and report WORKING so the plugin disables the send button.
            // Only scan lines BELOW the prompt row: the picker is rendered below the input
            // area, so ⌕ in lines above (Claude response content) must not trigger this.
            for (int i = promptRow + 1; i < lines.size(); i++) {
                if (lines.get(i).indexOf('\u2315') >= 0) return DetectedSessionState.WORKING;
            }
            // "esc to interrupt" anywhere in a footer line means Claude is working.
            // Default/ask mode: "  esc to interrupt" (two leading spaces).
            // Plan mode: "⏸ plan mode on (shift+tab to cycle) · esc to interrupt".
            for (String footerLine : bottomNonBlankLines(lines, 3)) {
                if (footerLine.toLowerCase().contains("esc to interrupt")) {
                    return DetectedSessionState.WORKING;
                }
            }
            return DetectedSessionState.READY;
        }

        // No input prompt area — fall back to spinner detection
        for (String line : bottomNonBlankLines(lines, 3)) {
            for (char c : SPINNER_CHARS.toCharArray()) {
                if (line.indexOf(c) >= 0) return DetectedSessionState.WORKING;
            }
        }
        // Non-empty screen with no prompt and no spinner: Claude is in some interactive
        // state (picker, transition) — report WORKING so READY state is cleared.
        return DetectedSessionState.WORKING;
    }

    /**
     * Matches a line whose first non-whitespace character is the CC input cursor glyph.
     * After {@code trim()}, any line starting with ❯ / > / ▶ qualifies — the idle
     * prompt may carry placeholder text (e.g. {@code ❯ Ask anything...}) so we only
     * require the glyph at the start, not an empty tail.
     */
    private static final Pattern INPUT_PROMPT =
            Pattern.compile("^[\u276F>\u25B6](?!\\s*\\d)");

    /**
     * Returns true when the CC input prompt ({@code ❯}) is visible in the bottom
     * portion of the screen — meaning CC is truly idle and ready for keyboard input
     * (as opposed to still rendering the startup splash screen).
     *
     * <p>The splash/welcome screen shows a welcome box with no {@code ❯} line at the
     * bottom. The genuine idle state always has {@code ❯} (with or without placeholder
     * text) in the bottom few lines.
     *
     * @param lines rendered screen lines
     * @return {@code true} if the input prompt is found in the bottom 5 non-blank lines
     */
    public boolean detectInputPromptReady(List<String> lines) {
        if (lines == null || lines.isEmpty()) return false;
        for (String line : bottomNonBlankLines(lines, 5)) {
            if (INPUT_PROMPT.matcher(line.trim()).find()) return true;
        }
        return false;
    }

    /**
     * Detect the active plan file name from the screen footer.
     *
     * @param lines rendered screen lines
     * @return the plan file name, or empty if none detected
     */
    public Optional<String> detectPlanName(List<String> lines) {
        if (lines == null || lines.isEmpty()) return Optional.empty();
        for (String line : bottomNonBlankLines(lines, 5)) {
            Matcher m = PLAN_NAME_DASHES_PATTERN.matcher(line);
            if (m.find()) {
                return Optional.of(m.group(1));
            }
            m = PLAN_NAME_PATTERN.matcher(line);
            if (m.find()) {
                String name = m.group(1);
                // Skip common non-plan occurrences like "README.md"
                if (!name.equalsIgnoreCase("README.md")) {
                    return Optional.of(name);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Pattern matching a Y/n confirmation prompt (case-insensitive).
     * Matches: [Y/n], [y/N], [yes/no], (y/n)
     */
    private static final Pattern YN_PROMPT =
            Pattern.compile("\\[Y/n\\]|\\[y/N\\]|\\[yes/no\\]|\\(y/n\\)", Pattern.CASE_INSENSITIVE);

    /**
     * Returns {@code true} if the bottom non-blank lines of the screen contain
     * a Y/n confirmation prompt (e.g. Claude's first-run directory-trust dialog).
     *
     * <p>Matches patterns: {@code [Y/n]}, {@code [y/N]}, {@code [yes/no]}, {@code (y/n)}.
     *
     * @param lines rendered screen lines
     * @return {@code true} if a Y/n prompt is detected
     */
    public boolean detectYesNoPrompt(List<String> lines) {
        if (lines == null || lines.isEmpty()) return false;
        for (String line : bottomNonBlankLines(lines, 5)) {
            if (YN_PROMPT.matcher(line).find()) return true;
        }
        return false;
    }

    /**
     * Returns up to {@code n} non-blank lines from the bottom of the screen buffer,
     * skipping trailing empty rows that JediTerm adds as padding.
     * Lines are returned in bottom-up order (last visible line first).
     */
    static List<String> bottomNonBlankLines(List<String> lines, int n) {
        List<String> result = new ArrayList<>(n);
        for (int i = lines.size() - 1; i >= 0 && result.size() < n; i--) {
            String line = lines.get(i);
            if (!line.isBlank()) result.add(line);
        }
        return result;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * Extract a display Option from a menu line.
     *
     * <p>Examples:
     * <ul>
     *   <li>{@code "❯ 1. Yes"} → Option("Yes", "1")</li>
     *   <li>{@code "2. Yes, allow reading from plans/ during this session"} → Option("Yes, allow...", "2")</li>
     *   <li>{@code "3. No"} → Option("No", "3")</li>
     * </ul>
     *
     * @param line   the trimmed screen line
     * @param index  1-based fallback index if number extraction fails
     */
    static ChoiceMenuModel.Option extractOption(String line, int index) {
        // Skip cursor glyph if present
        String working = line;
        if (!working.isEmpty() && "\u276F\u25B6>\u2191\u2193".indexOf(working.charAt(0)) >= 0) {
            working = working.substring(1).stripLeading();
        }
        int dotPos = working.indexOf('.');
        if (dotPos < 0) {
            return new ChoiceMenuModel.Option(line, String.valueOf(index));
        }
        String numStr = working.substring(0, dotPos).strip();
        int num;
        try {
            num = Integer.parseInt(numStr);
        } catch (NumberFormatException e) {
            num = index;
        }
        String afterDot = working.substring(dotPos + 1).strip();
        // Detect checkbox prefix: [ ], [x], [X], [✓], [✔]
        boolean checked = false;
        boolean hasCheckbox = false;
        if (afterDot.startsWith("[ ]")) {
            hasCheckbox = true;
            afterDot = afterDot.substring(3).stripLeading();
        } else if (afterDot.startsWith("[x]") || afterDot.startsWith("[X]") || afterDot.startsWith("[✓]") || afterDot.startsWith("[✔]")) {
            hasCheckbox = true;
            checked = true;
            afterDot = afterDot.substring(3).stripLeading();
        }
        // "Yes, and tell Claude what to do next" → label + text-input hint
        Matcher tellMatcher = AND_TELL_CLAUDE_PATTERN.matcher(afterDot);
        if (tellMatcher.matches()) {
            return new ChoiceMenuModel.Option(
                    tellMatcher.group(1).strip(), String.valueOf(num),
                    tellMatcher.group(2).strip(), checked, hasCheckbox, true);
        }
        return new ChoiceMenuModel.Option(afterDot.strip(), String.valueOf(num), null, checked, hasCheckbox);
    }

    /**
     * Returns {@code true} if the (trimmed) line is a keyboard-hint line like
     * {@code "Esc to cancel · Tab to amend · ctrl+e to explain"} or
     * {@code "Enter to select · ↑/↓ to navigate · Esc to cancel"}.
     * These lines follow the last menu option and must not be treated as descriptions.
     */
    private static boolean isHintLine(String trimmed) {
        // Hint lines contain the middle-dot separator "·" used between keyboard shortcuts,
        // or start with typical shortcut keywords.
        if (trimmed.contains("\u00B7")) return true; // ·
        String lower = trimmed.toLowerCase();
        return lower.startsWith("esc ") || lower.startsWith("enter to") || lower.startsWith("tab to")
                || lower.startsWith("shift+tab");
    }

    /**
     * Returns {@code true} if the (trimmed) line consists entirely of box-drawing horizontal
     * characters (e.g. {@code ────────────────────────────────────────}).
     * Such lines separate sections in the terminal and must not be treated as descriptions.
     */
    private static boolean isSeparatorLine(String trimmed) {
        if (trimmed.length() < 4) return false;
        return trimmed.chars().allMatch(c -> c == '\u2500' || c == '\u2501' || c == '\u2014' || c == '-' || c == '=');
    }

    private static boolean isBoxDash(int c) {
        return c == '\u2500' || c == '\u2501' || c == '\u2014' || c == '-' || c == '=';
    }

    /**
     * Returns true for the input-box top border that embeds a label (e.g. git branch name):
     * "\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500 refactor-menu-reorder-e9.5-e9.8 \u2500\u2500".
     * {@link #isSeparatorLine} rejects it (embedded text) and
     * {@link #PLAN_NAME_DASHES_PATTERN} rejects labels with dots or slashes, so without this
     * helper {@code detectSessionState} would mis-classify the idle screen as WORKING.
     * A line qualifies when it starts and ends with box-drawing dashes and those dashes
     * make up at least half of its characters.
     */
    private static boolean isSeparatorLineWithLabel(String trimmed) {
        if (trimmed.length() < 4) return false;
        if (!isBoxDash(trimmed.charAt(0)) || !isBoxDash(trimmed.charAt(1))) return false;
        if (!isBoxDash(trimmed.charAt(trimmed.length() - 1))) return false;
        long dashes = trimmed.chars().filter(ScreenContentDetector::isBoxDash).count();
        return dashes * 2 >= trimmed.length();
    }
}

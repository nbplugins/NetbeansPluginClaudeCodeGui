package io.github.nbplugins.claudecodegui.process;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses the terminal output of Claude Code's {@code /model} selection menu.
 *
 * <p>Supports two numbered formats and a legacy {@code claude-xxx} format:
 *
 * <p><b>Format 1</b> — version string on the right of the separator:
 * <pre>
 * ❯ 1. Default (recommended) ✔  Sonnet 4.6 · Best for everyday tasks
 *   2. Opus                     Opus 4.6 · Most capable for complex work
 * </pre>
 *
 * <p><b>Format 2</b> — {@code (currently X)} token in the description:
 * <pre>
 * ❯ 1. Default (recommended) ✔  Use the default model (currently anthropic/claude-sonnet-4.6) · $3/$15 per Mtok
 *   2. Sonnet (1M context)      Sonnet 4.6 for long sessions · $3/$15 per Mtok
 * </pre>
 *
 * <p><b>Legacy format</b> — bare {@code claude-xxx} identifiers:
 * <pre>
 *   claude-sonnet-4-6
 * ❯ claude-opus-4-5
 * </pre>
 */
public class ModelMenuParser {

    private static final Logger LOG = Logger.getLogger(ModelMenuParser.class.getName());

    /**
     * Parsed result of {@link #parse}: all detected model names, the
     * zero-based index of the currently active model, and the original menu
     * item number of each model (entries skipped by the parser leave gaps, so
     * the menu number is not always {@code index + 1}).
     *
     * @param models       list of model display names; never {@code null}
     * @param currentIndex zero-based index of the active model, or {@code -1}
     * @param menuNumbers  1-based /model menu item number for each model, in the same order as {@code models}
     */
    public record ModelDiscovery(List<String> models, int currentIndex, List<Integer> menuNumbers) {}

    /** Extracts the description part after ✔ or 2+ spaces. */
    private static final Pattern DESC_PAT =
            Pattern.compile("(?:\u2714\\s+|\\s{2,})(.+)$");

    /** Extracts the model id from "(currently X)" in description. */
    private static final Pattern CURRENTLY_PAT =
            Pattern.compile("\\(currently\\s+([^)]+?)\\s*\\)");

    /** Fallback: "Title Case Word N.M" at the tail of the left part. */
    private static final Pattern VERSION_TAIL_PAT =
            Pattern.compile("([A-Z][a-z]+\\s+\\d+\\.\\d+)\\s*$");

    /** Matches a bare version-like name, e.g. "Opus 5.5" or "Sonnet 5" (no decimal required). */
    private static final Pattern NAME_LOOKS_LIKE_VERSION_PAT =
            Pattern.compile("^[A-Z][a-zA-Z]+\\s+\\d+(?:\\.\\d+)?$");

    /**
     * Matches entries the running CLI marks as unsupported and shows greyed out.
     * The phrase must start the description, so a supported model whose description
     * merely mentions "not supported" is not dropped.
     */
    private static final Pattern UNSUPPORTED_FULL_PAT =
            Pattern.compile("^Not\\s+supported\\b", Pattern.CASE_INSENSITIVE);

    /** A terminal may cut the unsupported notice mid-word, e.g. "Not sup". */
    private static final Pattern UNSUPPORTED_TRUNCATED_PAT =
            Pattern.compile("^Not\\s+(?:sup|supp|suppo|suppor|support|supporte|supported)$",
                    Pattern.CASE_INSENSITIVE);

    private static boolean isUnsupportedDescription(String text) {
        if (text == null) return false;
        String trimmed = text.trim();
        return UNSUPPORTED_FULL_PAT.matcher(trimmed).find()
                || UNSUPPORTED_TRUNCATED_PAT.matcher(trimmed).matches();
    }

    /**
     * Whether an option display label (the text after the menu number) is an entry
     * the CLI marks as unsupported, using the same description rules as {@link #parse}.
     * Used by the fallback discovery path so it does not re-add skipped entries.
     */
    public static boolean isSkippedOptionDisplay(String display) {
        if (display == null) return false;
        String text = display.trim();
        String leftPart = text;
        String afterSeparator = "";
        int sep = text.indexOf('·');
        if (sep >= 0) {
            leftPart = text.substring(0, sep);
            afterSeparator = text.substring(sep + 1).trim();
        }
        Matcher descMatcher = DESC_PAT.matcher(leftPart);
        String namePart = leftPart.trim();
        if (descMatcher.find()) {
            namePart = leftPart.substring(0, descMatcher.start()).trim();
            String desc = descMatcher.group(1).trim()
                    .replaceFirst("^✔\\s*", "").trim();
            if (isUnsupportedDescription(desc) || isUnsupportedDescription(afterSeparator)) {
                return true;
            }
        }
        if (namePart.toLowerCase().contains("(disabled)")) return true;
        return isUnsupportedDescription(afterSeparator);
    }

    /**
     * Parses terminal screen lines and returns the discovered models.
     *
     * @param lines terminal screen lines (may contain ANSI-stripped text)
     * @return {@link ModelDiscovery} with models, current index and menu numbers
     */
    public ModelDiscovery parse(List<String> lines) {
        List<String> models = new ArrayList<>();
        List<Integer> menuNumbers = new ArrayList<>();
        int currentIndex = -1;

        for (int li = 0; li < lines.size(); li++) {
            String line = lines.get(li);
            boolean hasCursor = line.trim().matches("^[❯▶>].*");
            boolean hasCheck  = line.contains("\u2714");
            String trimmed = line.trim().replaceFirst("^[❯▶>↑↓]\\s*", "").trim();

            // Numbered format: "N. ..."
            String rawTrimmed = line.trim();
            boolean scrollHint = rawTrimmed.startsWith("↑")
                    || rawTrimmed.startsWith("↓");
            if (trimmed.matches("^\\d+\\..*")) {
                int fallbackOrdinal = menuNumbers.isEmpty()
                        ? 1 : menuNumbers.get(menuNumbers.size() - 1) + 1;
                int ordinal = parseOrdinal(trimmed, fallbackOrdinal);
                // A scrolled menu may draw a scroll-indicator hint above the options
                // ("↑ 5. Sonnet 5.5") that duplicates the real item row; it is a hint,
                // not another option.
                if (scrollHint && hasOtherRealLineWithOrdinal(lines, li, ordinal)) continue;
                // Strip the ordinal (and any following whitespace — some CLI versions emit a
                // single space, others two) first, so a double-space-after-ordinal quirk can
                // never be mistaken for the name/description column boundary below.
                String afterOrdinal = trimmed.replaceFirst("^\\d+\\.\\s*", "");
                boolean hasSeparator = afterOrdinal.indexOf('·') >= 0;
                String leftPart;
                String afterSeparator = "";
                if (hasSeparator) {
                    String[] parts = afterOrdinal.split("[·\\u00b7]", 2);
                    leftPart = parts[0];
                    if (parts.length > 1) afterSeparator = parts[1].trim();
                } else {
                    leftPart = afterOrdinal;
                }
                Matcher descMatcher = DESC_PAT.matcher(leftPart);
                if (descMatcher.find()) {
                    String namePart = leftPart.substring(0, descMatcher.start()).trim();
                    if (namePart.toLowerCase().contains("(disabled)")) continue;
                    String desc = descMatcher.group(1).trim()
                            .replaceFirst("^\u2714\\s*", "").trim();
                    // Skip entries greyed out by the CLI as unavailable in this version.
                    if (isUnsupportedDescription(desc)
                            || isUnsupportedDescription(afterSeparator)) continue;
                    // Format 2: "(currently X)"
                    Matcher currentlyMatcher = CURRENTLY_PAT.matcher(desc);
                    String modelId;
                    if (currentlyMatcher.find()) {
                        modelId = currentlyMatcher.group(1);
                    } else if (!hasSeparator && NAME_LOOKS_LIKE_VERSION_PAT.matcher(namePart).matches()) {
                        // Some newer CLI versions omit the ·-separated version column
                        // entirely and put the version directly in the name slot (e.g.
                        // "Opus 5.5             For complex work..."), leaving no version
                        // string in the description at all. Take the name here only because
                        // it itself looks like a bare version ("Word N[.M]") — a missing
                        // separator alone is not enough, since a truncated terminal line can
                        // also lack one while still being the old "name  version · desc"
                        // shape (see format2-truncated), whose name column never looks like a
                        // version.
                        modelId = namePart;
                    } else {
                        modelId = desc;
                    }
                    int existing = menuNumbers.indexOf(ordinal);
                    if (existing >= 0) {
                        if (hasCheck) currentIndex = existing;
                        if (modelId.length() > models.get(existing).length()) {
                            models.set(existing, modelId);
                        }
                        continue;
                    }
                    if (hasCheck) currentIndex = models.size();
                    models.add(modelId);
                    menuNumbers.add(ordinal);
                    continue;
                }
                // Fallback: version at tail of left part (a trailing checkmark
                // can sit right after the name when the row is truncated).
                String tailPart = leftPart.replaceFirst("\\s*\u2714\\s*$", "").trim();
                Matcher tailMatcher = VERSION_TAIL_PAT.matcher(tailPart);
                if (tailMatcher.find()) {
                    // A "·" separator can carry the unsupported notice outside leftPart.
                    if (isUnsupportedDescription(afterSeparator)) continue;
                    String modelName = tailMatcher.group(1).trim();
                    int existing = menuNumbers.indexOf(ordinal);
                    if (existing >= 0) {
                        if (hasCheck) currentIndex = existing;
                        if (modelName.length() > models.get(existing).length()) {
                            models.set(existing, modelName);
                        }
                        continue;
                    }
                    if (hasCheck) currentIndex = models.size();
                    models.add(modelName);
                    menuNumbers.add(ordinal);
                    continue;
                }
            }

            // Legacy format: "claude-xxx" or "claude/xxx"
            if (trimmed.startsWith("claude-") && !trimmed.contains(" ")) {
                if (scrollHint && hasOtherLegacyModelLine(lines, li, trimmed)) continue;
                if (hasCursor) currentIndex = models.size();
                models.add(trimmed);
                menuNumbers.add(models.size());
            } else if (trimmed.matches("(?i)claude[\\-/][\\w\\-\\.]+")) {
                if (scrollHint && hasOtherLegacyModelLine(lines, li, trimmed)) continue;
                if (hasCursor) currentIndex = models.size();
                models.add(trimmed);
                menuNumbers.add(models.size());
            }
        }

        return new ModelDiscovery(models, currentIndex, menuNumbers);
    }

    /** Whether another line besides {@code skipIndex} carries the same legacy model name. */
    private static boolean hasOtherLegacyModelLine(List<String> lines, int skipIndex,
                                                   String name) {
        String skipped = lines.get(skipIndex).trim();
        for (int i = 0; i < lines.size(); i++) {
            if (i == skipIndex) continue;
            String raw = lines.get(i).trim();
            String stripped = raw.replaceFirst("^[❯▶>↑↓]\\s*", "").trim();
            if (!stripped.equals(name)) continue;
            if (stripped.equals(skipped.replaceFirst("^[❯▶>↑↓]\\s*", "").trim())
                    && i < skipIndex) continue;
            if (isPreviewHintComparedTo(raw, skipped)) continue;
            return true;
        }
        return false;
    }

    /**
     * Whether a non-indicator numbered line other than {@code skipIndex} carries the same
     * 1-based ordinal.
     */
    private static boolean hasOtherRealLineWithOrdinal(List<String> lines, int skipIndex,
                                                       int ordinal) {
        String skipped = lines.get(skipIndex).trim();
        for (int i = 0; i < lines.size(); i++) {
            if (i == skipIndex) continue;
            String raw = lines.get(i).trim();
            if (raw.equals(skipped) && i < skipIndex) continue;
            String stripped = raw.replaceFirst("^[❯▶>↑↓]\\s*", "").trim();
            if (!stripped.matches("^\\d+\\..*")) continue;
            int dot = stripped.indexOf('.');
            try {
                if (Integer.parseInt(stripped.substring(0, dot)) == ordinal) {
                    if (isPreviewHintComparedTo(raw, skipped)) continue;
                    return true;
                }
            } catch (NumberFormatException ignored) {
                // not an ordinal
            }
        }
        return false;
    }

    /**
     * Whether an indicator-marked row is a short preview hint rather than a real edge
     * option row (which may itself carry a {@code ↑}/{@code ↓} marker).
     */
    private static boolean isPreviewHintComparedTo(String candidate, String other) {
        boolean candidateHasMarker = candidate.matches("^[❯▶>↑↓].*")
                || candidate.contains("✔");
        boolean otherHasMarker = other.matches("^[❯▶>↑↓].*") || other.contains("✔");
        if (candidateHasMarker != otherHasMarker) return !candidateHasMarker;
        return candidate.length() < other.length();
    }

    /** Parses the 1-based ordinal from a line like {@code "12.  Opus 5"}, or returns {@code fallback}. */
    private static int parseOrdinal(String trimmed, int fallback) {
        int dot = trimmed.indexOf('.');
        if (dot <= 0) {
            LOG.fine("[ModelMenuParser] unparseable menu ordinal, using " + fallback
                    + ": " + trimmed);
            return fallback;
        }
        try {
            return Integer.parseInt(trimmed.substring(0, dot));
        } catch (NumberFormatException e) {
            LOG.fine("[ModelMenuParser] unparseable menu ordinal, using " + fallback
                    + ": " + trimmed);
            return fallback;
        }
    }
}

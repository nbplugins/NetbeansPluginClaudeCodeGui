package io.github.nbplugins.claudecodegui.mcp;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal splitter of a Bash command line into simple commands, aware of
 * quoting, redirections, here-documents and command substitutions. It covers
 * what {@link BashFileWriteDetector} needs and never fails on malformed input.
 */
final class ShellParser {

    /** Stands in words for a {@code $} that quoting keeps the shell from expanding. */
    static final char LITERAL_DOLLAR = '\u0001';

    /** An output redirection of standard output to a file. */
    record Redirect(String target) {}

    /** One simple command. */
    static final class Command {
        final List<String> words = new ArrayList<>();
        final List<Redirect> outputs = new ArrayList<>();
        String heredoc;
        /** Whether the shell expands variables in the here-document. */
        boolean heredocExpands;
        String input;
        boolean piped;
        /** Words with an unquoted glob character or variable, which may expand as a file mask. */
        final Set<String> expandable = new HashSet<>();
        /** Bodies of the {@code $(...)} and backtick substitutions of this command. */
        final List<String> substitutions = new ArrayList<>();
        /** {@code &&} or {@code ||} if the command runs depending on the previous one. */
        String joinedBy;
        /** Whether the command is part of a pipeline, so it runs in a child shell. */
        boolean inPipeline;

        private boolean isEmpty() {
            return words.isEmpty() && outputs.isEmpty() && heredoc == null && input == null;
        }
    }

    private record PendingHeredoc(Command command, String delimiter, boolean stripTabs, boolean quoted) {}

    private enum Next { WORD, OUTPUT, INPUT, HEREDOC, HERESTRING, IGNORED }

    /** The operator and delimiter of a here-document; group 2 is the delimiter. */
    private static final Pattern HEREDOC_START =
            Pattern.compile("<<(?!<)-?[ \\t]*\\\\?(['\"]?)([A-Za-z_][\\w-]*)\\1");

    private final String source;
    private final List<Command> commands = new ArrayList<>();
    private final List<PendingHeredoc> heredocs = new ArrayList<>();
    private final StringBuilder word = new StringBuilder();
    private boolean inWord;
    private boolean wordQuoted;
    private boolean wordExpandable;
    private int openSubshells;
    /** Whether there is a {@code ( ... )} subshell or a background command. */
    boolean structured;
    /** Inside {@code [[ ]]}, where {@code <} and {@code >} compare strings. */
    private boolean inTest;
    private static final Set<String> BEFORE_TEST =
            Set.of("if", "elif", "while", "until", "then", "else", "do", "!", "{", "time");
    private Command current = new Command();
    private Next next = Next.WORD;
    private boolean stripTabs;
    private int pos;

    ShellParser(String source) {
        this.source = source;
    }

    List<Command> parse() {
        int length = source.length();
        while (pos < length) {
            char c = source.charAt(pos);
            if (c == '\\') {
                if (pos + 1 < length && source.charAt(pos + 1) != '\n') {
                    append(literal(source.charAt(pos + 1)));
                    wordQuoted = true;
                }
                pos += 2;
            } else if (c == '\'') {
                int end = source.indexOf('\'', pos + 1);
                if (end < 0) end = length;
                word.append(source.substring(pos + 1, end).replace('$', LITERAL_DOLLAR));
                inWord = true;
                wordQuoted = true;
                pos = end + 1;
            } else if (c == '"') {
                doubleQuoted();
            } else if (c == '$' && source.startsWith("$(", pos)) {
                substitution();
            } else if (c == '`') {
                backticks();
            } else if (c == '#' && !inWord) {
                int end = source.indexOf('\n', pos);
                pos = end < 0 ? length : end;
            } else if (c == ' ' || c == '\t' || c == '\r') {
                endWord();
                pos++;
            } else if (c == '\n') {
                endCommand(false);
                pos++;
                readHeredocs();
            } else if (c == '>' || c == '<' || (c == '&' && source.startsWith("&>", pos))) {
                // A descriptor number such as 2 in "2>" stays part of the redirection
                if (inWord && word.toString().equals("]]")) endWord();
                if (inTest && c != '&') {
                    endWord();
                    append(c);
                    pos++;
                } else {
                    redirection();
                }
            } else if (c == '(' && !inWord && source.startsWith("((", pos)) {
                int end = source.indexOf("))", pos + 2);
                pos = end < 0 ? length : end + 2;
            } else if (c == ';' || c == '|' || c == '&' || c == '(' || c == ')') {
                boolean pipe = c == '|' && !source.startsWith("||", pos);
                boolean background = c == '&' && !source.startsWith("&&", pos)
                        && (pos == 0 || source.charAt(pos - 1) != '|');
                endCommand(pipe);
                if (pipe && !commands.isEmpty()) {
                    commands.get(commands.size() - 1).inPipeline = true;
                    current.inPipeline = true;
                }
                structured |= background;
                if (source.startsWith("||", pos) || source.startsWith("&&", pos)) {
                    current.joinedBy = source.substring(pos, pos + 2);
                }
                pos += source.startsWith("||", pos) || source.startsWith("&&", pos) ? 2 : 1;
                // The ")" of a case pattern has no matching "("
                if (c == '(') {
                    openSubshells++;
                } else if (c == ')' && openSubshells > 0) {
                    openSubshells--;
                    structured = true;
                }
            } else {
                wordExpandable |= c == '*' || c == '?' || c == '[' || c == '$';
                append(c);
                pos++;
            }
        }
        endCommand(false);
        return commands;
    }

    private void append(char c) {
        word.append(c);
        inWord = true;
    }

    private void doubleQuoted() {
        inWord = true;
        wordQuoted = true;
        pos++;
        while (pos < source.length() && source.charAt(pos) != '"') {
            char c = source.charAt(pos);
            if (c == '\\' && pos + 1 < source.length() && "\"\\$`\n".indexOf(source.charAt(pos + 1)) >= 0) {
                word.append(literal(source.charAt(pos + 1)));
                pos += 2;
            } else if (source.startsWith("$(", pos)) {
                substitution();
            } else if (c == '`') {
                backticks();
            } else {
                word.append(c);
                pos++;
            }
        }
        pos++;
    }

    private static char literal(char c) {
        return c == '$' ? LITERAL_DOLLAR : c;
    }

    private void backticks() {
        int end = source.indexOf('`', pos + 1);
        if (end < 0) end = source.length();
        current.substitutions.add(source.substring(pos + 1, end));
        append('$');
        pos = end + 1;
    }

    /** Returns the substitutions the shell performs in a text it expands like a quoted string. */
    private static List<String> substitutionsIn(String text) {
        ShellParser parser = new ShellParser('"' + text.replace("\\\"", "").replace("\"", "") + '"');
        return parser.parse().stream().flatMap(command -> command.substitutions.stream()).toList();
    }

    /** Consumes {@code $(...)}; the word keeps a bare {@code $} as an unknown value. */
    private void substitution() {
        int depth = 0;
        int i = pos + 1;
        char quote = 0;
        // "<<" in $((...)) is a shift
        boolean arithmetic = source.startsWith("$((", pos);
        List<String> delimiters = new ArrayList<>();
        for (; i < source.length(); i++) {
            char c = source.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (!arithmetic && c == '<' && source.startsWith("<<", i)) {
                Matcher heredoc = HEREDOC_START.matcher(source).region(i, source.length());
                if (heredoc.lookingAt()) {
                    delimiters.add(heredoc.group(2));
                    i = heredoc.end() - 1;
                } else {
                    i += source.startsWith("<<<", i) ? 2 : 1;
                }
            } else if (c == '\n' && !delimiters.isEmpty()) {
                // Here-document bodies are text: their quotes and parentheses do not count
                i = skipBodies(i + 1, delimiters) - 1;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                break;
            }
        }
        // $((...)) is arithmetic: it runs nothing but the substitutions inside it
        if (source.startsWith("$((", pos) && i < source.length() && source.charAt(i - 1) == ')') {
            current.substitutions.addAll(substitutionsIn(source.substring(pos + 3, i - 1)));
        } else {
            current.substitutions.add(source.substring(pos + 2, Math.min(i, source.length())));
        }
        append('$');
        pos = i + 1;
    }

    /**
     * Returns the index after the bodies of the here-documents starting at
     * {@code from}, and clears the delimiters.
     */
    private int skipBodies(int from, List<String> delimiters) {
        int i = from;
        for (String delimiter : delimiters) {
            while (i < source.length()) {
                int end = source.indexOf('\n', i);
                if (end < 0) end = source.length();
                String line = source.substring(i, end).replaceFirst("^\t+", "");
                // Bash also ends the document at "EOF)"
                if (line.startsWith(delimiter + ")")) {
                    i = source.indexOf(delimiter, i) + delimiter.length();
                    break;
                }
                i = end + 1;
                if (line.equals(delimiter)) break;
            }
        }
        delimiters.clear();
        return Math.min(i, source.length());
    }

    private void redirection() {
        // A number right before the operator is a file descriptor, not a word
        boolean otherDescriptor = false;
        if (inWord && word.toString().matches("\\d+")) {
            otherDescriptor = !word.toString().equals("1");
            word.setLength(0);
            inWord = false;
        }
        endWord();
        if (source.startsWith("<<<", pos)) {
            next = Next.HERESTRING;
            pos += 3;
        } else if (source.startsWith("<<", pos)) {
            stripTabs = source.startsWith("<<-", pos);
            next = Next.HEREDOC;
            pos += stripTabs ? 3 : 2;
        } else if (source.charAt(pos) == '<') {
            next = Next.INPUT;
            pos++;
        } else {
            if (source.charAt(pos) == '&') pos++;
            pos++;
            if (pos < source.length() && (source.charAt(pos) == '>' || source.charAt(pos) == '|')) pos++;
            if (pos < source.length() && source.charAt(pos) == '&') {
                pos++;
                next = Next.IGNORED;
            } else {
                next = otherDescriptor ? Next.IGNORED : Next.OUTPUT;
            }
        }
    }

    private void endWord() {
        if (!inWord) return;
        String text = word.toString();
        word.setLength(0);
        inWord = false;
        boolean quoted = wordQuoted;
        wordQuoted = false;
        if (wordExpandable) current.expandable.add(text);
        wordExpandable = false;
        switch (next) {
            case WORD -> {
                if (text.equals("[[") && !quoted && BEFORE_TEST.containsAll(current.words)) inTest = true;
                if (text.equals("]]")) inTest = false;
                current.words.add(text);
            }
            case OUTPUT -> current.outputs.add(new Redirect(text));
            case INPUT -> current.input = text;
            case HEREDOC -> heredocs.add(new PendingHeredoc(current, text, stripTabs, quoted));
            case HERESTRING -> {
                current.heredoc = text;
                current.heredocExpands = true; // quoted dollars are already protected
            }
            case IGNORED -> { }
        }
        next = Next.WORD;
    }

    private void endCommand(boolean pipe) {
        endWord();
        boolean heredocPending = heredocs.stream().anyMatch(h -> h.command() == current);
        if (!current.isEmpty() || heredocPending) {
            commands.add(current);
            current = new Command();
            current.piped = pipe;
        }
        next = Next.WORD;
    }

    private void readHeredocs() {
        for (PendingHeredoc heredoc : heredocs) {
            StringBuilder body = new StringBuilder();
            while (pos < source.length()) {
                int end = source.indexOf('\n', pos);
                if (end < 0) end = source.length();
                String line = source.substring(pos, end);
                pos = end + 1;
                if (heredoc.stripTabs()) line = line.replaceFirst("^\t+", "");
                if (line.equals(heredoc.delimiter())) break;
                body.append(line).append('\n');
            }
            heredoc.command().heredoc = body.toString();
            heredoc.command().heredocExpands = !heredoc.quoted();
            if (!heredoc.quoted()) heredoc.command().substitutions.addAll(substitutionsIn(body.toString()));
        }
        heredocs.clear();
    }
}

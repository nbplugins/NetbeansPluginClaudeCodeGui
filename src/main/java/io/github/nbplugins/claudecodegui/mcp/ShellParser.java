package io.github.nbplugins.claudecodegui.mcp;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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
        /** {@code 1} marks the start of a {@code ( ... )} subshell and {@code -1} its end. */
        int subshell;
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

    private final String source;
    private final List<Command> commands = new ArrayList<>();
    private final List<PendingHeredoc> heredocs = new ArrayList<>();
    private final StringBuilder word = new StringBuilder();
    private boolean inWord;
    private boolean wordQuoted;
    private boolean wordExpandable;
    private int openSubshells;
    /** Index of the first command of the current {@code &&}/{@code ||} list, per subshell level. */
    private final Deque<Integer> outerListStarts = new ArrayDeque<>();
    private int listStart;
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
                // A line ending in an operator continues the list
                if (current.joinedBy == null && !current.piped) listStart = commands.size();
                pos++;
                readHeredocs();
            } else if (c == '>' || c == '<' || (c == '&' && source.startsWith("&>", pos))) {
                redirection();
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
                if (background) {
                    // The whole list before "&" runs in a child shell
                    commands.add(listStart, marker(1));
                    commands.add(marker(-1));
                }
                if (background || c == ';') listStart = commands.size();
                if (source.startsWith("||", pos) || source.startsWith("&&", pos)) {
                    current.joinedBy = source.substring(pos, pos + 2);
                }
                pos += source.startsWith("||", pos) || source.startsWith("&&", pos) ? 2 : 1;
                // The ")" of a case pattern has no matching "("
                if (c == '(') {
                    openSubshells++;
                    commands.add(marker(1));
                    outerListStarts.push(listStart);
                    listStart = commands.size();
                } else if (c == ')' && openSubshells > 0) {
                    openSubshells--;
                    commands.add(marker(-1));
                    listStart = outerListStarts.pop();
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

    private static Command marker(int subshell) {
        Command marker = new Command();
        marker.subshell = subshell;
        return marker;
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
        for (; i < source.length(); i++) {
            char c = source.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"') {
                quote = c;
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
            case WORD -> current.words.add(text);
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

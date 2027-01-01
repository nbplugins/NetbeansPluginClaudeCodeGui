package io.github.nbplugins.claudecodegui.mcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Heuristically decides whether a Bash command edits project files, so that
 * Claude can be told to use Edit/Write and the IDE can show a diff.
 *
 * <p>The rule is deliberately simple: a command is rejected only when it is
 * plainly a direct edit of a project file. Whatever the detector does not follow
 * (branches, nested shells, changed or unknown directories and variables,
 * wrapper options) is left to the user if it can write a file.
 *
 * <p>This corrects a habit of the model; it is not a security barrier. Writes
 * made by project scripts, modules and other programs are not detected.
 */
public final class BashFileWriteDetector {

    /** What to do with a command, ordered from least to most restrictive. */
    public enum Verdict {
        /** Leave the command to Claude Code's normal permission flow. */
        PASS,
        /** The command may edit a project file: ask the user. */
        ASK,
        /** The command edits a project file. */
        REJECT
    }

    /**
     * Classification of a command.
     *
     * @param verdict what to do
     * @param script  the script or command to show for {@link Verdict#ASK}, otherwise {@code null}
     */
    public record Result(Verdict verdict, String script) {
        private static final Result PASS = new Result(Verdict.PASS, null);
        private static final Result REJECT = new Result(Verdict.REJECT, null);

        private Result worst(Result other) {
            return other.verdict.compareTo(verdict) > 0 ? other : this;
        }
    }

    /** Where a written file is, as far as the detector can tell. */
    private enum Location { OUTSIDE, INSIDE, UNKNOWN }

    /** Nesting limit for nested shells and script values. */
    private static final int MAX_DEPTH = 4;
    private static final long MAX_SCRIPT_BYTES = 200_000;

    private static final Set<String> SHELLS = Set.of("bash", "sh", "zsh", "dash");
    private static final Pattern PYTHON = Pattern.compile("python(\\d(\\.\\d+)?)?");
    private static final Set<String> WRAPPERS = Set.of(
            "sudo", "env", "nohup", "nice", "time", "timeout", "command", "exec", "stdbuf", "setsid");
    private static final Set<String> KEYWORDS = Set.of("do", "then", "else", "elif", "if", "!", "{", "}");
    /** Words that make the flow of a command line something the detector does not follow. */
    private static final Set<String> CONTROL = Set.of(
            "if", "case", "for", "while", "until", "function", "{", "eval", "source", ".");
    /** Commands after which {@code && cd} is taken to happen. */
    private static final Set<String> SETUP_COMMANDS = Set.of("cd", "mkdir", "rm", "export", "set");
    /** A Python function with its indented or same-line body. */
    private static final Pattern PY_FUNCTION = Pattern.compile(
            "(?m)^([ \\t]*)(?:async[ \\t]+)?def\\b.*(?:\\n(?:\\1[ \\t]+.*|[ \\t]*$))*");
    private static final Pattern JS_FUNCTION = Pattern.compile("\\bfunction\\b[^{]*\\{");
    /** A keyword after which JavaScript reads {@code /} as a regular expression. */
    private static final Pattern AFTER_KEYWORD =
            Pattern.compile("(?<![\\w.])(return|typeof|case|throw|yield|await|in|of)\\s*$");
    private static final Pattern ASSIGNMENT = Pattern.compile("([A-Za-z_]\\w*)=(.*)", Pattern.DOTALL);
    private static final Pattern VARIABLE = Pattern.compile("\\$(?:\\{([A-Za-z_]\\w*)}|([A-Za-z_]\\w*))");
    private static final Pattern GLOB = Pattern.compile("[*?]|\\[.+]");

    private static final Pattern STRING_LITERAL = Pattern.compile("([rfbu]{0,2})(['\"])([^'\"]*)\\2");
    private static final Pattern F_STRING_FIELD = Pattern.compile("\\{([A-Za-z_]\\w*)}");

    // --- script analysis ---------------------------------------------------

    private static final Pattern SCRIPT_BULK = Pattern.compile(
            "\\b(glob|iglob|rglob|walk|iterdir|listdir|scandir|readdir|readdirSync)\\s*\\(");

    /** A call of {@code open}; group 1 is the receiver of a method call, if any. */
    private static final Pattern PY_OPEN = Pattern.compile("(?:(\\w+|[)\\]])\\s*\\.\\s*)?\\bopen\\s*\\(");
    /** Modules whose {@code open} takes the file first, like the builtin. */
    private static final Set<String> PY_OPEN_MODULES = Set.of("io", "codecs", "gzip", "bz2", "lzma", "builtins");
    private static final Pattern PY_MODE = Pattern.compile("['\"][rwaxbtU+]+['\"]");
    private static final Pattern KEYWORD = Pattern.compile("([A-Za-z_]\\w*)\\s*=(?!=)\\s*(.*)", Pattern.DOTALL);
    private static final Pattern JS_OPEN = Pattern.compile("\\b(?:openSync|open)\\s*\\(");
    /** {@code path.write_text(...)}; group 1 is {@code Path(...)} or a variable name, if the receiver is one. */
    private static final Pattern PY_PATH_WRITE = Pattern.compile(
            "(\\bPath\\([^()]*\\)|\\b[A-Za-z_]\\w*)?\\s*\\.\\s*(?:write_text|write_bytes)\\s*\\(");
    private static final Pattern PATH_CALL = Pattern.compile("(?:pathlib\\.)?Path\\(([^()]*)\\)");
    private static final Pattern PATH_CALL_BEFORE = Pattern.compile("\\bPath\\([^()]*\\)$");
    private static final Pattern PY_OTHER_WRITE = Pattern.compile(
            "\\binplace\\s*=\\s*(True|1)\\b");
    private static final Pattern PY_RISK = Pattern.compile(
            "\\bsubprocess\\b|\\bshutil\\b|\\bchdir\\b|\\bos\\s*\\.\\s*(system|popen|exec\\w*|spawn\\w*|rename|renames|replace"
            + "|remove|unlink|rmdir|removedirs|mkdir|makedirs|symlink|link|truncate|chmod|write|open)\\b"
            + "|\\.(rename|unlink|rmdir|mkdir|touch|symlink_to|hardlink_to|extract|extractall)\\s*\\("
            + "|(?<![\\w.])(exec|eval|compile|__import__)\\s*\\("
            + "|(?<!sys\\.stdout)(?<!sys\\.stderr)\\.write(lines)?\\s*\\(");
    private static final Pattern PY_IMPORT = Pattern.compile(
            "(?m)(?:^|;)[ \\t]*(?:from[ \\t]+([\\w.]+)[ \\t]+import\\b|import[ \\t]+([\\w.]+(?:[ \\t]+as[ \\t]+\\w+)?"
            + "(?:[ \\t]*,[ \\t]*[\\w.]+(?:[ \\t]+as[ \\t]+\\w+)?)*))");
    private static final Set<String> PY_SAFE_MODULES = Set.of(
            "__future__", "argparse", "ast", "base64", "bisect", "collections", "configparser", "copy", "csv",
            "dataclasses", "datetime", "difflib", "enum", "fileinput", "fnmatch", "functools", "glob",
            "hashlib", "heapq", "html", "io", "itertools", "json", "math", "operator", "os", "os.path",
            "pathlib", "pprint", "random", "re", "statistics", "string", "struct", "sys", "textwrap",
            "time", "tomllib", "typing", "unicodedata", "urllib.parse", "uuid", "xml", "zipfile", "zlib");

    private static final Pattern JS_WRITE = Pattern.compile(
            "\\b(writeFile|writeFileSync|appendFile|appendFileSync|createWriteStream)\\b");
    /** A call of a {@link #JS_WRITE} function; group 1 is the target expression. */
    private static final Pattern JS_WRITE_CALL = Pattern.compile(
            "\\G\\s*\\(\\s*((?:[^(),]|\\([^()]*\\))+?)\\s*[,)]");
    /** A name listed in a destructuring or import clause, which does not write by itself. */
    private static final Pattern JS_BINDING = Pattern.compile("\\G\\s*(,[\\w\\s,]*)?}\\s*(=|from\\b)");
    private static final Pattern JS_RISK = Pattern.compile(
            "\\bchild_process\\b|\\bchdir\\b|\\.openSync\\b(?!\\s*\\()|\\b(ftruncate|chmod|chown|link|writev|mkdtemp|rename|unlink|rmdir|rm|cp|copyFile|mkdir|truncate|symlink)(Sync)?\\s*\\("
            + "|(?<![\\w.])eval\\s*\\(");
    private static final Pattern JS_IMPORT = Pattern.compile(
            "(?:\\brequire\\s*\\(|\\bimport\\s*\\(|\\bfrom)\\s*['\"]([^'\"]+)['\"]");
    private static final Set<String> JS_SAFE_MODULES = Set.of(
            "assert", "crypto", "events", "fs", "fs/promises", "os", "path", "querystring",
            "readline", "stream", "url", "util", "zlib");

    private final Path root;
    private final boolean strict;
    private final Map<String, String> variables = new HashMap<>();
    /** Files the command itself creates from a here-document, which may not exist yet. */
    private final Map<Path, String> heredocFiles;
    private Path dir;
    /** Whether {@link #dir} is certainly where the shell is. */
    private boolean dirKnown;
    /** The command line being analysed. */
    private String source;
    /** Arguments of the current simple command that the shell expands as file masks. */
    private Set<String> masks = Set.of();

    private BashFileWriteDetector(Path dir, boolean dirKnown, Path root, boolean strict,
                                  Map<Path, String> heredocFiles) {
        this.dir = dir;
        this.dirKnown = dirKnown;
        this.root = root;
        this.strict = strict;
        this.heredocFiles = heredocFiles;
        variables.put("HOME", System.getProperty("user.home"));
        variables.put("TMPDIR", "/tmp");
    }

    /**
     * Classifies a Bash command.
     *
     * @param command     the command line, possibly compound and with here-documents
     * @param cwd         directory the command runs in
     * @param projectRoot root directory of the session's project
     * @param strict      {@code true} to reject bulk edits too
     * @return the classification
     */
    public static Result classify(String command, String cwd, String projectRoot, boolean strict) {
        if (command == null || projectRoot == null) return Result.PASS;
        try {
            Path root = Path.of(projectRoot).toAbsolutePath().normalize();
            Path dir = cwd == null ? root : Path.of(cwd).toAbsolutePath().normalize();
            return new BashFileWriteDetector(dir, true, root, strict, new HashMap<>()).shell(command, 0, false);
        } catch (InvalidPathException e) {
            return Result.PASS;
        }
    }

    // --- shell level -------------------------------------------------------

    private Result shell(String text, int depth, boolean bulk) {
        if (depth > MAX_DEPTH) return new Result(Verdict.ASK, text);
        source = text;
        ShellParser parser = new ShellParser(text);
        List<ShellParser.Command> commands = parser.parse();
        // A subshell or background command anywhere, or a control construct so far
        boolean structured = parser.structured;

        Result result = Result.PASS;
        int loops = 0;
        int branches = 0;
        boolean setupOnly = true; // every earlier command of the && chain is a setup command
        for (ShellParser.Command command : commands) {
            for (String substitution : command.substitutions) {
                result = result.worst(nested(substitution, dirKnown, depth, bulk || loops > 0));
            }
            String first = command.words.isEmpty() ? "" : command.words.get(0);
            if (command.joinedBy == null && !command.piped) setupOnly = true;
            structured |= CONTROL.contains(first);
            if (first.equals("if") || first.equals("case")) branches++;
            if (first.equals("fi") || first.equals("esac")) branches = Math.max(0, branches - 1);
            if (first.equals("done")) loops = Math.max(0, loops - 1);
            if (first.equals("for") || first.equals("while") || first.equals("until")) {
                loops++;
                continue;
            }
            boolean certain = !structured && !command.inPipeline
                    && (command.joinedBy == null || (command.joinedBy.equals("&&") && setupOnly));
            // A variable bound in one place keeps its value whatever surrounds the later commands
            boolean assigns = command.joinedBy == null && !command.inPipeline && branches == 0 && loops == 0;
            Result found = simple(command, certain, assigns, depth, bulk || loops > 0);
            // An edit that may not happen is for the user to judge
            boolean conditional = branches > 0 || "||".equals(command.joinedBy);
            result = result.worst(conditional ? ask(found, text) : found);
            setupOnly &= SETUP_COMMANDS.contains(first);
        }
        return result;
    }

    /** Turns a rejection into a question. */
    private static Result ask(Result result, String shown) {
        return result.verdict() == Verdict.REJECT ? new Result(Verdict.ASK, shown) : result;
    }

    /**
     * Analyses a command run by another shell or wrapper. Its state is separate,
     * and what it does is never certain enough for a rejection.
     */
    private Result nested(String text, boolean directoryKnown, int depth, boolean bulk) {
        BashFileWriteDetector child = new BashFileWriteDetector(dir, directoryKnown, root, strict, heredocFiles);
        return ask(child.shell(text, depth + 1, bulk), text);
    }

    private Result simple(ShellParser.Command command, boolean certain, boolean assigns, int depth,
                          boolean bulk) {
        List<String> words = new ArrayList<>();
        for (String word : command.words) words.add(expand(word));
        if (command.heredoc != null && command.heredocExpands) command.heredoc = expand(command.heredoc);

        masks = command.expandable.stream().map(this::expand).filter(word -> GLOB.matcher(word).find())
                .collect(java.util.stream.Collectors.toSet());

        Result result = Result.PASS;
        for (ShellParser.Redirect redirect : command.outputs) {
            String target = expand(redirect.target());
            result = result.worst(redirected(target, bulk));
            if (location(target, dirKnown) != Location.UNKNOWN) {
                Path file = resolve(target);
                // Without a here-document the new contents cannot be known
                if (file != null) heredocFiles.put(file, command.heredoc);
            }
        }

        boolean assignmentsOnly = words.stream().allMatch(word -> ASSIGNMENT.matcher(word).matches());
        if (assignmentsOnly) {
            for (String word : words) {
                Matcher assignment = ASSIGNMENT.matcher(word);
                if (assignment.matches() && assigns && boundOnce(assignment.group(1)) && !assignment.group(2).contains("$")) {
                    variables.put(assignment.group(1), assignment.group(2));
                } else if (assignment.matches()) {
                    variables.remove(assignment.group(1));
                }
            }
            return result;
        }

        while (!words.isEmpty()) {
            String name = baseName(words.get(0));
            if (ASSIGNMENT.matcher(words.get(0)).matches() || KEYWORDS.contains(name)) {
                words.remove(0);
            } else if (WRAPPERS.contains(name)) {
                words.remove(0);
                if (!words.isEmpty() && words.get(0).startsWith("-")) {
                    return result.worst(wrapped(name, words, command, depth, bulk));
                }
                if (name.equals("timeout") && !words.isEmpty()) words.remove(0); // the duration
            } else {
                break;
            }
        }
        return words.isEmpty() ? result : result.worst(program(words, command, certain, depth, bulk));
    }

    /** Whether the command line gives the variable a value in one place only. */
    private boolean boundOnce(String name) {
        // Assignments, loop variables and the builtins that set a variable by name
        Pattern binding = Pattern.compile("(?<![\\w$.{])" + name + "\\+?=|\\b(?:for|select)\\s+" + name + "\\b"
                + "|\\b(?:read|unset|getopts|mapfile|readarray|-v)\\b[^;\\n]*\\b" + name + "\\b");
        return binding.matcher(source).results().count() == 1;
    }

    /**
     * A wrapper with options of its own: they are not interpreted, so the
     * program is looked for among the words and the directory is not trusted.
     */
    private Result wrapped(String wrapper, List<String> words, ShellParser.Command command, int depth,
                           boolean bulk) {
        if (wrapper.equals("command") && words.get(0).matches("-[vV]")) return Result.PASS;
        for (int i = 0; i + 1 < words.size(); i++) {
            // env -S splits its operand; the remaining arguments stay as they are
            if (words.get(i).equals("-S") || words.get(i).equals("--split-string")) {
                List<String> split = new ArrayList<>();
                new ShellParser(words.get(i + 1)).parse().forEach(part -> part.words.forEach(
                        word -> split.add(word.replace(ShellParser.LITERAL_DOLLAR, '$'))));
                split.addAll(words.subList(i + 2, words.size()));
                return embedded(split, command, false, depth, bulk);
            }
        }
        return embedded(words, command, false, depth, bulk);
    }

    /** Finds an analysed program among the arguments of a command that runs another one. */
    private Result embedded(List<String> words, ShellParser.Command command, boolean directoryKnown,
                            int depth, boolean bulk) {
        for (int i = 0; i < words.size(); i++) {
            String name = baseName(words.get(i));
            if (name.equals("sed") || name.equals("perl") || name.equals("tee") || SHELLS.contains(name)
                    || PYTHON.matcher(name).matches() || name.equals("node") || name.equals("nodejs")) {
                BashFileWriteDetector child = new BashFileWriteDetector(
                        dir, directoryKnown && dirKnown, root, strict, heredocFiles);
                child.source = source;
                child.masks = masks;
                Result found = child.program(words.subList(i, words.size()), command, false, depth + 1, bulk);
                return directoryKnown ? found : ask(found, source);
            }
        }
        return Result.PASS;
    }

    private static String baseName(String word) {
        return word.substring(word.lastIndexOf('/') + 1);
    }

    private Result program(List<String> words, ShellParser.Command command, boolean certain, int depth,
                           boolean bulk) {
        String name = baseName(words.get(0));
        List<String> args = words.subList(1, words.size());

        if (name.equals("cd") || name.equals("pushd") || name.equals("popd")) {
            changeDirectory(name, args, certain);
            return Result.PASS;
        }
        if (name.equals("xargs")) {
            List<String> rest = new ArrayList<>(args);
            rest.add("*");
            return embedded(rest, command, true, depth, true);
        }
        if (name.equals("find")) {
            for (int i = 0; i < args.size(); i++) {
                if (args.get(i).startsWith("-exec") || args.get(i).startsWith("-ok")) {
                    return embedded(args.subList(i + 1, args.size()), command, true, depth, true);
                }
            }
            return Result.PASS;
        }
        if (name.equals("eval")) return nested(String.join(" ", args), false, depth, bulk);
        if (name.equals("sed") || name.equals("perl")) return inPlace(name, args, bulk);
        if (name.equals("tee")) {
            Result result = Result.PASS;
            for (String arg : args) {
                if (!arg.startsWith("-")) result = result.worst(redirected(arg, bulk));
            }
            return result;
        }
        if (SHELLS.contains(name)) return nestedShell(args, command, depth, bulk);
        if (PYTHON.matcher(name).matches()) return interpreter(false, args, command, bulk);
        if (name.equals("node") || name.equals("nodejs")) return interpreter(true, args, command, bulk);
        return Result.PASS;
    }

    /** Follows a plain {@code cd}; anything else leaves the directory unknown. */
    private void changeDirectory(String name, List<String> args, boolean certain) {
        String argument = args.isEmpty() ? variables.get("HOME") : args.get(0);
        Path target = certain && name.equals("cd") && args.size() <= 1
                && !argument.startsWith("-") && !argument.contains("$") ? resolve(argument) : null;
        // A relative step from an unknown directory stays unknown
        dirKnown = target != null && (dirKnown || Path.of(argument).isAbsolute());
        if (target != null) dir = target;
    }

    /** {@code sed -i} and {@code perl -i}. */
    private Result inPlace(String name, List<String> args, boolean bulk) {
        boolean sed = name.equals("sed");
        boolean inPlace = false;
        boolean scriptGiven = false;
        boolean syntaxCheck = false;
        List<String> operands = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.startsWith("--")) {
                inPlace |= arg.startsWith("--in-place");
                // --expression and --file, possibly abbreviated, with the value attached or next
                if (sed && (arg.startsWith("--e") || arg.startsWith("--fi"))) {
                    scriptGiven = true;
                    if (arg.indexOf('=') < 0) i++;
                }
            } else if (arg.length() > 1 && arg.startsWith("-")) {
                for (int k = 1; k < arg.length(); k++) {
                    char flag = arg.charAt(k);
                    boolean script = flag == 'e' || flag == 'f' || (!sed && flag == 'E');
                    // The rest of the argument is the value of these options
                    boolean valued = script || (sed ? flag == 'l' : "MmI".indexOf(flag) >= 0);
                    syntaxCheck |= !sed && flag == 'c';
                    if (flag == 'i') {
                        inPlace = true; // the rest is the backup suffix
                        break;
                    }
                    if (valued) {
                        scriptGiven |= script;
                        if (k == arg.length() - 1) i++;
                        break;
                    }
                }
            } else {
                operands.add(arg);
            }
        }
        if (!inPlace) return Result.PASS;
        // perl -c edits nothing, but still runs BEGIN and CHECK blocks
        if (syntaxCheck) {
            boolean blocks = args.stream().anyMatch(arg -> arg.contains("BEGIN") || arg.contains("CHECK"));
            return blocks ? new Result(Verdict.ASK, source) : Result.PASS;
        }
        if (!scriptGiven && !operands.isEmpty()) operands.remove(0);
        Result result = Result.PASS;
        for (String file : operands) {
            boolean mass = bulk || masks.contains(file) || file.contains("{}") || file.equals("*");
            result = result.worst(write(location(file, dirKnown), mass, source));
        }
        return result;
    }

    /** The command strings, outside scripts and here-document of a nested shell. */
    private Result nestedShell(List<String> args, ShellParser.Command command, int depth, boolean bulk) {
        List<String> operands = new ArrayList<>();
        boolean commandString = false;
        boolean standardInput = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("--rcfile") || arg.equals("--init-file")) {
                i++;
            } else if (arg.matches("[-+][A-Za-z]+")) {
                commandString |= arg.startsWith("-") && arg.indexOf('c') > 0;
                standardInput |= arg.startsWith("-") && arg.indexOf('s') > 0;
                // A syntax check runs nothing
                if (arg.startsWith("-") && arg.indexOf('n') > 0) return Result.PASS;
                // -o and -O are followed by the name of an option
                if (arg.endsWith("o") || arg.endsWith("O")) {
                    i++;
                    if (arg.startsWith("-") && i < args.size() && args.get(i).equals("noexec")) return Result.PASS;
                }
            } else if (!arg.startsWith("-")) {
                operands.add(arg);
            }
        }

        Result result = command.heredoc == null ? Result.PASS : nested(command.heredoc, dirKnown, depth, bulk);
        for (String operand : operands) {
            String script = scriptOutsideProject(operand);
            // With -c an operand is shell source, whatever it looks like
            if (script == null && (commandString || operand.contains(" "))) script = operand;
            // The first operand names the script; one outside the project must be readable
            if (script == null && !standardInput && operand.equals(operands.get(0))
                    && (operand.contains("$") || location(operand, dirKnown) == Location.OUTSIDE)) {
                result = result.worst(new Result(Verdict.ASK, source));
            }
            if (script != null) result = result.worst(nested(script, dirKnown, depth, bulk));
        }
        // With -s, or without -c and a script operand, the commands come from standard input
        if (!commandString && (standardInput || operands.isEmpty()) && command.heredoc == null) {
            result = result.worst(redirectedScript(command, depth, bulk));
        }
        return result;
    }

    /** Commands a shell reads through {@code <} or a pipe. */
    private Result redirectedScript(ShellParser.Command command, int depth, boolean bulk) {
        if (command.input == null) {
            return command.piped ? new Result(Verdict.ASK, source) : Result.PASS;
        }
        String file = expand(command.input);
        Location location = location(file, dirKnown);
        if (location == Location.INSIDE) return Result.PASS; // a project script
        String script = location == Location.OUTSIDE ? scriptOutsideProject(file) : null;
        return script == null ? new Result(Verdict.ASK, source) : nested(script, dirKnown, depth, bulk);
    }

    private Result interpreter(boolean js, List<String> args, ShellParser.Command command, boolean bulk) {
        String code = null;
        String file = null;
        boolean stdin = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("-")) {
                stdin = true;
                break;
            }
            if (arg.equals("--")) {
                file = i + 1 < args.size() ? args.get(i + 1) : null;
                break;
            }
            if (!arg.startsWith("-")) {
                // The value of an option, as in "--env-file ./.env -e code", is not the script
                if (js && !arg.matches(".*\\.[cm]?[jt]s")
                        && (i > 0 && args.get(i - 1).startsWith("--") && !args.get(i - 1).contains("=")
                        || args.subList(i + 1, args.size()).stream()
                                .anyMatch(a -> a.matches("-e|-p|-pe|--eval(=.*)?|--print(=.*)?")))) {
                    continue;
                }
                file = arg;
                break;
            }
            if (arg.equals("--version") || arg.equals("--help")) return Result.PASS;
            if (js) {
                // -c and --check only check the syntax
                if (arg.matches("-h|-v|-c|--check")) return Result.PASS;
                if (arg.startsWith("--eval=") || arg.startsWith("--print=")) {
                    code = arg.substring(arg.indexOf('=') + 1);
                    break;
                }
                if (arg.matches("-e|-p|-pe|--eval|--print")) {
                    code = i + 1 < args.size() ? args.get(i + 1) : "";
                    break;
                }
                if (arg.matches("-r|-C|--require|--import|--loader|--experimental-loader|--conditions")) i++;
            } else if (arg.equals("--check-hash-based-pycs")) {
                i++;
            } else if (!arg.startsWith("--")) {
                // Single-letter options may be grouped, with the value of the last one attached
                for (int k = 1; k < arg.length(); k++) {
                    char flag = arg.charAt(k);
                    String attached = arg.substring(k + 1);
                    if (flag == 'c') {
                        code = !attached.isEmpty() ? attached : i + 1 < args.size() ? args.get(i + 1) : "";
                        break;
                    }
                    if ("mVh?".indexOf(flag) >= 0) return Result.PASS;
                    if (flag == 'W' || flag == 'X') {
                        if (attached.isEmpty()) i++;
                        break;
                    }
                }
                if (code != null) break;
            }
        }
        if (code == null && file == null) {
            if (command.heredoc != null) {
                code = command.heredoc;
            } else if (command.input != null) {
                file = expand(command.input);
            } else if (stdin || command.piped) {
                return new Result(Verdict.ASK, "(the script is read from standard input)");
            } else {
                return Result.PASS;
            }
        }
        if (file != null) {
            Path path = resolve(file);
            if (path == null || path.startsWith(root)) return Result.PASS;
            code = scriptOutsideProject(file);
            if (code == null) return new Result(Verdict.ASK, file);
        }
        Result result = js ? javaScript(code, bulk) : python(code, bulk);
        if (result.verdict() != Verdict.REJECT) return result;
        // A function body runs only if the function is called, which is not followed
        String outside = withoutFunctions(code, js);
        Result direct = js ? javaScript(outside, bulk) : python(outside, bulk);
        return direct.verdict() == Verdict.REJECT ? result : ask(result, code);
    }

    /** Returns the script without the bodies of the functions it defines. */
    private static String withoutFunctions(String code, boolean js) {
        if (!js) return PY_FUNCTION.matcher(code).replaceAll("");
        String bare = maskText(code, true);
        char[] kept = code.toCharArray();
        Matcher function = JS_FUNCTION.matcher(bare);
        while (function.find()) {
            int depth = 1;
            for (int i = function.end(); i < bare.length() && depth > 0; i++) {
                if (bare.charAt(i) == '{') depth++;
                if (bare.charAt(i) == '}') depth--;
                if (depth > 0) kept[i] = ' ';
            }
        }
        return new String(kept);
    }

    /** Returns the text of a script that is not part of the project, or {@code null}. */
    private String scriptOutsideProject(String file) {
        Path path = resolve(file);
        if (path == null || path.startsWith(root)) return null;
        if (heredocFiles.containsKey(path)) return heredocFiles.get(path);
        try {
            return Files.isRegularFile(path) && Files.size(path) <= MAX_SCRIPT_BYTES
                    ? Files.readString(path) : null;
        } catch (IOException e) {
            return null;
        }
    }

    // --- script level ------------------------------------------------------

    private Result python(String code, boolean bulk) {
        String bare = maskText(code, false);
        bulk |= SCRIPT_BULK.matcher(bare).find();
        boolean here = dirKnown && !bare.contains("chdir");
        Result result = Result.PASS;
        boolean writesElsewhere = false;
        Matcher open = PY_OPEN.matcher(bare);
        while (open.find()) {
            String receiver = open.group(1);
            if ("os".equals(receiver)) continue; // judged by PY_RISK
            boolean method = receiver != null && !PY_OPEN_MODULES.contains(receiver);
            List<String> positional = new ArrayList<>();
            Map<String, String> keywords = new HashMap<>();
            for (String argument : arguments(code, open.end())) {
                Matcher keyword = KEYWORD.matcher(argument);
                if (keyword.matches()) keywords.put(keyword.group(1), keyword.group(2));
                else positional.add(argument);
            }
            boolean unpacked = positional.stream().anyMatch(argument -> argument.startsWith("*"));
            String target = keywords.getOrDefault("file", positional.isEmpty() ? null : positional.get(0));
            String mode = keywords.get("mode");
            if (method) {
                target = receiver;
                Matcher path = PATH_CALL_BEFORE.matcher(code.substring(0, open.start() + 1));
                if (receiver.equals(")") && path.find()) target = path.group();
                // A literal that is no mode is a name, as in ZipFile.open("entry")
                if (mode == null && !positional.isEmpty()) {
                    String first = positional.get(0);
                    if (!STRING_LITERAL.matcher(first).matches() || PY_MODE.matcher(first).matches()) mode = first;
                }
            } else if (mode == null && positional.size() > 1) {
                mode = positional.get(1);
            }
            if (mode == null && !unpacked) continue; // opened for reading
            String value = mode == null ? null : literalValue(mode, code, 0);
            if (value != null && !value.matches(".*[wax+].*")) continue;
            Location location = target == null || unpacked ? Location.UNKNOWN : locate(target, code, here);
            writesElsewhere |= location == Location.OUTSIDE;
            if (value == null && location != Location.OUTSIDE) location = Location.UNKNOWN;
            result = result.worst(write(location, bulk, code));
        }
        Matcher pathWrite = PY_PATH_WRITE.matcher(bare);
        while (pathWrite.find()) {
            Location location = pathWrite.group(1) == null ? Location.UNKNOWN
                    : locate(code.substring(pathWrite.start(1), pathWrite.end(1)), code, here);
            result = result.worst(write(location, bulk, code));
        }
        if (PY_OTHER_WRITE.matcher(bare).find()) result = result.worst(write(Location.UNKNOWN, bulk, code));
        if (result.verdict() != Verdict.PASS) return result;

        // open(...).write() to a target outside the project is not a reason to ask
        String rest = writesElsewhere ? bare.replaceAll("\\.write(lines)?\\s*\\(", "(") : bare;
        if (PY_RISK.matcher(rest).find()) return new Result(Verdict.ASK, code);
        Matcher imports = PY_IMPORT.matcher(bare);
        while (imports.find()) {
            String names = imports.group(1) != null ? imports.group(1) : imports.group(2);
            for (String name : names.split(",")) {
                String module = name.trim().split("\\s+")[0];
                String top = module.split("\\.", 2)[0];
                if (!PY_SAFE_MODULES.contains(module)
                        && !(PY_SAFE_MODULES.contains(top) && !top.equals("urllib"))) {
                    return new Result(Verdict.ASK, code);
                }
            }
        }
        return Result.PASS;
    }

    private Result javaScript(String code, boolean bulk) {
        String bare = maskText(code, true);
        boolean mass = bulk || SCRIPT_BULK.matcher(bare).find();
        boolean here = dirKnown && !bare.contains("chdir");
        Result result = Result.PASS;
        Matcher write = JS_WRITE.matcher(bare);
        while (write.find()) {
            Matcher call = JS_WRITE_CALL.matcher(bare);
            if (call.find(write.end())) {
                String target = code.substring(call.start(1), call.end(1));
                // 1 and 2 are the standard output and error descriptors
                if (!target.equals("1") && !target.equals("2")) {
                    result = result.worst(write(locate(target, code, here), mass, code));
                }
            } else if (!JS_BINDING.matcher(bare).find(write.end())) {
                result = result.worst(write(Location.UNKNOWN, mass, code)); // aliased
            }
        }
        Matcher open = JS_OPEN.matcher(bare);
        while (code.contains("fs") && open.find()) {
            List<String> arguments = arguments(code, open.end());
            if (arguments.size() < 2) continue; // opened for reading
            String flags = arguments.get(1);
            if (flags.contains("=>") || flags.startsWith("function")) continue; // only a callback
            String value = literalValue(flags, code, 0);
            if (value != null && !value.matches(".*[wa+].*")) continue;
            Location location = locate(arguments.get(0), code, here);
            if (value == null && location != Location.OUTSIDE) location = Location.UNKNOWN;
            result = result.worst(write(location, mass, code));
        }
        if (result.verdict() != Verdict.PASS) return result;
        if (JS_RISK.matcher(bare).find()) return new Result(Verdict.ASK, code);
        Matcher imports = JS_IMPORT.matcher(code);
        while (imports.find()) {
            if (bare.charAt(imports.start()) != code.charAt(imports.start())) continue; // quoted or commented
            if (!JS_SAFE_MODULES.contains(imports.group(1).replaceFirst("^node:", ""))) {
                return new Result(Verdict.ASK, code);
            }
        }
        return Result.PASS;
    }

    /** Where the file named by a script expression is. */
    private Location locate(String expression, String code, boolean here) {
        String value = literalValue(expression, code, 0);
        return value == null ? Location.UNKNOWN : location(value, here);
    }

    /**
     * Blanks the contents of string literals and comments, keeping positions, so
     * that names mentioned there are not taken for calls. Interpolated
     * expressions of f-strings and template literals are code and are kept.
     *
     * @param code script text
     * @param js   {@code true} for JavaScript, {@code false} for Python
     */
    private static String maskText(String code, boolean js) {
        char[] bare = code.toCharArray();
        int length = bare.length;
        char previous = '('; // last significant character, to tell a regex from a division
        for (int i = 0; i < length; i++) {
            char c = code.charAt(i);
            int end;
            if (js ? code.startsWith("//", i) : c == '#') {
                end = code.indexOf('\n', i);
                end = end < 0 ? length : end;
                Arrays.fill(bare, i, end, ' ');
            } else if (js && code.startsWith("/*", i)) {
                end = code.indexOf("*/", i + 2);
                end = end < 0 ? length : end + 2;
                Arrays.fill(bare, i, end, ' ');
            } else if (c == '\'' || c == '"' || (js && c == '`')
                    || (js && c == '/' && ("(,=:[!&|?{};>+-*%<~^".indexOf(previous) >= 0
                    || AFTER_KEYWORD.matcher(code.substring(Math.max(0, i - 12), i)).find()))) {
                String quote = !js && code.startsWith(String.valueOf(c).repeat(3), i)
                        ? String.valueOf(c).repeat(3) : String.valueOf(c);
                boolean interpolated = c == '`'
                        || (!js && i > 0 && code.substring(Math.max(0, i - 2), i).toLowerCase().contains("f"));
                int field = 0;
                for (end = i + quote.length(); end < length && !code.startsWith(quote, end); end++) {
                    char inner = code.charAt(end);
                    if (interpolated && inner == '{' && (c != '`' || field > 0 || code.charAt(end - 1) == '$')) {
                        field++;
                    } else if (field > 0 && inner == '}') {
                        field--;
                    } else if (field == 0) {
                        bare[end] = ' ';
                        if (inner == '\\' && end + 1 < length) bare[++end] = ' ';
                    }
                }
                end = Math.min(length, end + quote.length());
                previous = c;
            } else {
                if (!Character.isWhitespace(c)) previous = c;
                continue;
            }
            i = end - 1;
        }
        return new String(bare);
    }

    /**
     * Splits the arguments of a call at top-level commas, skipping brackets and
     * string literals.
     *
     * @param code  script text
     * @param start index just after the opening parenthesis of the call
     */
    private static List<String> arguments(String code, int start) {
        List<String> arguments = new ArrayList<>();
        int depth = 0;
        int from = start;
        char quote = 0;
        int i = start;
        for (; i < code.length(); i++) {
            char c = code.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"' || c == '`') {
                quote = c;
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                if (depth-- == 0) break;
            } else if (c == ',' && depth == 0) {
                arguments.add(code.substring(from, i).trim());
                from = i + 1;
            }
        }
        String last = code.substring(Math.min(from, code.length()), Math.min(i, code.length())).trim();
        if (!last.isEmpty()) arguments.add(last);
        return arguments;
    }

    /**
     * Evaluates string literals, f-strings, variables assigned from them and
     * {@code Path(...)} and their concatenation; returns {@code null} for anything else.
     */
    private static String literalValue(String expression, String code, int depth) {
        if (depth > MAX_DEPTH) return null;
        StringBuilder value = new StringBuilder();
        String whole = expression.trim();
        // A single literal may itself contain "+", as the mode 'r+' does
        String[] parts = STRING_LITERAL.matcher(whole).matches() ? new String[] {whole} : whole.split("\\+");
        for (String part : parts) {
            String term = part.trim();
            Matcher literal = STRING_LITERAL.matcher(term);
            Matcher path = PATH_CALL.matcher(term);
            if (path.matches()) {
                String inner = literalValue(path.group(1), code, depth + 1);
                if (inner == null) return null;
                value.append(inner);
            } else if (literal.matches()) {
                String text = literal.group(3);
                if (literal.group(1).contains("f")) {
                    // A field other than a plain name cannot be evaluated
                    if (F_STRING_FIELD.matcher(text).replaceAll("").contains("{")) return null;
                    Matcher field = F_STRING_FIELD.matcher(text);
                    StringBuilder formatted = new StringBuilder();
                    while (field.find()) {
                        String inner = literalValue(field.group(1), code, depth + 1);
                        if (inner == null) return null;
                        field.appendReplacement(formatted, Matcher.quoteReplacement(inner));
                    }
                    field.appendTail(formatted);
                    text = formatted.toString();
                }
                value.append(text);
            } else if (term.matches("[A-Za-z_]\\w*")) {
                String assigned = onlyAssignment(term, code);
                String inner = assigned == null ? null : literalValue(assigned, code, depth + 1);
                if (inner == null) return null;
                value.append(inner);
            } else {
                return null;
            }
        }
        return value.toString();
    }

    /**
     * Returns the expression assigned to a script variable, or {@code null} if
     * the variable is bound more than once or in another way, because its value
     * at the write is then unknown.
     */
    private static String onlyAssignment(String name, String code) {
        String word = "(?<![\\w.])" + name + "(?!\\w)";
        String rebinding = "\\bfor\\b[^\\n:;]*?" + word + "[^\\n:;]*?\\b(?:in|of)\\b"
                + "|\\bas[ \\t]+" + word
                + "|" + word + "[ \\t]*(?:\\*\\*|//|>>|<<|[-+*/%|&^@:])="
                + "|(?m:^|;)[ \\t]*[\\[(]?(?:[\\w.]+[ \\t]*,[ \\t]*)*" + name + "[ \\t]*,[\\w., \\t\\])]*=(?!=)"
                + "|\\b(?:def|function|lambda)\\b[^\\n):{]*" + word
                + "|" + word + "\\s*=>|\\([^()]*" + word + "[^()]*\\)\\s*=>";
        if (Pattern.compile(rebinding).matcher(code).find()) return null;
        if (Pattern.compile(word + "[ \\t]*=(?![=>])").matcher(code).results().count() != 1) return null;
        Matcher assigned = Pattern.compile(
                "(?m)(?:^|;)[ \\t]*(?:(?:const|let|var)[ \\t]+)?" + name + "[ \\t]*=[ \\t]*([^=;\\n]+)")
                .matcher(code);
        return assigned.find() ? assigned.group(1) : null;
    }

    // --- helpers -----------------------------------------------------------

    private Location location(String file, boolean directoryKnown) {
        if (file.isEmpty() || file.startsWith("/dev/")) return Location.OUTSIDE;
        try {
            int variable = file.indexOf('$');
            if (variable >= 0) {
                // The fixed leading directories may still settle it
                Path fixed = Path.of(file.substring(0, file.lastIndexOf('/', variable) + 1));
                if (!fixed.isAbsolute()) return Location.UNKNOWN;
                Path start = fixed.normalize();
                if (start.startsWith(root)) return Location.INSIDE;
                return root.startsWith(start) ? Location.UNKNOWN : Location.OUTSIDE;
            }
            Path path = Path.of(file);
            if (!path.isAbsolute() && !directoryKnown) return Location.UNKNOWN;
            return dir.resolve(path).normalize().startsWith(root) ? Location.INSIDE : Location.OUTSIDE;
        } catch (InvalidPathException e) {
            return Location.UNKNOWN;
        }
    }

    /** The verdict for writing a file; {@code shown} is what the user is asked about. */
    private Result write(Location location, boolean bulk, String shown) {
        if (location == Location.OUTSIDE) return Result.PASS;
        if (bulk) return strict ? Result.REJECT : Result.PASS;
        return location == Location.INSIDE ? Result.REJECT : new Result(Verdict.ASK, shown);
    }

    /** Logs and build output are written by redirection all the time and are not reviewed. */
    private Result redirected(String target, boolean bulk) {
        if (target.endsWith(".log")) return Result.PASS;
        Location location = location(target, dirKnown);
        if (location == Location.INSIDE) {
            for (Path part : root.relativize(dir.resolve(target).normalize())) {
                if (part.toString().equals("build") || part.toString().equals("target")) return Result.PASS;
            }
        }
        return write(location, bulk || masks.contains(target), source);
    }

    private String expand(String word) {
        String text = word.equals("~") || word.startsWith("~/")
                ? variables.get("HOME") + word.substring(1) : word;
        String expanded = VARIABLE.matcher(text).replaceAll(match -> {
            String name = match.group(1) != null ? match.group(1) : match.group(2);
            String value = name.equals("PWD") ? (dirKnown ? dir.toString() : null) : variables.get(name);
            return Matcher.quoteReplacement(value != null ? value : match.group());
        });
        return expanded.replace(ShellParser.LITERAL_DOLLAR, '$');
    }

    private Path resolve(String file) {
        try {
            return dir.resolve(file).normalize();
        } catch (InvalidPathException e) {
            return null;
        }
    }
}

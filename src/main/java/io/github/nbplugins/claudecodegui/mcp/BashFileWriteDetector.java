package io.github.nbplugins.claudecodegui.mcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Heuristically decides whether a Bash command edits project files, so that
 * Claude can be told to use Edit/Write and the IDE can show a diff.
 *
 * <p>This corrects a habit of the model; it is not a security barrier. Writes
 * made by project scripts, modules and other programs are not detected.
 */
public final class BashFileWriteDetector {

    /** What to do with a command, ordered from least to most restrictive. */
    public enum Verdict {
        /** Leave the command to Claude Code's normal permission flow. */
        PASS,
        /** The command runs a script the detector cannot judge: ask the user. */
        ASK,
        /** The command edits a project file. */
        REJECT
    }

    /**
     * Classification of a command.
     *
     * @param verdict what to do
     * @param script  text of the unrecognised script for {@link Verdict#ASK}, otherwise {@code null}
     */
    public record Result(Verdict verdict, String script) {
        private static final Result PASS = new Result(Verdict.PASS, null);
        private static final Result REJECT = new Result(Verdict.REJECT, null);

        private Result worst(Result other) {
            return other.verdict.compareTo(verdict) > 0 ? other : this;
        }
    }

    /** Nesting limit for {@code bash -c}, command substitutions and shell scripts. */
    private static final int MAX_DEPTH = 4;
    private static final long MAX_SCRIPT_BYTES = 200_000;

    private static final Set<String> SHELLS = Set.of("bash", "sh", "zsh", "dash");
    private static final Pattern PYTHON = Pattern.compile("python(\\d(\\.\\d+)?)?");
    private static final Set<String> PREFIXES = Set.of(
            "sudo", "env", "nohup", "nice", "time", "timeout", "command", "exec", "stdbuf", "setsid",
            "do", "then", "else", "elif", "if", "!", "{", "}");
    /** Options of wrapper commands whose value is a separate word. */
    private static final Map<String, Set<String>> WRAPPER_VALUES = Map.of(
            "env", Set.of("-u", "--unset", "-C", "--chdir", "-S", "--split-string"),
            "sudo", Set.of("-u", "--user", "-g", "--group", "-C", "-D", "--chdir", "-h", "-p", "-r", "-t", "-U"),
            "nice", Set.of("-n", "--adjustment"),
            "timeout", Set.of("-s", "--signal", "-k", "--kill-after"),
            "stdbuf", Set.of("-i", "-o", "-e", "--input", "--output", "--error"),
            "time", Set.of("-o", "--output", "-f", "--format"),
            "exec", Set.of("-a"));
    private static final Set<String> TEST_KEYWORDS = Set.of("if", "elif", "then", "else", "do", "!", "{", "time");
    private static final Set<String> DECLARATIONS = Set.of("export", "declare", "typeset", "local", "readonly");
    /** Commands after which {@code && cd} is taken to happen. */
    private static final Set<String> SETUP_COMMANDS = Set.of("cd", "pushd", "mkdir", "rm", "export", "set");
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
    /** {@code path.write_text(...)}; group 1 is the literal of {@code Path('literal')}, if any. */
    private static final Pattern PY_PATH_WRITE = Pattern.compile(
            "(?:\\bPath\\(\\s*(['\"][^'\"]*['\"])\\s*\\))?\\s*\\.\\s*(?:write_text|write_bytes)\\s*\\(");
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
    private final Map<Path, String> heredocFiles = new HashMap<>();
    private Path dir;
    /** Previous directory, for {@code cd -}; {@code null} until the first {@code cd}. */
    private Path oldDir;
    /** Directories saved by {@code pushd}. */
    private Deque<Path> dirStack = new ArrayDeque<>();
    /** Directories the shell may be in instead of {@link #dir}, after a conditional {@code cd}. */
    private Set<Path> otherDirs = new HashSet<>();
    /** Whether the current command may be skipped by the shell. */
    private boolean conditional;
    /** Arguments of the current simple command that the shell expands as file masks. */
    private Set<String> masks = Set.of();

    private BashFileWriteDetector(Path dir, Path root, boolean strict) {
        this.dir = dir;
        this.root = root;
        this.strict = strict;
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
            return new BashFileWriteDetector(dir, root, strict).shell(command, 0, false);
        } catch (InvalidPathException e) {
            return Result.PASS;
        }
    }

    // --- shell level -------------------------------------------------------

    private Result shell(String source, int depth, boolean bulk) {
        if (depth > MAX_DEPTH) return Result.PASS;
        Result result = Result.PASS;
        int loops = 0;
        int branches = 0;
        boolean chainMayStop = false;
        ShellParser parser = new ShellParser(source);
        Deque<Scope> subshells = new ArrayDeque<>();
        for (ShellParser.Command command : parser.parse()) {
            if (command.subshell > 0) {
                subshells.push(scope());
                continue;
            }
            if (command.subshell < 0) {
                restore(subshells.pop());
                continue;
            }
            for (String substitution : command.substitutions) {
                result = result.worst(subshell(substitution, depth, bulk || loops > 0));
            }
            List<String> words = command.words;
            if (command.joinedBy == null && !command.piped) chainMayStop = false;
            chainMayStop |= "||".equals(command.joinedBy);
            boolean skippable = chainMayStop && command.joinedBy != null;
            String keyword = words.isEmpty() ? "" : words.get(0);
            if (keyword.equals("if") || keyword.equals("case")) branches++;
            if (keyword.equals("fi") || keyword.equals("esac")) branches = Math.max(0, branches - 1);
            conditional = skippable || branches > 0 || loops > 0;
            chainMayStop |= !SETUP_COMMANDS.contains(keyword);
            String first = words.isEmpty() ? "" : words.get(0);
            if (first.equals("for") || first.equals("while") || first.equals("until")) {
                loops++;
                continue;
            }
            if (first.equals("done")) {
                loops = Math.max(0, loops - 1);
                continue;
            }
            Scope parent = command.inPipeline ? scope() : null;
            result = result.worst(simple(command, depth, bulk || loops > 0));
            if (parent != null) restore(parent);
        }
        return result;
    }

    /** What a child shell may change without affecting its parent. */
    private record Scope(Path dir, Set<Path> otherDirs, Path oldDir, Deque<Path> dirStack, Map<String, String> variables) {}

    private Scope scope() {
        return new Scope(dir, new HashSet<>(otherDirs), oldDir, new ArrayDeque<>(dirStack), new HashMap<>(variables));
    }

    private void restore(Scope scope) {
        dir = scope.dir();
        otherDirs = scope.otherDirs();
        oldDir = scope.oldDir();
        dirStack = scope.dirStack();
        variables.clear();
        variables.putAll(scope.variables());
    }

    private Result subshell(String source, int depth, boolean bulk) {
        Scope parent = scope();
        Result result = shell(source, depth + 1, bulk);
        restore(parent);
        return result;
    }

    private Result simple(ShellParser.Command command, int depth, boolean bulk) {
        // Inside [[ ]] the characters < and > compare strings
        String test = command.words.stream().filter(word -> !TEST_KEYWORDS.contains(word)).findFirst().orElse("");
        if (test.equals("[[")) return Result.PASS;

        List<String> words = new ArrayList<>();
        for (String word : command.words) words.add(expand(word));
        Path wrapperDir = null;
        Map<String, String> prefixed = new LinkedHashMap<>();
        while (!words.isEmpty()) {
            Matcher assignment = ASSIGNMENT.matcher(words.get(0));
            if (assignment.matches()) {
                prefixed.put(assignment.group(1), assignment.group(2));
                words.remove(0);
            } else if (PREFIXES.contains(baseName(words.get(0)))) {
                String wrapper = baseName(words.remove(0));
                Set<String> valued = WRAPPER_VALUES.getOrDefault(wrapper, Set.of());
                while (!words.isEmpty() && words.get(0).startsWith("-")) {
                    String option = words.remove(0);
                    // "command -v name" only looks the name up
                    if (wrapper.equals("command") && option.matches("-[vV]")) words.clear();
                    String value = valued.contains(option) && !words.isEmpty() ? words.remove(0) : null;
                    if (option.startsWith("--") && option.contains("=")) {
                        value = option.substring(option.indexOf('=') + 1);
                        option = option.substring(0, option.indexOf('='));
                    }
                    if (value == null) continue;
                    if (wrapper.equals("env") && (option.equals("-S") || option.equals("--split-string"))) {
                        // The split words precede the remaining arguments
                        words.addAll(0, split(value));
                        continue;
                    }
                    if (option.equals("--chdir") || (wrapper.equals("env") && option.equals("-C"))
                            || (wrapper.equals("sudo") && option.equals("-D"))) {
                        wrapperDir = resolve(value);
                    }
                }
                // The duration comes before the command
                if (wrapper.equals("timeout") && !words.isEmpty()) words.remove(0);
            } else {
                break;
            }
        }

        if (command.heredoc != null && command.heredocExpands) command.heredoc = expand(command.heredoc);

        Set<String> expanded = new HashSet<>();
        for (String word : command.expandable) {
            String value = expand(word);
            if (GLOB.matcher(value).find()) expanded.add(value);
        }
        masks = expanded;

        Result result = Result.PASS;
        for (ShellParser.Redirect redirect : command.outputs) {
            String target = expand(redirect.target());
            if (target.startsWith("$")) {
                // An unknown file written over and over is a bulk edit
                if (bulk) result = result.worst(edit(true));
            } else if (isEditedByRedirect(target)) {
                result = result.worst(edit(bulk || masks.contains(target)));
            }
            if (command.heredoc != null && !target.startsWith("$")) {
                Path file = resolve(target);
                if (file != null) heredocFiles.put(file, command.heredoc);
            }
        }
        if (words.isEmpty()) {
            prefixed.forEach(this::assign); // assignments without a command persist
            return result;
        }
        // Assignments before a command, and its directory, apply to that command only
        Map<String, String> before = new HashMap<>(variables);
        variables.putAll(prefixed);
        Scope parent = wrapperDir == null ? null : scope();
        if (wrapperDir != null) dir = wrapperDir;
        result = result.worst(program(words, command, depth, bulk));
        if (parent != null) restore(parent);
        prefixed.keySet().forEach(name -> {
            if (before.containsKey(name)) variables.put(name, before.get(name));
            else variables.remove(name);
        });
        return result;
    }

    private static String baseName(String word) {
        return word.substring(word.lastIndexOf('/') + 1);
    }

    private Result program(List<String> words, ShellParser.Command command, int depth, boolean bulk) {
        String name = baseName(words.get(0));
        List<String> args = words.subList(1, words.size());

        if (DECLARATIONS.contains(name)) {
            for (String arg : args) {
                Matcher assignment = ASSIGNMENT.matcher(arg);
                if (assignment.matches()) assign(assignment.group(1), assignment.group(2));
            }
            return Result.PASS;
        }
        if (name.equals("unset") || name.equals("read")) {
            args.forEach(variables::remove); // the value is no longer known
            return Result.PASS;
        }
        if (name.equals("cd") || name.equals("pushd") || name.equals("popd")) {
            changeDirectory(name, args);
            return Result.PASS;
        }
        if (name.equals("xargs")) {
            int i = 0;
            while (i < args.size() && args.get(i).startsWith("-")) {
                i += takesNextWord(args.get(i)) ? 2 : 1;
            }
            if (i >= args.size()) return Result.PASS;
            List<String> rest = new ArrayList<>(args.subList(i, args.size()));
            rest.add("*");
            return program(rest, command, depth, true);
        }
        if (name.equals("find")) {
            Result result = Result.PASS;
            for (int i = 0; i < args.size(); i++) {
                if (!args.get(i).startsWith("-exec") && !args.get(i).startsWith("-ok")) continue;
                int end = i + 1;
                while (end < args.size() && !args.get(end).equals(";") && !args.get(end).equals("+")) end++;
                if (end > i + 1) {
                    result = result.worst(program(args.subList(i + 1, end), command, depth, true));
                }
                i = end;
            }
            return result;
        }
        if (name.equals("sed") || name.equals("perl")) return inPlace(name, args, bulk);
        if (name.equals("tee")) {
            Result result = Result.PASS;
            for (String arg : args) {
                if (arg.startsWith("-")) continue;
                if (arg.startsWith("$")) {
                    if (bulk) result = result.worst(edit(true));
                } else if (isEditedByRedirect(arg)) {
                    result = result.worst(edit(bulk || masks.contains(arg)));
                }
            }
            return result;
        }
        if (SHELLS.contains(name)) return nestedShell(args, command, depth, bulk);
        if (PYTHON.matcher(name).matches()) return interpreter(false, args, command, bulk);
        if (name.equals("node") || name.equals("nodejs")) return interpreter(true, args, command, bulk);
        return Result.PASS;
    }

    /** Whether an {@code xargs} option is followed by its value. */
    private static boolean takesNextWord(String option) {
        if (option.startsWith("--")) {
            return option.matches("--(max-args|max-procs|max-chars|delimiter|arg-file|process-slot-var)");
        }
        for (int k = 1; k < option.length(); k++) {
            if ("IaEnPLsd".indexOf(option.charAt(k)) >= 0) return k == option.length() - 1;
        }
        return false;
    }

    /**
     * Records an assignment. One that may be skipped does not replace a value
     * pointing into the project with one pointing outside it.
     */
    private void assign(String name, String value) {
        String old = variables.get(name);
        if (conditional && old != null && isProjectFile(old) && !isProjectFile(value)) return;
        variables.put(name, value);
    }

    /** Splits a string into words as {@code env -S} does. */
    private static List<String> split(String value) {
        return new ShellParser(value).parse().stream()
                .flatMap(command -> command.words.stream())
                .map(word -> word.replace(ShellParser.LITERAL_DOLLAR, '$'))
                .toList();
    }

    private void changeDirectory(String name, List<String> args) {
        int i = 0;
        while (i < args.size() && args.get(i).matches("-[LPen@]+|--")) i++;
        String argument = i < args.size() ? args.get(i) : null;
        Path target;
        if (name.equals("popd")) {
            target = dirStack.poll();
        } else if (argument == null) {
            // A bare pushd swaps the two top directories
            target = name.equals("cd") ? resolve(variables.get("HOME")) : dirStack.poll();
        } else if (argument.equals("-")) {
            target = oldDir;
        } else {
            target = resolve(argument);
        }
        if (target == null) return;
        if (name.equals("pushd")) dirStack.push(dir);
        if (conditional) {
            otherDirs.add(dir);
        } else if (argument != null && Path.of(argument).isAbsolute()) {
            otherDirs.clear();
        }
        oldDir = dir;
        dir = target;
    }

    /** {@code sed -i} and {@code perl -i}. */
    private Result inPlace(String name, List<String> args, boolean bulk) {
        boolean sed = name.equals("sed");
        boolean inPlace = false;
        boolean scriptGiven = false;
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
        if (!scriptGiven && !operands.isEmpty()) operands.remove(0);
        Result result = Result.PASS;
        for (String file : operands) {
            if (isProjectFile(file)) {
                result = result.worst(edit(bulk || masks.contains(file) || file.contains("{}")));
            }
        }
        return result;
    }

    private Result nestedShell(List<String> args, ShellParser.Command command, int depth, boolean bulk) {
        boolean commandString = false;
        boolean noExecute = false;
        boolean standardInput = false;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("--rcfile") || arg.equals("--init-file")) {
                i++;
            } else if (arg.matches("[-+][A-Za-z]+")) {
                commandString |= arg.startsWith("-") && arg.indexOf('c') > 0;
                standardInput |= arg.startsWith("-") && arg.indexOf('s') > 0;
                if (arg.indexOf('n') > 0) noExecute = arg.startsWith("-");
                // -o and -O take the name of an option
                if (arg.endsWith("o") || arg.endsWith("O")) {
                    i++;
                    if (arg.endsWith("o") && i < args.size() && args.get(i).equals("noexec")) {
                        noExecute = arg.startsWith("-");
                    }
                }
            } else if (!arg.startsWith("-")) {
                if (noExecute) return Result.PASS; // only a syntax check
                if (commandString) return subshell(arg, depth, bulk);
                if (standardInput) break; // the operands are positional parameters
                String script = scriptOutsideProject(arg);
                return script == null ? Result.PASS : subshell(script, depth, bulk);
            }
        }
        return command.heredoc == null || noExecute ? Result.PASS : subshell(command.heredoc, depth, bulk);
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
        return js ? javaScript(code, bulk) : python(code, bulk);
    }

    /** Returns the text of a script that is not part of the project, or {@code null}. */
    private String scriptOutsideProject(String file) {
        Path path = resolve(file);
        if (path == null || path.startsWith(root)) return null;
        String created = heredocFiles.get(path);
        if (created != null) return created;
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
        boolean writesElsewhere = false;
        boolean unknownOpen = false;
        Matcher open = PY_OPEN.matcher(bare);
        while (open.find()) {
            String receiver = open.group(1);
            if ("os".equals(receiver)) continue; // judged by PY_RISK
            boolean method = receiver != null && !PY_OPEN_MODULES.contains(receiver);
            List<String> arguments = arguments(code, open.end());
            List<String> positional = new ArrayList<>();
            Map<String, String> keywords = new HashMap<>();
            for (String argument : arguments) {
                Matcher keyword = KEYWORD.matcher(argument);
                if (keyword.matches()) keywords.put(keyword.group(1), keyword.group(2));
                else positional.add(argument);
            }
            boolean unpacked = positional.stream().anyMatch(argument -> argument.startsWith("*"));
            String target = method ? null
                    : keywords.getOrDefault("file", positional.isEmpty() ? null : positional.get(0));
            String mode = keywords.get("mode");
            if (mode == null && method && !positional.isEmpty()) {
                // A literal that is no mode is a name, as in ZipFile.open("entry")
                String first = positional.get(0);
                boolean name = STRING_LITERAL.matcher(first).matches() && !PY_MODE.matcher(first).matches();
                if (!name) mode = first;
            } else if (mode == null && !method && positional.size() > 1) {
                mode = positional.get(1);
            }
            if (mode == null && !unpacked) continue; // opened for reading
            String value = mode == null ? null : literalValue(mode, code, 0);
            if (value != null && !value.matches(".*[wax+].*")) continue;
            if (target != null && !unpacked && !isProjectExpression(target, code)) {
                writesElsewhere = true;
            } else if (value == null) {
                unknownOpen = true;
            } else {
                return edit(bulk);
            }
        }
        Matcher pathWrite = PY_PATH_WRITE.matcher(bare);
        while (pathWrite.find()) {
            if (pathWrite.group(1) == null
                    || isProjectExpression(code.substring(pathWrite.start(1), pathWrite.end(1)), code)) {
                return edit(bulk);
            }
        }
        if (PY_OTHER_WRITE.matcher(bare).find()) return edit(bulk);

        // open(...).write() to a target outside the project is not a reason to ask
        String rest = writesElsewhere ? bare.replaceAll("\\.write(lines)?\\s*\\(", "(") : bare;
        if (unknownOpen || PY_RISK.matcher(rest).find()) return new Result(Verdict.ASK, code);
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
        if (writesProjectFile(code, bare)) return edit(bulk || SCRIPT_BULK.matcher(bare).find());
        boolean unknownOpen = false;
        Matcher open = JS_OPEN.matcher(bare);
        while (code.contains("fs") && open.find()) {
            List<String> arguments = arguments(code, open.end());
            if (arguments.size() < 2) continue; // opened for reading
            String flags = arguments.get(1);
            if (flags.contains("=>") || flags.startsWith("function")) continue; // only a callback
            String value = literalValue(flags, code, 0);
            if (value != null && !value.matches(".*[wa+].*")) continue;
            if (!isProjectExpression(arguments.get(0), code)) continue;
            if (value == null) unknownOpen = true;
            else return edit(bulk || SCRIPT_BULK.matcher(bare).find());
        }
        if (unknownOpen || JS_RISK.matcher(bare).find()) return new Result(Verdict.ASK, code);
        Matcher imports = JS_IMPORT.matcher(code);
        while (imports.find()) {
            if (bare.charAt(imports.start()) != code.charAt(imports.start())) continue; // quoted or commented
            if (!JS_SAFE_MODULES.contains(imports.group(1).replaceFirst("^node:", ""))) {
                return new Result(Verdict.ASK, code);
            }
        }
        return Result.PASS;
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
                    || (js && c == '/' && "(,=:[!&|?{};".indexOf(previous) >= 0)) {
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

    /** Whether Node code writes a file that is not known to be outside the project. */
    private boolean writesProjectFile(String code, String bare) {
        Matcher write = JS_WRITE.matcher(bare);
        while (write.find()) {
            Matcher call = JS_WRITE_CALL.matcher(bare);
            if (call.find(write.end())) {
                String target = code.substring(call.start(1), call.end(1));
                // 1 and 2 are the standard output and error descriptors
                if (!target.equals("1") && !target.equals("2") && isProjectExpression(target, code)) return true;
            } else if (!JS_BINDING.matcher(bare).find(write.end())) {
                return true; // aliased, so the target cannot be seen
            }
        }
        return false;
    }

    /** Whether a script expression may name a project file; only known values can rule it out. */
    private boolean isProjectExpression(String expression, String code) {
        String value = literalValue(expression, code, 0);
        return value == null || isProjectFile(value);
    }

    /**
     * Evaluates string literals, f-strings, variables assigned from them and
     * their concatenation; returns {@code null} for anything else.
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
            if (literal.matches()) {
                String text = literal.group(3);
                if (literal.group(1).contains("f")) {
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

    private Result edit(boolean bulk) {
        return bulk && !strict ? Result.PASS : Result.REJECT;
    }

    private String expand(String word) {
        String text = word.equals("~") || word.startsWith("~/")
                ? variables.get("HOME") + word.substring(1) : word;
        String expanded = VARIABLE.matcher(text).replaceAll(match -> {
            String name = match.group(1) != null ? match.group(1) : match.group(2);
            String value = name.equals("PWD") ? dir.toString()
                    : name.equals("OLDPWD") ? (oldDir == null ? null : oldDir.toString())
                    : variables.get(name);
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

    /** Logs and build output are written by redirection all the time and are not reviewed. */
    private boolean isEditedByRedirect(String file) {
        Path path = projectPath(file);
        if (path == null || file.endsWith(".log")) return false;
        for (Path part : root.relativize(path)) {
            if (part.toString().equals("build") || part.toString().equals("target")) return false;
        }
        return true;
    }

    private boolean isProjectFile(String file) {
        return projectPath(file) != null;
    }

    /** Returns where in the project {@code file} may be, or {@code null} if it is outside it. */
    private Path projectPath(String file) {
        if (file.isEmpty() || file.startsWith("/dev/")) return null;
        Path path = resolve(file);
        if (path == null) return null;
        if (path.startsWith(root)) return path;
        for (Path other : otherDirs) {
            Path alternative = other.resolve(file).normalize();
            if (alternative.startsWith(root)) return alternative;
        }
        return null;
    }
}

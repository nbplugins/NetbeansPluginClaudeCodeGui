package io.github.nbplugins.claudecodegui.mcp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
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
 * <p>This class reads the command line; {@link ScriptAnalyzer} judges the
 * Python and Node code in it.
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
        static final Result PASS = new Result(Verdict.PASS, null);
        static final Result REJECT = new Result(Verdict.REJECT, null);

        Result worst(Result other) {
            return other.verdict.compareTo(verdict) > 0 ? other : this;
        }
    }

    /** Where a written file is, as far as the detector can tell. */
    enum Location { OUTSIDE, INSIDE, UNKNOWN }

    /** Nesting limit for nested shells. */
    private static final int MAX_DEPTH = 4;
    private static final long MAX_SCRIPT_BYTES = 200_000;
    /** What a variable set from {@code mktemp} stands for: some file or directory under /tmp. */
    private static final String TEMPORARY = "/tmp/mktemp";

    private static final Set<String> SHELLS = Set.of("bash", "sh", "zsh", "dash");
    private static final Pattern PYTHON = Pattern.compile("python(\\d(\\.\\d+)?)?");
    private static final Set<String> AWKS = Set.of("awk", "gawk");
    private static final Set<String> WRAPPERS = Set.of(
            "sudo", "env", "nohup", "nice", "time", "timeout", "command", "exec", "stdbuf", "setsid");
    private static final Set<String> KEYWORDS = Set.of("do", "then", "else", "elif", "if", "!", "{", "}");
    /** Words that make the flow of a command line something the detector does not follow. */
    private static final Set<String> CONTROL = Set.of(
            "if", "case", "for", "while", "until", "function", "{", "eval", "source", ".");
    /** Commands after which {@code && cd} is taken to happen. */
    private static final Set<String> SETUP_COMMANDS = Set.of("cd", "mkdir", "rm", "export", "set");
    private static final Pattern ASSIGNMENT = Pattern.compile("([A-Za-z_]\\w*)=(.*)", Pattern.DOTALL);
    private static final Pattern VARIABLE = Pattern.compile("\\$(?:\\{([A-Za-z_]\\w*)}|([A-Za-z_]\\w*))");
    private static final Pattern GLOB = Pattern.compile("[*?]|\\[.+]");
    /** {@code mktemp} that creates its file or directory in the default place. */
    private static final Pattern MKTEMP = Pattern.compile("\\s*mktemp(\\s+-[dqu]+)*\\s*");

    private final Path root;
    private final boolean strict;
    private final Map<String, String> variables = new HashMap<>();
    /**
     * Files the command itself writes by redirection, which may not exist yet,
     * with their contents if these come from a here-document.
     */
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
        } catch (StackOverflowError e) {
            // A regular expression ran out of stack on an unusual input
            return new Result(Verdict.ASK, command);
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
            boolean temporary = words.size() == 1 && command.substitutions.size() == 1
                    && MKTEMP.matcher(command.substitutions.get(0)).matches();
            for (String word : words) {
                Matcher assignment = ASSIGNMENT.matcher(word);
                if (!assignment.matches()) continue;
                String name = assignment.group(1);
                String value = assignment.group(2);
                // The parser leaves a bare "$" for a substitution
                if (temporary && value.equals("$")) value = TEMPORARY;
                if (assigns && boundOnce(name) && !value.contains("$")) {
                    variables.put(name, value);
                } else {
                    variables.remove(name);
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
            if (name.equals("sed") || name.equals("perl") || name.equals("ruby") || AWKS.contains(name)
                    || name.equals("tee") || SHELLS.contains(name) || PYTHON.matcher(name).matches()
                    || name.equals("node") || name.equals("nodejs")) {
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
        if (name.equals("sed") || name.equals("perl") || name.equals("ruby")) return inPlace(name, args, bulk);
        if (AWKS.contains(name)) return awk(args, bulk);
        if (name.equals("patch")) return patch(args, command);
        if (name.equals("git")) return gitApply(args, command);
        if (name.equals("mv") || name.equals("cp")) return copied(args, bulk);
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

    /** {@code sed -i}, {@code perl -i} and {@code ruby -i}. */
    private Result inPlace(String name, List<String> args, boolean bulk) {
        boolean sed = name.equals("sed");
        boolean ruby = name.equals("ruby");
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
                    boolean script = flag == 'e' || (sed && flag == 'f') || (name.equals("perl") && flag == 'E');
                    // The rest of the argument is the value of these options
                    boolean valued = script || (sed ? flag == 'l' : (ruby ? "rICFE" : "MmI").indexOf(flag) >= 0);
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
            } else if (sed) {
                operands.add(arg);
            } else {
                // perl and ruby stop at the first operand: the rest, options included, is the script's
                operands.addAll(args.subList(i, args.size()));
                break;
            }
        }
        if (!inPlace) return Result.PASS;
        // -c edits nothing, but perl still runs BEGIN and CHECK blocks
        if (syntaxCheck) {
            boolean blocks = args.stream().anyMatch(arg -> arg.contains("BEGIN") || arg.contains("CHECK"));
            return blocks ? new Result(Verdict.ASK, source) : Result.PASS;
        }
        if (!scriptGiven && !operands.isEmpty()) operands.remove(0);
        return edited(operands, bulk);
    }

    /** {@code awk -i inplace}. */
    private Result awk(List<String> args, boolean bulk) {
        boolean inPlace = false;
        boolean programGiven = false;
        List<String> operands = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("-i") || arg.equals("--include")) {
                inPlace |= i + 1 < args.size() && args.get(i + 1).equals("inplace");
                i++;
            } else if (arg.equals("-iinplace") || arg.equals("--include=inplace")) {
                inPlace = true;
            } else if (arg.startsWith("-f") || arg.equals("-e") || arg.equals("--file") || arg.equals("--source")) {
                programGiven = true;
                if (!arg.startsWith("-f") || arg.length() == 2) i++;
            } else if (arg.equals("-v") || arg.equals("-F")) {
                i++;
            } else if (!arg.startsWith("-") && !ASSIGNMENT.matcher(arg).matches()) {
                operands.add(arg);
            }
        }
        if (!inPlace) return Result.PASS;
        if (!programGiven && !operands.isEmpty()) operands.remove(0);
        return edited(operands, bulk);
    }

    /** The verdict for files a program changes in place. */
    private Result edited(List<String> files, boolean bulk) {
        Result result = Result.PASS;
        for (String file : files) {
            boolean mass = bulk || masks.contains(file) || file.contains("{}") || file.equals("*");
            result = result.worst(write(location(file, dirKnown), mass, source));
        }
        return result;
    }

    /**
     * {@code patch} fed with a diff written on the command line, piped in, or
     * read from a file that is not one of the project's.
     */
    private Result patch(List<String> args, ShellParser.Command command) {
        if (args.contains("--dry-run") || (dirKnown && !dir.startsWith(root))) return Result.PASS;
        String file = null;
        int operands = 0;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if ((arg.equals("-i") || arg.equals("--input")) && i + 1 < args.size()) {
                file = args.get(++i);
            } else if (arg.startsWith("--input=")) {
                file = arg.substring("--input=".length());
            } else if (arg.startsWith("-i") && arg.length() > 2) {
                file = arg.substring(2);
            } else if (arg.matches("-[pdoDrBFzgY]")) {
                i++;
            } else if (!arg.startsWith("-") && ++operands == 2 && file == null) {
                file = arg;
            }
        }
        boolean given = command.heredoc != null || command.input != null || command.piped
                || (file != null && foreign(dirKnown ? dir : null, file));
        return given ? new Result(Verdict.ASK, source) : Result.PASS;
    }

    /** Whether a patch file is anything but a file the project already had. */
    private boolean foreign(Path directory, String file) {
        if (file.contains("$") || (directory == null && !Path.of(file).isAbsolute())) return true;
        Path path = directory == null ? Path.of(file).normalize() : directory.resolve(file).normalize();
        return !path.startsWith(root) || heredocFiles.containsKey(path);
    }

    /** {@code git apply} fed in the same ways. */
    private Result gitApply(List<String> args, ShellParser.Command command) {
        Path directory = dirKnown ? dir : null;
        int i = 0;
        for (; i < args.size() && args.get(i).startsWith("-"); i++) {
            if (args.get(i).equals("-C") && i + 1 < args.size() && directory != null) {
                directory = directory.resolve(args.get(i + 1)).normalize();
            }
            if (args.get(i).equals("-C") || args.get(i).equals("-c")) i++;
        }
        if (i >= args.size() || !args.get(i).equals("apply")) return Result.PASS;
        List<String> options = args.subList(i + 1, args.size());
        // These only report on the patch, or change the index alone
        boolean reads = options.stream().anyMatch(option -> option.equals("--cached")
                || (!options.contains("--apply") && option.matches("--(check|stat|numstat|summary)")));
        if (reads || (directory != null && !directory.startsWith(root))) return Result.PASS;
        Path from = directory;
        boolean given = command.heredoc != null || command.input != null || command.piped
                || options.stream().anyMatch(option -> !option.startsWith("-") && foreign(from, option));
        return given ? new Result(Verdict.ASK, source) : Result.PASS;
    }

    /**
     * {@code mv} or {@code cp} of a file this command has just written outside
     * the project into it, which is an edit by a detour.
     */
    private Result copied(List<String> args, boolean bulk) {
        List<String> operands = args.stream().filter(arg -> !arg.startsWith("-")).toList();
        if (operands.size() < 2) return Result.PASS;
        for (String operand : operands.subList(0, operands.size() - 1)) {
            Path file = resolve(operand);
            if (file != null && !file.startsWith(root) && heredocFiles.containsKey(file)) {
                return ask(redirected(operands.get(operands.size() - 1), bulk), source);
            }
        }
        return Result.PASS;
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
        return new ScriptAnalyzer(this).analyse(code, js, bulk, dirKnown);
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

    // --- helpers -----------------------------------------------------------

    /** Where {@code file}, as written in the command or a script, is. */
    Location location(String file, boolean directoryKnown) {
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
    Result write(Location location, boolean bulk, String shown) {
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

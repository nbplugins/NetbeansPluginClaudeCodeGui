package io.github.nbplugins.claudecodegui.mcp;

import io.github.nbplugins.claudecodegui.mcp.BashFileWriteDetector.Location;
import io.github.nbplugins.claudecodegui.mcp.BashFileWriteDetector.Result;
import io.github.nbplugins.claudecodegui.mcp.BashFileWriteDetector.Verdict;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Judges the Python or Node code of a Bash command by three rules, without
 * following its flow:
 * <ol>
 *   <li>a write call whose target is a literal, or a variable assigned once from
 *       one, is judged by where that file is;</li>
 *   <li>any other write, process launch, file operation or unfamiliar module
 *       is left to the user;</li>
 *   <li>everything else passes.</li>
 * </ol>
 */
final class ScriptAnalyzer {

    /** Longer scripts are not analysed. */
    private static final int MAX_CHARS = 200_000;
    /** Nesting limit for script values. */
    private static final int MAX_DEPTH = 4;

    /** A keyword after which JavaScript reads {@code /} as a regular expression. */
    private static final Pattern AFTER_KEYWORD =
            Pattern.compile("(?<![\\w.])(return|typeof|case|throw|yield|await|in|of)\\s*$");
    private static final Pattern STRING_LITERAL = Pattern.compile("([rfbu]{0,2})(['\"])([^'\"]*)\\2");
    private static final Pattern F_STRING_FIELD = Pattern.compile("\\{([A-Za-z_]\\w*)}");

    private static final Pattern SCRIPT_BULK = Pattern.compile(
            "\\b(glob|iglob|rglob|walk|iterdir|listdir|scandir|readdir|readdirSync)\\s*\\(");

    /** A call of {@code open}; group 1 is the receiver of a method call, if any. */
    private static final Pattern PY_OPEN = Pattern.compile("(?:(\\w+|[)\\]])\\s*\\.\\s*)?\\bopen\\s*\\(");
    /** Modules whose {@code open} takes the file first, like the builtin. */
    private static final Set<String> PY_OPEN_MODULES = Set.of("io", "codecs", "gzip", "bz2", "lzma", "builtins");
    private static final Pattern PY_MODE = Pattern.compile("['\"][rwaxbtU+]+['\"]");
    private static final Pattern KEYWORD = Pattern.compile("([A-Za-z_]\\w*)\\s*=(?!=)\\s*(.*)", Pattern.DOTALL);
    private static final Pattern JS_OPEN = Pattern.compile("\\b(?:openSync|open)\\s*\\(");
    /**
     * {@code path.write_text(...)}; group 1 is {@code Path(...)} or a variable name, if the receiver is one.
     * The lookbehind keeps a long run of blanks from being rescanned at every position.
     */
    private static final Pattern PY_PATH_WRITE = Pattern.compile(
            "(\\bPath\\([^()]*\\)|\\b[A-Za-z_]\\w*)?(?<!\\s)\\s*\\.\\s*(?:write_text|write_bytes)\\s*\\(");
    private static final Pattern PATH_CALL = Pattern.compile("(?:pathlib\\.)?Path\\(([^()]*)\\)");
    private static final Pattern PATH_CALL_BEFORE = Pattern.compile("\\bPath\\([^()]*\\)$");
    private static final Pattern PY_OTHER_WRITE = Pattern.compile(
            "\\binplace\\s*=\\s*(True|1)\\b");
    private static final Pattern PY_RISK = Pattern.compile(
            "\\bsubprocess\\b|\\bshutil\\b|\\bchdir\\b|\\burlretrieve\\b|\\bos\\s*\\.\\s*(system|popen|exec\\w*|spawn\\w*|rename|renames|replace"
            + "|remove|unlink|rmdir|removedirs|mkdir|makedirs|symlink|link|truncate|chmod|write|open)\\b"
            + "|\\.(rename|unlink|rmdir|mkdir|touch|symlink_to|hardlink_to|extract|extractall)\\s*\\("
            + "|(?<![\\w.])(exec|eval|compile|__import__)\\s*\\("
            + "|(?<!sys\\.stdout)(?<!sys\\.stderr)(?<!sys\\.stdout\\.buffer)(?<!sys\\.stderr\\.buffer)"
            + "\\.write(lines)?\\s*\\(");
    private static final Pattern PY_IMPORT = Pattern.compile(
            "(?m)(?:^|;)[ \\t]*(?:from[ \\t]+([\\w.]+)[ \\t]+import\\b|import[ \\t]+([\\w.]+(?:[ \\t]+as[ \\t]+\\w+)?"
            + "(?:[ \\t]*,[ \\t]*[\\w.]+(?:[ \\t]+as[ \\t]+\\w+)?)*))");
    private static final Set<String> PY_SAFE_MODULES = Set.of(
            "__future__", "argparse", "ast", "base64", "bisect", "collections", "configparser", "copy", "csv",
            "dataclasses", "datetime", "difflib", "enum", "fileinput", "fnmatch", "functools", "glob",
            "hashlib", "heapq", "html", "io", "itertools", "json", "math", "operator", "os", "os.path",
            "pathlib", "pprint", "random", "re", "socket", "sqlite3", "statistics", "string", "struct", "sys",
            "tempfile", "textwrap", "time", "tomllib", "typing", "unicodedata", "urllib.parse",
            "urllib.request", "uuid", "xml", "zipfile", "zlib");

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

    /** Knows where files are and what writing them means. */
    private final BashFileWriteDetector detector;

    ScriptAnalyzer(BashFileWriteDetector detector) {
        this.detector = detector;
    }

    /**
     * Judges a script.
     *
     * @param code           script text
     * @param js             {@code true} for JavaScript, {@code false} for Python
     * @param bulk           whether the script runs once for each of many files
     * @param directoryKnown whether the directory the script starts in is certain
     */
    Result analyse(String code, boolean js, boolean bulk, boolean directoryKnown) {
        if (code.length() > MAX_CHARS) return new Result(Verdict.ASK, code);
        String bare = maskText(code, js);
        boolean mass = bulk || SCRIPT_BULK.matcher(bare).find();
        boolean here = directoryKnown && !bare.contains("chdir");
        return js ? javaScript(code, bare, mass, here) : python(code, bare, mass, here);
    }

    private Result python(String code, String bare, boolean bulk, boolean here) {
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
            result = result.worst(detector.write(location, bulk, code));
        }
        Matcher pathWrite = PY_PATH_WRITE.matcher(bare);
        while (pathWrite.find()) {
            Location location = pathWrite.group(1) == null ? Location.UNKNOWN
                    : locate(code.substring(pathWrite.start(1), pathWrite.end(1)), code, here);
            result = result.worst(detector.write(location, bulk, code));
        }
        if (PY_OTHER_WRITE.matcher(bare).find()) {
            result = result.worst(detector.write(Location.UNKNOWN, bulk, code));
        }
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

    private Result javaScript(String code, String bare, boolean bulk, boolean here) {
        Result result = Result.PASS;
        Matcher write = JS_WRITE.matcher(bare);
        while (write.find()) {
            Matcher call = JS_WRITE_CALL.matcher(bare);
            if (call.find(write.end())) {
                String target = code.substring(call.start(1), call.end(1));
                // 1 and 2 are the standard output and error descriptors
                if (!target.equals("1") && !target.equals("2")) {
                    result = result.worst(detector.write(locate(target, code, here), bulk, code));
                }
            } else if (!JS_BINDING.matcher(bare).find(write.end())) {
                result = result.worst(detector.write(Location.UNKNOWN, bulk, code)); // aliased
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
            result = result.worst(detector.write(location, bulk, code));
        }
        if (result.verdict() != Verdict.PASS) return result;
        if (JS_RISK.matcher(bare).find()) return new Result(Verdict.ASK, code);
        Matcher imports = JS_IMPORT.matcher(code);
        while (imports.find()) {
            if (bare.charAt(imports.start()) != code.charAt(imports.start())) continue; // quoted or commented
            String module = imports.group(1).replaceFirst("^node:", "");
            // A JSON file is only data
            boolean data = (module.startsWith(".") || module.startsWith("/")) && module.endsWith(".json");
            if (!data && !JS_SAFE_MODULES.contains(module)) {
                return new Result(Verdict.ASK, code);
            }
        }
        return Result.PASS;
    }

    /** Where the file named by a script expression is. */
    private Location locate(String expression, String code, boolean here) {
        String value = literalValue(expression, code, 0);
        return value == null ? Location.UNKNOWN : detector.location(value, here);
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
}

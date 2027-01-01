package io.github.nbplugins.claudecodegui.process;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Comparator;
import java.util.regex.Pattern;

/**
 * Serializes a user's JSON file in the standard layout, one member per line,
 * with the indent, line endings, final newline and byte order mark of the
 * previous content. A new or single-line file gets two spaces and a final
 * newline.
 */
final class StyledJsonWriter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern INDENT = Pattern.compile("\n([ \t]+)\\S");

    private StyledJsonWriter() {
    }

    /**
     * @param root     the JSON to write
     * @param previous the content being replaced, or {@code null} for a new file
     * @return the new content
     * @throws IOException if {@code root} cannot be serialized
     */
    static String write(JsonNode root, String previous) throws IOException {
        String old = previous == null ? "" : previous;
        String bom = old.startsWith("\uFEFF") ? "\uFEFF" : "";
        boolean multiline = old.strip().contains("\n");
        // The top level has the shortest indent; the first indented line may be nested
        String indent = INDENT.matcher(old).results()
                .map(match -> match.group(1))
                .min(Comparator.comparingInt(String::length))
                .orElse("  ");
        long lineFeeds = old.chars().filter(c -> c == '\n').count();
        long crlfs = old.split("\r\n", -1).length - 1;
        String eol = crlfs * 2 > lineFeeds ? "\r\n" : "\n";
        String json = MAPPER.writer(new Printer(new DefaultIndenter(indent, eol)))
                .writeValueAsString(root);
        return bom + (!multiline || old.endsWith("\n") ? json + eol : json);
    }

    /** Writes {@code "key": value} and keeps empty objects and arrays closed up. */
    private static final class Printer extends DefaultPrettyPrinter {

        private static final long serialVersionUID = 1L;

        private final DefaultIndenter indenter;

        private Printer(DefaultIndenter indenter) {
            this.indenter = indenter;
            indentObjectsWith(indenter);
            indentArraysWith(indenter);
            _separators = Separators.createDefaultInstance()
                    .withObjectFieldValueSpacing(Separators.Spacing.AFTER);
            _objectFieldValueSeparatorWithSpaces = ": ";
        }

        @Override
        public DefaultPrettyPrinter createInstance() {
            return new Printer(indenter);
        }

        @Override
        public void writeEndObject(JsonGenerator g, int entries) throws IOException {
            if (entries > 0) {
                super.writeEndObject(g, entries);
            } else {
                _nesting--;
                g.writeRaw('}');
            }
        }

        @Override
        public void writeEndArray(JsonGenerator g, int values) throws IOException {
            if (values > 0) {
                super.writeEndArray(g, values);
            } else {
                _nesting--;
                g.writeRaw(']');
            }
        }
    }
}

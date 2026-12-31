package io.github.nbplugins.claudecodegui.ui.markdown;

import com.vladsch.flexmark.ast.FencedCodeBlock;
import com.vladsch.flexmark.ast.Heading;
import com.vladsch.flexmark.ast.HtmlBlock;
import com.vladsch.flexmark.ast.HtmlInline;
import com.vladsch.flexmark.ast.IndentedCodeBlock;
import com.vladsch.flexmark.ast.Paragraph;
import com.vladsch.flexmark.ast.Reference;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.html.HtmlWriter;
import com.vladsch.flexmark.html.renderer.NodeRenderer;
import com.vladsch.flexmark.html.renderer.NodeRenderingHandler;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.ast.TextCollectingVisitor;
import com.vladsch.flexmark.util.data.MutableDataSet;
import com.vladsch.flexmark.util.sequence.BasedSequence;
import io.github.nbplugins.claudecodegui.ui.common.BasicTextContextMenu;
import java.awt.Color;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.JEditorPane;
import javax.swing.UIManager;
import javax.swing.text.html.HTMLDocument;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.StyleSheet;

/**
 * Converts markdown-formatted text to HTML and appends it into a
 * {@link JEditorPane} backed by an {@link HTMLEditorKit}.
 *
 * <p>Markdown is parsed as CommonMark, with pipe tables, by the flexmark library
 * shipped with NetBeans. The HTML output is adjusted to what Swing's HTML 3.2
 * support can display. Raw HTML is shown as text, except empty link anchors.
 * A YAML front matter block is shown as code.
 *
 * <p>All public methods must be called on the Event Dispatch Thread.
 */
public final class MarkdownRenderer {

    private static final Logger LOG = Logger.getLogger(MarkdownRenderer.class.getName());

    /** Client property of a pane holding the HTML last set by {@link #setHtml}. */
    private static final String HTML_PROPERTY = "markdown.html";

    /** The start of a YAML mapping entry: a plain or quoted key and its colon. */
    private static final Pattern YAML_KEY = Pattern.compile(
            "(?:\"[^\"]*\"|'[^']*'|[\\p{L}_][\\p{L}\\p{M}\\p{N}_.-]*)[ \\t]*:(?:[ \\t].*)?");

    // -------------------------------------------------------------------------
    // parser and renderer
    // -------------------------------------------------------------------------

    /** One empty anchor element, e.g. {@code <a id="x"></a>}; group 1 is its name. */
    private static final Pattern EMPTY_ANCHOR = Pattern.compile(
            "<a\\s+(?:id|name)\\s*=\\s*\"([^\"<>]*)\"\\s*(?:/>|>\\s*</a\\s*>)");

    /** An opening anchor tag carrying only a name; group 1 is the name. */
    private static final Pattern ANCHOR_OPEN = Pattern.compile(
            "<a\\s+(?:id|name)\\s*=\\s*\"([^\"<>]*)\"\\s*>");

    private static final Pattern ANCHOR_CLOSE = Pattern.compile("</a\\s*>");

    /** The line under a table header, e.g. {@code |---|:-:|}. */
    private static final Pattern TABLE_SEPARATOR =
            Pattern.compile("\\|(?:\\s*+:?+-++:?+\\s*+\\|)++");

    /** Limits the time spent on a long chain of places to adjust. */
    private static final int MAX_ADJUST_PASSES = 10;

    private static final MutableDataSet OPTIONS = new MutableDataSet()
            .set(Parser.EXTENSIONS, List.of(TablesExtension.create()))
            .set(TablesExtension.COLUMN_SPANS, false)
            .set(TablesExtension.MIN_SEPARATOR_DASHES, 1)
            .set(TablesExtension.APPEND_MISSING_COLUMNS, true)
            // Extra cells are kept, not discarded.
            .set(TablesExtension.DISCARD_EXTRA_COLUMNS, false)
            .set(TablesExtension.WITH_CAPTION, false)
            .set(Parser.SPACE_IN_LINK_URLS, true)
            .set(HtmlRenderer.ESCAPE_HTML, true);

    private static final Parser PARSER = Parser.builder(OPTIONS).build();

    private static final HtmlRenderer RENDERER = HtmlRenderer.builder(OPTIONS)
            .nodeRendererFactory(options -> new SwingNodeRenderer())
            .build();

    // -------------------------------------------------------------------------
    // factory
    // -------------------------------------------------------------------------

    /**
     * Creates and configures a {@link JEditorPane} for rendering chat output.
     *
     * <p>The pane is non-editable, uses {@link HTMLEditorKit}, and has a
     * stylesheet suitable for markdown-rendered content.
     *
     * @param html  initial HTML content to display in the pane
     * @return a ready-to-use output pane
     */
    public static JEditorPane createOutputPane(String html) {
        JEditorPane pane = createOutputPane();
        setHtml(pane, html);
        return pane;
    }

    /**
     * Creates and configures a {@link JEditorPane} with HTML content and a base directory for
     * resolving relative image paths.
     *
     * @param html       initial HTML content to display
     * @param baseDirPath absolute path of the directory containing the rendered file, or null
     * @return a ready-to-use output pane
     */
    public static JEditorPane createOutputPane(String html, String baseDirPath) {
        JEditorPane pane = createOutputPane();
        setHtml(pane, resolveImagePaths(html, baseDirPath));
        return pane;
    }

    /**
     * Shows {@code html} in the pane and remembers it for {@link #reapplyHtml}.
     *
     * @param pane the target pane (must be called on EDT)
     * @param html the HTML to show
     */
    public static void setHtml(JEditorPane pane, String html) {
        pane.putClientProperty(HTML_PROPERTY, html);
        pane.setText(html);
    }

    /**
     * Loads the pane's HTML again, so that changed style rules take effect. The
     * remembered source is used because {@link JEditorPane#getText()} writes
     * attribute values unescaped, which corrupts links and turns text into markup.
     * Content appended to the pane after {@link #setHtml} is not restored.
     *
     * @param pane a pane filled by {@link #setHtml} (must be called on EDT)
     */
    public static void reapplyHtml(JEditorPane pane) {
        Object html = pane.getClientProperty(HTML_PROPERTY);
        pane.setText(html != null ? (String) html : pane.getText());
    }

    /**
     * Replaces relative {@code src} attributes in {@code <img>} tags with absolute
     * {@code file://} URIs so Swing's HTMLEditorKit can load them regardless of the
     * document base URL setting.
     *
     * @param html        HTML fragment (may contain {@code <img src="...">} tags)
     * @param baseDirPath absolute directory path of the file being rendered, or null
     * @return the HTML with relative image paths resolved, or the original HTML if
     *         {@code baseDirPath} is null
     */
    public static String resolveImagePaths(String html, String baseDirPath) {
        if (baseDirPath == null) return html;
        String base = baseDirPath.replace("\\", "/");
        return html.replaceAll(
                "src=\"(?!https?://|file://|data:)([^\"]+)\"",
                "src=\"file://" + Matcher.quoteReplacement(base) + "/$1\"");
    }

    /**
     * Creates and configures a {@link JEditorPane} for rendering chat output with no initial content.
     *
     * @return a ready-to-use output pane
     */
    public static JEditorPane createOutputPane() {
        // Detect dark theme by checking panel background brightness
        Color bg = UIManager.getColor("Panel.background");
        Color fg = UIManager.getColor("Panel.foreground");
        if (bg == null) bg = Color.WHITE;
        if (fg == null) fg = Color.BLACK;
        boolean dark = brightness(bg) < 0.5;

        // Derive theme-adaptive colors
        String codeBg    = dark ? blend(bg, Color.WHITE, 0.10) : blend(bg, Color.BLACK, 0.06);
        String codeInBg  = dark ? blend(bg, Color.WHITE, 0.07) : blend(bg, Color.BLACK, 0.04);
        String borderCol = dark ? blend(bg, Color.WHITE, 0.20) : blend(bg, Color.BLACK, 0.20);
        String thBg      = dark ? blend(bg, Color.WHITE, 0.13) : blend(bg, Color.BLACK, 0.08);
        String quoteFg   = dark ? blend(fg, bg, 0.35) : blend(fg, bg, 0.40);
        String fgStr     = toHex(fg);
        String linkCol   = dark ? "#5aabff" : "#0066cc";
        String userCol   = dark ? "#70b8ff" : "#0064b4";
        String infoCol   = dark ? blend(fg, bg, 0.45) : blend(fg, bg, 0.55);

        HTMLEditorKit kit = new HTMLEditorKit();
        StyleSheet ss = kit.getStyleSheet();
        ss.addRule("body   { font-family: sans-serif; font-size: 13pt;"
                + "         color: " + fgStr + "; margin: 6px; padding: 0; }");
        ss.addRule("p      { margin-top: 2px; margin-bottom: 4px; }");
        ss.addRule("pre    { background-color: " + codeBg + "; padding: 6px;"
                + "         font-family: monospace; font-size: 12pt;"
                + "         white-space: pre-wrap; margin: 4px 0; }");
        ss.addRule("code   { background-color: " + codeInBg + ";"
                + "         font-family: monospace; font-size: 12pt; }");
        ss.addRule("table  { border-collapse: collapse; margin: 4px 0; }");
        ss.addRule("th, td { border: 1px solid " + borderCol + "; padding: 3px 8px; }");
        ss.addRule("th     { background-color: " + thBg + "; font-weight: bold; }");
        ss.addRule("blockquote { color: " + quoteFg + "; font-style: italic;"
                + "             border-left: 3px solid " + borderCol + ";"
                + "             margin-left: 8px; padding-left: 8px; }");
        ss.addRule("h1 { font-size: 16pt; margin: 6px 0 2px; }");
        ss.addRule("h2 { font-size: 14pt; margin: 6px 0 2px; }");
        ss.addRule("h3 { font-size: 13pt; margin: 4px 0 2px; }");
        ss.addRule("h4, h5, h6 { font-size: 13pt; margin: 4px 0 2px; }");
        ss.addRule(".user-label { color: " + userCol + "; font-weight: bold; }");
        ss.addRule(".info  { color: " + infoCol + "; font-size: 11pt; }");
        ss.addRule("a { cursor: pointer; color: " + linkCol + "; }");

        JEditorPane pane = new JEditorPane();
        pane.setEditorKit(kit);
        pane.setDocument(kit.createDefaultDocument());
        pane.setEditable(false);
        pane.setBackground(bg);
        pane.setForeground(fg);
        pane.setCursor(java.awt.Cursor.getPredefinedCursor(
                java.awt.Cursor.TEXT_CURSOR));
        BasicTextContextMenu.attach(pane, BasicTextContextMenu.createReadOnly(pane));
        return pane;
    }

    /** Returns the perceived brightness of a color in [0,1]. */
    private static double brightness(Color c) {
        return (0.299 * c.getRed() + 0.587 * c.getGreen() + 0.114 * c.getBlue()) / 255.0;
    }

    /** Blends color {@code a} toward color {@code b} by fraction {@code t}. Returns CSS hex. */
    private static String blend(Color a, Color b, double t) {
        int r = (int) Math.round(a.getRed()   + (b.getRed()   - a.getRed())   * t);
        int g = (int) Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * t);
        int bl= (int) Math.round(a.getBlue()  + (b.getBlue()  - a.getBlue())  * t);
        return String.format("#%02x%02x%02x", clamp(r), clamp(g), clamp(bl));
    }

    private static String toHex(Color c) {
        return String.format("#%02x%02x%02x", c.getRed(), c.getGreen(), c.getBlue());
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    // -------------------------------------------------------------------------
    // public append API
    // -------------------------------------------------------------------------

    /**
     * Appends a user message with a styled {@code "You: "} prefix.
     *
     * @param pane the target pane (must be called on EDT)
     * @param text the user's message (plain text, not markdown)
     */
    public static void appendUserMessage(JEditorPane pane, String text) {
        appendHtml(pane,
                "<p><span class=\"user-label\">You:</span>&nbsp;"
                + esc(text) + "</p>");
    }

    /**
     * Appends a markdown-formatted assistant response.
     *
     * @param pane     the target pane (must be called on EDT)
     * @param markdown the markdown text returned by claude
     */
    public static void appendAssistantResponse(JEditorPane pane, String markdown) {
        appendHtml(pane, "<div>" + toHtml(markdown) + "</div>");
    }

    /**
     * Appends a plain informational or status line.
     *
     * @param pane the target pane (must be called on EDT)
     * @param line the text to append
     */
    public static void appendInfo(JEditorPane pane, String line) {
        appendHtml(pane, "<p class=\"info\">" + esc(line) + "</p>");
    }

    // -------------------------------------------------------------------------
    // markdown → HTML conversion (package-private for testing)
    // -------------------------------------------------------------------------

    /**
     * Converts a markdown string to an HTML fragment suitable for insertion
     * into an {@link HTMLDocument}.
     *
     * @param markdown the markdown source
     * @return the corresponding HTML fragment (no {@code <html>/<body>} wrapper)
     */
    public static String toHtml(String markdown) {
        String source = markdown.replace("\r\n", "\n").replace('\r', '\n');
        if (source.startsWith("\uFEFF")) {
            source = source.substring(1);
        }
        try {
            String frontMatter = "";
            List<String> lines = source.lines().toList();
            int closing = frontMatterEnd(lines);
            if (closing > 0) {
                frontMatter = "<pre>" + esc(String.join("\n", lines.subList(1, closing))) + "</pre>\n";
                source = String.join("\n", lines.subList(closing + 1, lines.size()));
            }
            // Swing's HTML 3.2 parser does not know the table section elements.
            return frontMatter + RENDERER.render(PARSER.parse(adjustRepeatedly(source)))
                    .replaceAll("</?(?:thead|tbody)>\n?", "");
        } catch (RuntimeException | StackOverflowError e) {
            // flexmark fails on some malformed or very deeply nested documents.
            LOG.log(Level.WARNING, "Markdown rendering failed, showing the source", e);
            return "<pre>" + esc(markdown) + "</pre>";
        }
    }

    // -------------------------------------------------------------------------
    // helpers
    // -------------------------------------------------------------------------

    /**
     * Returns the index of the line closing a leading YAML block, or -1 if the
     * document does not start with one. A block with an empty line in it is
     * taken for ordinary text between two thematic breaks.
     */
    private static int frontMatterEnd(List<String> lines) {
        if (lines.isEmpty() || !lines.get(0).stripTrailing().equals("---")) {
            return -1;
        }
        boolean keySeen = false;
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i).stripTrailing();
            if (keySeen && (line.equals("---") || line.equals("..."))) {
                return i;
            }
            if (line.isEmpty()) {
                return -1;
            }
            if (!keySeen && !line.startsWith("#")) {
                if (!YAML_KEY.matcher(line).matches()) {
                    return -1;
                }
                keySeen = true;
            }
        }
        return -1;
    }

    /**
     * Applies {@link #adjustSource} until nothing changes, because one change can
     * reveal the next place: a second table in the same paragraph, or a table
     * under a line that was a link definition before it was escaped.
     */
    private static String adjustRepeatedly(String markdown) {
        String source = markdown;
        for (int pass = 0; pass < MAX_ADJUST_PASSES; pass++) {
            String adjusted = adjustSource(source);
            if (adjusted.equals(source)) {
                break;
            }
            source = adjusted;
        }
        return source;
    }

    /**
     * Changes the source where flexmark would differ from GitHub. The parsed
     * document is used to find the places, so that code blocks are never changed.
     * <ul>
     *   <li>A table that directly follows paragraph text gets an empty line
     *       before it, otherwise it is not recognised.</li>
     *   <li>{@code [label]: several words} is escaped. Because of
     *       {@link Parser#SPACE_IN_LINK_URLS} it would be a link definition,
     *       which is not displayed at all.</li>
     * </ul>
     */
    private static String adjustSource(String markdown) {
        TreeMap<Integer, String> insertions = new TreeMap<>(Comparator.reverseOrder());
        for (Node node : PARSER.parse(markdown).getDescendants()) {
            if (node instanceof Reference reference) {
                if (reference.getUrlOpeningMarker().isEmpty()
                        && reference.getUrl().toString().strip().contains(" ")) {
                    insertions.put(reference.getStartOffset(), "\\");
                }
            } else if (node instanceof Paragraph paragraph) {
                List<BasedSequence> lines = paragraph.getContentLines();
                for (int i = 1; i + 1 < lines.size(); i++) {
                    if (lines.get(i).toString().strip().startsWith("|")
                            && TABLE_SEPARATOR.matcher(lines.get(i + 1).toString().strip()).matches()) {
                        int offset = lines.get(i).getStartOffset();
                        int lineStart = markdown.lastIndexOf('\n', offset - 1) + 1;
                        // The empty line keeps the blockquote markers of the table's line.
                        insertions.put(lineStart,
                                markdown.substring(lineStart, offset).stripTrailing() + "\n");
                        break;
                    }
                }
            }
        }
        StringBuilder result = new StringBuilder(markdown);
        // Last first, so that the earlier offsets stay valid.
        insertions.forEach(result::insert);
        return result.toString();
    }

    /**
     * Converts heading text to a URL-friendly slug for use as a named anchor.
     * Lowercases the text, keeps letters and digits of any script, underscores,
     * spaces and hyphens, trims, replaces spaces with hyphens, and collapses
     * consecutive hyphens.
     */
    static String slugify(String text) {
        return text.toLowerCase(Locale.ROOT)
                   .replaceAll("[^\\p{L}\\p{M}\\p{N}_\\s-]", "")
                   .trim()
                   .replaceAll("\\s+", "-")
                   .replaceAll("-+", "-");
    }

    /**
     * Returns an anchor that Swing keeps in the document: an element without any
     * text is dropped by its parser, so the anchor holds a zero-width space.
     */
    private static String anchor(String name) {
        return "<a name=\"" + esc(name) + "\">&#8203;</a>";
    }

    /**
     * Escapes HTML special characters in plain text.
     *
     * @param text the raw text
     * @return the HTML-escaped text
     */
    static String esc(String text) {
        return text.replace("&", "&amp;")
                   .replace("<", "&lt;")
                   .replace(">", "&gt;")
                   .replace("\"", "&quot;");
    }

    // -------------------------------------------------------------------------
    // HTML insertion
    // -------------------------------------------------------------------------

    private static void appendHtml(JEditorPane pane, String html) {
        try {
            HTMLDocument doc = (HTMLDocument) pane.getDocument();
            HTMLEditorKit kit = (HTMLEditorKit) pane.getEditorKit();
            kit.insertHTML(doc, doc.getLength(), html, 0, 0, null);
            pane.setCaretPosition(doc.getLength());
        } catch (Exception ex) {
            // Should not happen under normal usage
        }
    }

    // -------------------------------------------------------------------------
    // node rendering adjusted for Swing
    // -------------------------------------------------------------------------

    private static final class SwingNodeRenderer implements NodeRenderer {

        @Override
        public Set<NodeRenderingHandler<?>> getNodeRenderingHandlers() {
            return Set.of(
                    new NodeRenderingHandler<>(Heading.class, (node, context, html) -> {
                        String tag = "h" + node.getLevel();
                        String slug = slugify(new TextCollectingVisitor().collectAndGetText(node));
                        html.line().raw("<" + tag + "><a name=\"" + slug + "\">");
                        context.renderChildren(node);
                        html.raw("</a></" + tag + ">").line();
                    }),
                    // A nested <code> would get the inline-code background inside <pre>.
                    new NodeRenderingHandler<>(FencedCodeBlock.class,
                            (node, context, html) -> renderCode(node.getContentChars().toString(), html)),
                    new NodeRenderingHandler<>(IndentedCodeBlock.class,
                            (node, context, html) -> renderCode(node.getContentChars().toString(), html)),
                    new NodeRenderingHandler<>(HtmlInline.class,
                            (node, context, html) -> renderInlineHtml(node, html)),
                    new NodeRenderingHandler<>(HtmlBlock.class,
                            (node, context, html) -> renderHtmlBlock(node, html)));
        }

        private static void renderCode(String code, HtmlWriter html) {
            // Outside pre mode the writer strips leading spaces from every line.
            html.line().openPre().raw("<pre>" + esc(code.stripTrailing()) + "</pre>").closePre().line();
        }

        private static void renderInlineHtml(HtmlInline node, HtmlWriter html) {
            String tag = node.getChars().toString();
            Matcher empty = EMPTY_ANCHOR.matcher(tag);
            Matcher open = ANCHOR_OPEN.matcher(tag);
            if (empty.matches()) {
                html.raw(anchor(empty.group(1)));
            } else if (open.matches() && matches(ANCHOR_CLOSE, node.getNext())) {
                html.raw(anchor(open.group(1)));
            } else if (!(matches(ANCHOR_CLOSE, node) && matches(ANCHOR_OPEN, node.getPrevious()))) {
                html.raw(esc(tag));
            }
        }

        private static boolean matches(Pattern pattern, Node node) {
            return node instanceof HtmlInline && pattern.matcher(node.getChars().toString()).matches();
        }

        private static void renderHtmlBlock(HtmlBlock node, HtmlWriter html) {
            String block = node.getContentChars().toString().strip();
            StringBuilder anchors = new StringBuilder();
            Matcher m = EMPTY_ANCHOR.matcher(block);
            int end = 0;
            while (m.find() && block.substring(end, m.start()).isBlank()) {
                anchors.append(anchor(m.group(1)));
                end = m.end();
            }
            Matcher open = ANCHOR_OPEN.matcher(block);
            if (open.matches()) {
                anchors.append(anchor(open.group(1)));
                end = block.length();
            }
            String content = end == block.length() ? anchors.toString() : esc(block);
            html.line().raw("<p>" + content + "</p>").line();
        }
    }

    private MarkdownRenderer() {}
}

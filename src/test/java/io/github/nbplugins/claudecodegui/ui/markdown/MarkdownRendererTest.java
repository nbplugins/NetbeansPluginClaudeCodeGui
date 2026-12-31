package io.github.nbplugins.claudecodegui.ui.markdown;

import static org.junit.jupiter.api.Assertions.assertNull;
import javax.swing.text.html.HTML;
import javax.swing.text.ElementIterator;
import javax.swing.text.Element;
import javax.swing.text.AttributeSet;
import javax.swing.JEditorPane;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.File;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link MarkdownRenderer}.
 *
 * <p>toHtml() tests are fixture-based: each case is a pair of resource files under
 * {@code io/github/nbplugins/claudecodegui/ui/markdown/markdown-renderer/to-html/}:
 * <ul>
 *   <li>{@code <case>.src.md} — input markdown</li>
 *   <li>{@code <case>.expectedHtml.html} — expected HTML output</li>
 * </ul>
 */
class MarkdownRendererTest {

    private static final String TO_HTML_RESOURCE_DIR =
            "io/github/nbplugins/claudecodegui/ui/markdown/markdown-renderer/to-html";

    static Stream<Object[]> toHtmlTestCases() throws Exception {
        URL dirUrl = MarkdownRendererTest.class.getClassLoader().getResource(TO_HTML_RESOURCE_DIR);
        assertNotNull(dirUrl, "Resource directory not found: " + TO_HTML_RESOURCE_DIR);
        File dir = new File(dirUrl.toURI());
        List<Object[]> cases = new ArrayList<>();
        File[] srcFiles = dir.listFiles((d, name) -> name.endsWith(".src.md"));
        assertNotNull(srcFiles);
        for (File src : srcFiles) {
            String caseName = src.getName().replace(".src.md", "");
            Path expectedPath = src.toPath().resolveSibling(caseName + ".expectedHtml.html");
            cases.add(new Object[]{caseName, src.toPath(), expectedPath});
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toHtmlTestCases")
    void toHtml(String caseName, Path srcFile, Path expectedFile) throws Exception {
        String src = Files.readString(srcFile);
        String expected = Files.readString(expectedFile).strip();
        assertEquals(expected, MarkdownRenderer.toHtml(src).strip(),
                "HTML mismatch for case '" + caseName + "'");
    }

    // -------------------------------------------------------------------------
    // esc()
    // -------------------------------------------------------------------------

    @Test
    void testEscapeAmpersand() {
        assertEquals("a &amp; b", MarkdownRenderer.esc("a & b"));
    }

    @Test
    void testEscapeLtGt() {
        assertEquals("&lt;div&gt;", MarkdownRenderer.esc("<div>"));
    }

    @Test
    void testEscapeQuote() {
        assertEquals("say &quot;hi&quot;", MarkdownRenderer.esc("say \"hi\""));
    }

    // -------------------------------------------------------------------------
    // inline formatting
    // -------------------------------------------------------------------------

    private static String render(String markdown) {
        return MarkdownRenderer.toHtml(markdown).strip();
    }

    @Test
    void testInlineFormatting() {
        assertEquals("<p><strong>b</strong> <em>i</em> <em><strong>bi</strong></em> <code>c()</code></p>",
                render("**b** *i* ***bi*** `c()`"));
    }

    @Test
    void testPlainTextEscaped() {
        assertEquals("<p>a &amp; b &lt; c</p>", render("a & b < c"));
    }

    @Test
    void testInlineImageEmptyAlt() {
        assertEquals("<p><img src=\"photo.jpg\" alt=\"\" /></p>", render("![](photo.jpg)"));
    }

    // -------------------------------------------------------------------------
    // code blocks, raw HTML, tables
    // -------------------------------------------------------------------------

    @Test
    void testCodeBlockKeepsLineBreaksAndIndentation() {
        String code = "<pre>if a:\n    b()\n\nc()</pre>";
        assertTrue(render("```\nif a:\n    b()\n\nc()\n```").contains(code));
        assertTrue(render("1. x\n\n   ```\n   if a:\n       b()\n\n   c()\n   ```").contains(code));
        assertTrue(render("> ```\n> if a:\n>     b()\n>\n> c()\n> ```").contains(code));
    }

    @Test
    void testRawHtmlStaysEscaped() {
        for (String source : new String[] {
                "<script>alert(1)</script>",
                "text <b>x</b>",
                "<a href=\"u\">x</a>",
                "<a id=\"x\"></a> <div>y</div>",
                "<!-- note -->"}) {
            String html = render(source);
            for (String tag : new String[] {"<script", "<b>", "<a ", "<div", "<!--"}) {
                if (source.startsWith("<a id") && tag.equals("<a ")) continue;
                assertFalse(html.contains(tag), source + " -> " + html);
            }
        }
    }

    @Test
    void testAnchorForms() {
        String expected = "<a name=\"x\">&#8203;</a>";
        for (String source : new String[] {
                "<a id=\"x\"></a>Title", "<a name=\"x\"></a>", "<a id=\"x\"/> t",
                "<a id=\"x\">\n\ntext", "- <a id=\"x\"></a>item"}) {
            String html = render(source);
            assertTrue(html.contains(expected), source + " -> " + html);
            assertFalse(html.contains("&lt;"), source + " -> " + html);
        }
    }

    @Test
    void testTableDirectlyAfterParagraphLine() {
        String html = render("Intro:\n| A |\n|---|\n| 1 |");
        assertTrue(html.contains("<table>"), html);
        assertTrue(html.contains("<td>1</td>"), html);
        assertTrue(render("> Intro:\n> | A |\n> |---|\n> | 1 |").contains("<td>1</td>"));
        assertTrue(render("1. Intro:\n   | A |\n   |---|\n   | 1 |").contains("<td>1</td>"));
    }

    @Test
    void testTableDirectlyAfterBracketedLabelLine() {
        for (String source : new String[] {
                "[Note]: the values below\n| A |\n|---|\n| 1 |",
                "> [Note]: the values below\n> | A |\n> |---|\n> | 1 |",
                "- [Note]: the values below\n  | A |\n  |---|\n  | 1 |"}) {
            String html = render(source);
            assertTrue(html.contains("<td>1</td>"), source + " -> " + html);
            assertTrue(html.contains("[Note]: the values below"), source + " -> " + html);
        }
    }

    @Test
    void testSeveralTablesWithoutEmptyLines() {
        String html = render("Intro\n| A |\n|---|\n| 1 |\nmid\n| B |\n|---|\n| 2 |\nend\n| C |\n|---|\n| 3 |");
        assertTrue(html.contains("<td>1</td>") && html.contains("<td>2</td>")
                && html.contains("<td>3</td>"), html);
    }

    @Test
    void testTableSourceInsideCodeBlockIsUnchanged() {
        assertEquals("<pre>text\n| A |\n|---|</pre>", render("```\ntext\n| A |\n|---|\n```"));
    }

    // -------------------------------------------------------------------------
    // loading into the Swing document
    // -------------------------------------------------------------------------

    /** Collects anchor names and element names of the pane's document. */
    private static List<String> documentContents(JEditorPane pane) {
        List<String> found = new ArrayList<>();
        ElementIterator it = new ElementIterator(pane.getDocument());
        for (Element e = it.next(); e != null; e = it.next()) {
            found.add(e.getName());
            Object a = e.getAttributes().getAttribute(HTML.Tag.A);
            if (a instanceof AttributeSet attrs && attrs.getAttribute(HTML.Attribute.NAME) != null) {
                found.add("#" + attrs.getAttribute(HTML.Attribute.NAME));
            }
        }
        return found;
    }

    @Test
    void testAnchorsSurviveSwingDocumentAndZoomRoundTrip() {
        JEditorPane pane = MarkdownRenderer.createOutputPane(MarkdownRenderer.toHtml(
                "## Разрешение имён\n\n1. <a id=\"x\"></a>item"));
        assertTrue(documentContents(pane).containsAll(List.of("#разрешение-имён", "#x")),
                documentContents(pane).toString());
        MarkdownRenderer.reapplyHtml(pane);
        assertTrue(documentContents(pane).containsAll(List.of("#разрешение-имён", "#x")),
                pane.getText());
    }

    @Test
    void testTableLoadsIntoSwingDocument() {
        JEditorPane pane = MarkdownRenderer.createOutputPane(MarkdownRenderer.toHtml(
                "| A | B |\n|---|:-:|\n| 1 | 2 |"));
        List<String> names = documentContents(pane);
        assertEquals(2, names.stream().filter("tr"::equals).count(), names.toString());
        assertEquals(2, names.stream().filter("th"::equals).count(), names.toString());
        assertEquals(2, names.stream().filter("td"::equals).count(), names.toString());
    }

    // -------------------------------------------------------------------------
    // unusual input
    // -------------------------------------------------------------------------

    @Test
    void testRendererFailureShowsSource() {
        assertEquals("<pre>|\n\t-|</pre>", render("|\n\t-|"));
        assertTrue(render("- ".repeat(3000) + "x").contains("x"));
        assertTrue(render(">".repeat(20000) + " x").contains("x"));
        assertTrue(render("t\n" + "| a ".repeat(3000) + "|\n" + "|---".repeat(3000) + "|").contains("a"));
    }

    @Test
    void testSpacesInLinkAndImagePaths() {
        String html = render("[y](my file.md) [z](<other file.md>) ![p](my pic.png)");
        assertTrue(html.contains("href=\"my file.md\""), html);
        assertTrue(html.contains("href=\"other file.md\""), html);
        assertTrue(html.contains("src=\"my pic.png\""), html);
    }

    @Test
    void testBracketedLabelFollowedByWordsStaysVisible() {
        assertEquals("<p>[INFO]: Build finished\n[WARN]: something bad</p>",
                render("[INFO]: Build finished\n[WARN]: something bad"));
        assertTrue(render("- [Ann]: done already").contains("[Ann]: done already"));
        assertTrue(render("> [Note]: be careful").contains("[Note]: be careful"));
        String footnote = render("Claim[^1] here.\n\n[^1]: This is the footnote.");
        assertTrue(footnote.contains("Claim[^1] here."), footnote);
        assertTrue(footnote.contains("[^1]: This is the footnote."), footnote);
        assertFalse(footnote.contains("<a "), footnote);
    }

    @Test
    void testReferenceLinks() {
        assertEquals("<p><a href=\"b.md\">a</a></p>", render("[a]\n\n[a]: b.md"));
        assertEquals("<p><a href=\"my file.md\">a</a></p>", render("[a]\n\n[a]: <my file.md>"));
    }

    @Test
    void testBracketedLineAfterTableIsNotACaption() {
        String html = render("| A |\n|---|\n| 1 |\n[Note: x]");
        assertFalse(html.contains("<caption"), html);
        assertTrue(html.contains("[Note: x]"), html);
    }

    @Test
    void testTableNeverDropsCells() {
        String shortSeparator = render("| A | B |\n|---|\n| 1 | 2 |");
        String longRow = render("| A |\n|---|\n| 1 | 2 |");
        assertTrue(shortSeparator.contains("B") && shortSeparator.contains("2"), shortSeparator);
        assertTrue(longRow.contains("<td>2</td>"), longRow);
        String longSeparator = render("| A | B |\n|---|---|---|\n| 1 | 2 |");
        assertTrue(longSeparator.contains("<td>2</td>"), longSeparator);
    }

    @Test
    void testLineEndingsAndByteOrderMark() {
        String expected = render("x\n\nIntro\n| A |\n|---|\n| 1 |");
        assertEquals(expected, render("x\r\rIntro\r| A |\r|---|\r| 1 |"));
        assertEquals(expected, render("x\r\n\r\nIntro\r| A |\r\n|---|\r\n| 1 |"));
        assertEquals(render("# T"), render("\uFEFF# T"));
    }

    @Test
    void testFrontMatterShownAsCode() {
        assertEquals("<pre>name: s\ndescription: Use when x</pre>\n<h1><a name=\"t\">T</a></h1>",
                render("---\nname: s\ndescription: Use when x\n---\n\n# T"));
    }

    @Test
    void testLeadingThematicBreakIsNotFrontMatter() {
        assertFalse(render("---\n\ntext\n\n---").contains("<pre>"));
    }

    @Test
    void testFrontMatterKeys() {
        for (String block : new String[] {"# comment\nname: s", "\"k\": 1", "имя: значение", "tags:\n  - a"}) {
            assertEquals("<pre>" + MarkdownRenderer.esc(block) + "</pre>", render("---\n" + block + "\n---"));
        }
    }

    @Test
    void testTextBetweenThematicBreaksIsNotFrontMatter() {
        for (String source : new String[] {
                "---\nStatus: draft\n\n## Section\n\n---",
                "---\nhttp://example.com\n---",
                "---\nname: unclosed"}) {
            assertFalse(render(source).contains("<pre>"), source);
        }
        assertTrue(render("---\n" + "a: b\n".repeat(50000) + "---").startsWith("<pre>a: b"));
    }

    @Test
    void testResetHtmlKeepsAttributesAndRawHtmlEscaped() {
        JEditorPane pane = MarkdownRenderer.createOutputPane(MarkdownRenderer.toHtml(
                "[l](http://x/?a=1&copy=2) ![x](y.png \"\\\"><b>INJECT</b>\")"));
        MarkdownRenderer.reapplyHtml(pane);
        MarkdownRenderer.reapplyHtml(pane);
        List<String> hrefs = new ArrayList<>();
        ElementIterator it = new ElementIterator(pane.getDocument());
        for (Element e = it.next(); e != null; e = it.next()) {
            assertNull(e.getAttributes().getAttribute(HTML.Tag.B), "raw HTML became markup");
            if (e.getAttributes().getAttribute(HTML.Tag.A) instanceof AttributeSet a) {
                hrefs.add(String.valueOf(a.getAttribute(HTML.Attribute.HREF)));
            }
        }
        assertEquals(List.of("http://x/?a=1&copy=2"), hrefs);
    }

    // -------------------------------------------------------------------------
    // resolveImagePaths()
    // -------------------------------------------------------------------------

    @Test
    void testResolveImagePathsRelative() {
        String html = "<img src=\"screenshots/overview.png\" alt=\"\">";
        String result = MarkdownRenderer.resolveImagePaths(html, "/docs");
        assertEquals("<img src=\"file:///docs/screenshots/overview.png\" alt=\"\">", result);
    }

    @Test
    void testResolveImagePathsAbsoluteHttpUnchanged() {
        String html = "<img src=\"https://example.com/img.png\" alt=\"\">";
        String result = MarkdownRenderer.resolveImagePaths(html, "/docs");
        assertEquals(html, result);
    }

    @Test
    void testResolveImagePathsFileUriUnchanged() {
        String html = "<img src=\"file:///abs/path/img.png\" alt=\"\">";
        String result = MarkdownRenderer.resolveImagePaths(html, "/docs");
        assertEquals(html, result);
    }

    @Test
    void testResolveImagePathsDataUriUnchanged() {
        String html = "<img src=\"data:image/png;base64,abc\" alt=\"\">";
        String result = MarkdownRenderer.resolveImagePaths(html, "/docs");
        assertEquals(html, result);
    }

    @Test
    void testResolveImagePathsNullBaseDirReturnsUnchanged() {
        String html = "<img src=\"img.png\" alt=\"\">";
        String result = MarkdownRenderer.resolveImagePaths(html, null);
        assertEquals(html, result);
    }

    @Test
    void testResolveImagePathsWindowsBackslashesNormalized() {
        String html = "<img src=\"img.png\" alt=\"\">";
        String result = MarkdownRenderer.resolveImagePaths(html, "C:\\docs\\project");
        assertEquals("<img src=\"file://C:/docs/project/img.png\" alt=\"\">", result);
    }

    @Test
    void testResolveImagePathsDollarInBaseDir() {
        assertEquals("<img src=\"file:///home/a$b/c$1/img.png\">",
                MarkdownRenderer.resolveImagePaths("<img src=\"img.png\">", "/home/a$b/c$1"));
    }
}

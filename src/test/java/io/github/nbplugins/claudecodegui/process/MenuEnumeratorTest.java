package io.github.nbplugins.claudecodegui.process;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.nbplugins.claudecodegui.model.ChoiceMenuModel;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MenuEnumeratorTest {

    /** Simulates Claude's scrolling /model menu. */
    static final class FakeMenu {
        final int n;
        final int window;
        final boolean wraps;
        /** Whether Up wraps from item 1 to the last item (normally same as {@link #wraps}). */
        boolean upWraps;
        /** Scroll the disabled tail to the end before wrapping from the last selectable item. */
        boolean scrollTailBeforeWrap;
        final int lastSelectable;
        /** Lowest selectable item (items below it are disabled). */
        int firstSelectable = 1;
        /** Screen reads needed before a queued Up key takes effect (slow TUI redraw). */
        final int upReadsPerRender;
        /** Screen reads needed before a queued Down key takes effect (slow TUI redraw). */
        int downReadsPerRender = 1;
        int cursor;
        int top = 1;
        /** When true the menu disappears from the screen entirely. */
        boolean hidden;
        /** Question line shown above the options (used to simulate a different menu). */
        String question = "Switch between Claude models.";
        /** Prefix of the option labels (used to simulate a different menu with the same header). */
        String modelPrefix = "Model ";
        /** Render a separate scroll-preview row duplicating the bottom item. */
        boolean previewRow;
        /** Render labels without their description column (simulates a truncated reflow). */
        boolean truncateLabels;
        private boolean upPending;
        private int upReads;
        private boolean downPending;
        private int downReads;

        FakeMenu(int n, int window, boolean wraps, int cursor) {
            this(n, window, wraps, cursor, n, 1);
        }

        FakeMenu(int n, int window, boolean wraps, int cursor, int lastSelectable, int upReadsPerRender) {
            this.n = n;
            this.window = window;
            this.wraps = wraps;
            this.upWraps = wraps;
            this.cursor = cursor;
            this.lastSelectable = lastSelectable;
            this.upReadsPerRender = Math.max(1, upReadsPerRender);
            scroll();
        }

        void down() {
            if (downReadsPerRender <= 1) {
                applyDown();
            } else {
                downPending = true;
            }
        }

        private void applyDown() {
            if (cursor < lastSelectable) {
                cursor++;
            } else if (wraps) {
                if (scrollTailBeforeWrap && top + window - 1 < n) {
                    top++;
                    return;
                }
                cursor = 1;
            } else if (top + window - 1 < n) {
                // Disabled tail: the cursor cannot move, the window still scrolls one row.
                top++;
                return;
            }
            scroll();
        }

        void up() {
            if (upReadsPerRender <= 1) {
                applyUp();
            } else {
                upPending = true;
            }
        }

        private void applyUp() {
            if (cursor > firstSelectable) {
                cursor--;
            } else if (upWraps) {
                cursor = n;
            } else if (top > 1) {
                // Disabled head: the cursor cannot move, the window still scrolls up one row.
                top--;
                return;
            }
            scroll();
        }

        private void scroll() {
            if (cursor < top) top = cursor;
            if (cursor > top + window - 1) top = cursor - window + 1;
            if (top < 1) top = 1;
            int maxTop = Math.max(1, n - window + 1);
            if (top > maxTop) top = maxTop;
        }

        List<String> screen() {
            if (hidden) return List.of();
            if (downPending && ++downReads >= downReadsPerRender) {
                downPending = false;
                downReads = 0;
                applyDown();
            }
            if (upPending && ++upReads >= upReadsPerRender) {
                upPending = false;
                upReads = 0;
                applyUp();
            }
            List<String> l = new ArrayList<>();
            l.add("─".repeat(60));
            l.add("  Select model");
            l.add("  " + question);
            l.add("");
            int bottom = Math.min(n, top + window - 1);
            for (int i = top; i <= bottom; i++) {
                String glyph = i == cursor ? "❯" : (i == top && top > 1 ? "↑" : (i == bottom && bottom < n ? "↓" : " "));
                String label = modelPrefix + i
                        + (truncateLabels ? "" : "          Description " + i);
                l.add("  " + glyph + " " + i + ".  " + label);
            }
            if (previewRow && bottom > 1) {
                l.add("  ↓ " + bottom + ".  " + modelPrefix + bottom);
            }
            if (bottom < n) l.add("     … +" + (n - bottom) + " models");
            l.add("");
            l.add("  Enter to set as default · s to use this session only · Esc to cancel");
            return l;
        }
    }

    private static ChoiceMenuModel enumerate(FakeMenu m, int[] keyCount) throws Exception {
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() { m.down(); keyCount[0]++; }
            public void up() { m.up(); keyCount[0]++; }
        }, ms -> { }, 0);
        return e.enumerate(initial);
    }

    @Test
    void wrappingMenuIsEnumeratedAndCursorRestored() throws Exception {
        FakeMenu m = new FakeMenu(12, 3, true, 5);
        int[] keys = {0};
        ChoiceMenuModel full = enumerate(m, keys);
        assertEquals(12, full.options().size());
        assertEquals("1", full.options().get(0).response());
        assertEquals("12", full.options().get(11).response());
        assertEquals(5, m.cursor, "cursor must be back on the starting item");
        assertEquals(12, keys[0], "one full cycle");
        assertEquals(5, full.cursorNumber());
        assertEquals(4, full.defaultOptionIndex());
        assertTrue(full.scrollable());
    }

    @Test
    void nonWrappingMenuIsEnumeratedAndCursorRestored() throws Exception {
        FakeMenu m = new FakeMenu(12, 3, false, 6);
        ChoiceMenuModel full = enumerate(m, new int[]{0});
        assertEquals(12, full.options().size());
        assertEquals(6, m.cursor);
    }

    @Test
    void cursorAtLastItemWraps() throws Exception {
        FakeMenu m = new FakeMenu(12, 4, true, 12);
        ChoiceMenuModel full = enumerate(m, new int[]{0});
        assertEquals(12, full.options().size());
        assertEquals(12, m.cursor);
    }

    /**
     * Reproduces the GrandOrgue session: a 17-item /model menu with 10 visible items,
     * the current (custom) model at item 14, items 16-17 disabled so Down stops at 15
     * while the window keeps scrolling, and a slow TUI redraw for Up keys. The hidden
     * top items (1-4) must still be collected and the cursor restored.
     */
    @Test
    void disabledTailAndSlowRedrawDoNotCutOffHiddenTopItems() throws Exception {
        FakeMenu m = new FakeMenu(17, 10, false, 14, 15, 2);
        int[] keys = {0};
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());
        assertEquals(14, initial.cursorNumber());
        assertEquals(10, initial.options().size());
        assertEquals("5", initial.options().get(0).response());

        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() { m.down(); keys[0]++; }
            public void up() { m.up(); keys[0]++; }
        }, ms -> { }, 0);
        ChoiceMenuModel full = e.enumerate(initial);

        assertEquals(17, full.options().size(), "all 17 models must be collected");
        assertEquals("1", full.options().get(0).response());
        assertEquals("17", full.options().get(16).response());
        assertEquals(14, full.cursorNumber());
        assertEquals(14, m.cursor, "cursor must be back on the starting item");
        assertTrue(keys[0] < 100, "key presses must be bounded, got " + keys[0]);
    }

    @Test
    void wrapAfterDisabledTailScrollIsAccepted() throws Exception {
        FakeMenu m = new FakeMenu(17, 5, true, 14, 15, 1);
        m.scrollTailBeforeWrap = true;
        ChoiceMenuModel full = enumerate(m, new int[]{0});
        assertEquals(17, full.options().size());
        assertEquals("1", full.options().get(0).response());
        assertEquals("17", full.options().get(16).response());
        assertEquals(14, full.cursorNumber());
        assertEquals(14, m.cursor);
    }

    @Test
    void wrapAcrossIndicatorQuestionChangeIsAccepted() throws Exception {
        FakeMenu m = new FakeMenu(17, 5, true, 14, 15, 1);
        m.scrollTailBeforeWrap = true;
        m.question = "↑ hidden 1";
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());

        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() {
                m.down();
                boolean wrapped = m.cursor == 1 && m.top == 1;
                m.question = wrapped ? "↓ hidden 0" : "↑ hidden " + m.top;
            }
            public void up() {
                m.up();
                m.question = "↑ hidden " + m.top;
            }
        }, ms -> { }, 0);
        ChoiceMenuModel full = e.enumerate(initial);
        assertEquals(17, full.options().size());
        assertEquals(14, full.cursorNumber());
        assertEquals(14, m.cursor);
    }

    @Test
    void foreignWrapWithNonIndicatorQuestionIsNotMerged() throws Exception {
        FakeMenu m = new FakeMenu(12, 3, true, 12, 12, 1);
        m.question = "↑ hidden 12";
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());

        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() {
                m.down();
                m.question = "Do you want to proceed?";
            }
            public void up() {
                m.up();
                m.question = "Do you want to proceed?";
            }
        }, ms -> { }, 0);
        ChoiceMenuModel result = e.enumerate(initial);
        assertEquals(initial.options(), result.options(),
                "a foreign wrapper with a non-indicator question must not be merged");
        assertEquals(12, result.cursorNumber());
    }

    @Test
    void truncatedFrameDoesNotOverwriteFullerOptionLabels() throws Exception {
        FakeMenu m = new FakeMenu(8, 3, true, 2);
        ChoiceMenuModel full = enumerate(m, new int[]{0});
        // Sanity: first enumeration collects complete labels.
        for (ChoiceMenuModel.Option o : full.options()) {
            assertTrue(o.display().contains("Description"), "full label expected: " + o.display());
        }

        FakeMenu t = new FakeMenu(8, 3, true, 2);
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(t.screen()).orElseThrow();
        MenuEnumerator e = new MenuEnumerator(det, t::screen, new MenuEnumerator.Keys() {
            public void down() {
                t.down();
                if (t.cursor == 1) t.truncateLabels = true;
            }
            public void up() { t.up(); }
        }, ms -> { }, 0);
        ChoiceMenuModel result = e.enumerate(initial);
        for (ChoiceMenuModel.Option o : result.options()) {
            assertTrue(o.display().contains("Description"),
                    "a later truncated frame must not replace a fuller label: " + o.display());
        }
    }

    @Test
    void scrollPreviewRowDoesNotBreakEnumeration() throws Exception {
        FakeMenu m = new FakeMenu(17, 10, false, 14, 15, 2);
        m.previewRow = true;
        ChoiceMenuModel full = enumerate(m, new int[]{0});
        assertEquals(17, full.options().size());
        assertEquals("1", full.options().get(0).response());
        assertEquals("17", full.options().get(16).response());
        assertEquals(14, full.cursorNumber());
        assertEquals(14, m.cursor);
    }

    @Test
    void disabledHeadIsCollectedByUpPass() throws Exception {
        FakeMenu m = new FakeMenu(12, 3, false, 8, 12, 1);
        m.firstSelectable = 3;
        ChoiceMenuModel full = enumerate(m, new int[]{0});
        assertEquals(12, full.options().size());
        assertEquals("1", full.options().get(0).response());
        assertEquals("12", full.options().get(11).response());
        assertEquals(8, full.cursorNumber());
        assertEquals(8, m.cursor);
    }

    @Test
    void slowDownRedrawDoesNotCutOffHiddenTopItems() throws Exception {
        FakeMenu m = new FakeMenu(17, 10, false, 14, 15, 1);
        m.downReadsPerRender = 2;
        int[] keys = {0};
        ChoiceMenuModel full = enumerate(m, keys);
        assertEquals(17, full.options().size());
        assertEquals("1", full.options().get(0).response());
        assertEquals("17", full.options().get(16).response());
        assertEquals(14, full.cursorNumber());
        assertEquals(14, m.cursor);
    }

    @Test
    void redrawSlowerThanReadRetriesIsCaughtByVerificationRead() throws Exception {
        // The Up key takes 13 screen reads to take effect while readWindowAfter
        // tries 12 before giving up; the extra verification read must pick it up
        // instead of ending the walk prematurely.
        FakeMenu m = new FakeMenu(17, 10, false, 14, 15, 13);
        ChoiceMenuModel full = enumerate(m, new int[]{0});
        assertEquals(17, full.options().size());
        assertEquals("1", full.options().get(0).response());
        assertEquals("17", full.options().get(16).response());
        assertEquals(14, full.cursorNumber());
        assertEquals(14, m.cursor);
    }

    @Test
    void deadlineCutsWalkAndReportsTruthfulCursor() throws Exception {
        FakeMenu m = new FakeMenu(12, 3, false, 5);
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());

        int[] downKeys = {0};
        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() throws InterruptedException {
                if (++downKeys[0] == 2) Thread.sleep(700);
                m.down();
            }
            public void up() { m.up(); }
        }, ms -> { }, 0, 500);
        ChoiceMenuModel result = e.enumerate(initial);
        assertEquals(6, result.cursorNumber(), "the last observed cursor must be reported");
        assertEquals(4, result.options().size(), "windows read before the deadline are kept");
    }

    @Test
    void cursorReportedTruthfullyWhenRestoreAborts() throws Exception {
        FakeMenu m = new FakeMenu(8, 3, false, 5);
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());

        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() throws java.io.IOException {
                // Only the restore pass presses Down from item 1.
                if (m.cursor == 1) m.hidden = true;
                m.down();
            }
            public void up() { m.up(); }
        }, ms -> { }, 0);
        ChoiceMenuModel result = e.enumerate(initial);
        assertEquals(1, result.cursorNumber(),
                "when restoring the start item fails, the cursor actually shown must be reported");
        assertEquals(0, result.defaultOptionIndex());
        assertEquals(8, result.options().size());
    }

    @Test
    void headerToIndicatorQuestionChangeDoesNotAbortEnumeration() throws Exception {
        FakeMenu m = new FakeMenu(8, 3, false, 2);
        m.question = "Switch between Claude models.";
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());

        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() { m.down(); m.question = "↑ hidden " + (m.top + 30); }
            public void up() { m.up(); m.question = "↑ hidden " + (m.top + 40); }
        }, ms -> { }, 0);
        ChoiceMenuModel result = e.enumerate(initial);
        assertEquals(8, result.options().size());
        assertEquals(2, result.cursorNumber());
        assertEquals(2, m.cursor);
    }

    @Test
    void scrollIndicatorQuestionChangesDoNotAbortEnumeration() throws Exception {
        FakeMenu m = new FakeMenu(8, 3, false, 2);
        m.question = "↑ hidden 1";
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());

        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() { m.down(); m.question = "↑ hidden " + (m.top + 10); }
            public void up() { m.up(); m.question = "↑ hidden " + (m.top + 20); }
        }, ms -> { }, 0);
        ChoiceMenuModel result = e.enumerate(initial);
        assertEquals(8, result.options().size());
        assertEquals(2, result.cursorNumber());
        assertEquals(2, m.cursor);
    }

    @Test
    void upWalkStopsWhenAWindowRepeats() throws Exception {
        FakeMenu m = new FakeMenu(8, 3, false, 2);
        m.upWraps = true;
        ChoiceMenuModel full = enumerate(m, new int[]{0});
        assertEquals(8, full.options().size());
        assertEquals("1", full.options().get(0).response());
        assertEquals("8", full.options().get(7).response());
        assertEquals(2, m.cursor);
    }

    @Test
    void menuDisappearingMidWalkKeepsInitialWindow() throws Exception {
        FakeMenu m = new FakeMenu(8, 3, true, 2);
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());

        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() { m.down(); m.hidden = true; }
            public void up() { m.up(); m.hidden = true; }
        }, ms -> { }, 0);
        ChoiceMenuModel result = e.enumerate(initial);
        assertEquals(initial.options(), result.options(),
                "when no key produced a readable window, the initial window is returned");
    }

    @Test
    void menuDisappearingMidWalkKeepsCollectedItemsAndLastCursor() throws Exception {
        FakeMenu m = new FakeMenu(8, 3, true, 2);
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());

        int[] downKeys = {0};
        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() {
                m.down();
                if (++downKeys[0] == 3) m.hidden = true;
            }
            public void up() { m.up(); }
        }, ms -> { }, 0);
        ChoiceMenuModel result = e.enumerate(initial);
        assertEquals(4, result.options().size(), "windows read before the menu vanished are kept");
        assertEquals(4, result.cursorNumber(), "the last observed cursor must be reported");
    }

    @Test
    void toScreenLinesPreservesMenuNumbersForScrolledWindow() {
        List<ChoiceMenuModel.Option> options = new ArrayList<>();
        for (int i = 5; i <= 17; i++) {
            options.add(new ChoiceMenuModel.Option(
                    "Opus " + i + "          Description " + i, String.valueOf(i)));
        }
        ChoiceMenuModel menu = new ChoiceMenuModel(
                "Switch between Claude models.", options, 4, true, 14);
        List<String> lines = MenuEnumerator.toScreenLines(menu);
        ModelMenuParser.ModelDiscovery result = new ModelMenuParser().parse(lines);

        List<Integer> expectedNumbers = new ArrayList<>();
        for (int i = 5; i <= 17; i++) expectedNumbers.add(i);
        assertEquals(expectedNumbers, result.menuNumbers());
        assertEquals(13, result.models().size());
        assertEquals("Opus 5", result.models().get(0));
        assertEquals("Opus 17", result.models().get(12));
    }

    @Test
    void sameQuestionWithDifferentOptionLabelsIsNotMerged() throws Exception {
        FakeMenu m = new FakeMenu(8, 3, true, 2);
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());

        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() { m.down(); m.modelPrefix = "Other "; }
            public void up() { m.up(); m.modelPrefix = "Other "; }
        }, ms -> { }, 0);
        ChoiceMenuModel result = e.enumerate(initial);
        assertEquals(initial.options(), result.options(),
                "different options under the same question must not be merged");
    }

    @Test
    void differentMenuShownMidWalkIsNotMerged() throws Exception {
        FakeMenu m = new FakeMenu(8, 3, true, 2);
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertTrue(initial.scrollable());

        MenuEnumerator e = new MenuEnumerator(det, m::screen, new MenuEnumerator.Keys() {
            public void down() { m.down(); m.question = "Another prompt"; }
            public void up() { m.up(); m.question = "Another prompt"; }
        }, ms -> { }, 0);
        ChoiceMenuModel result = e.enumerate(initial);
        assertEquals(initial.options(), result.options(),
                "options of a different prompt must not be merged into the menu");
    }

    @Test
    void shortMenuIsReturnedUnchanged() throws Exception {
        FakeMenu m = new FakeMenu(3, 5, true, 2);
        ScreenContentDetector det = new ScreenContentDetector();
        ChoiceMenuModel initial = det.detectChoiceMenu(m.screen()).orElseThrow();
        assertFalse(initial.scrollable());
        int[] keys = {0};
        assertEquals(initial.options(), enumerate(m, keys).options());
        assertEquals(0, keys[0]);
    }

    @Test
    void screenLinesAreParsedByModelMenuParser() {
        ChoiceMenuModel menu = new ChoiceMenuModel("t", List.of(
                new ChoiceMenuModel.Option("Opus 5.5                 For complex work", "9"),
                new ChoiceMenuModel.Option("Fable 5.1                For toughest", "10")), 1, true, 10);
        List<String> lines = MenuEnumerator.toScreenLines(menu);
        assertEquals("❯ 10.  Fable 5.1                For toughest", lines.get(1));
        assertEquals(List.of("Opus 5.5", "Fable 5.1"), new ModelMenuParser().parse(lines).models());
    }
}

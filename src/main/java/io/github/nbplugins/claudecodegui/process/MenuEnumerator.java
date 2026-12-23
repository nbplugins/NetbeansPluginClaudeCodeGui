package io.github.nbplugins.claudecodegui.process;

import io.github.nbplugins.claudecodegui.model.ChoiceMenuModel;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Collects the full item list of a scrolling numbered menu (e.g. {@code /model}) by moving
 * Claude's cursor with the arrow keys and merging every window it shows.
 *
 * <p>Claude draws only as many items as fit the terminal. The cursor is moved down one
 * key press at a time, merging every window whose visible items or cursor position has
 * changed, until the menu stops reacting to further Down presses (the bottom edge, or a
 * tail of disabled entries that the cursor cannot move onto) or a window repeats
 * (wrap-around). If the Down pass did not wrap, an Up pass walks the cursor the other way
 * until the menu stops changing (the top edge) or a window repeats. This way items hidden
 * both below and above the initial window are collected regardless of whether the cursor
 * is able to wrap.
 *
 * <p>Every key press waits for the screen to actually change (up to
 * {@value #READ_RETRIES} reads) before deciding that the key had no effect — a busy TUI
 * may render the menu with a delay, and a stale frame must not be mistaken for the end of
 * the list. A menu whose question line is a scroll indicator is recognised across
 * indicator changes. The cursor is then restored to the item it started on (bounded, best
 * effort), and the whole walk is capped by {@value #MAX_ENUMERATION_MS} ms so the hidden
 * choice UI cannot be blocked indefinitely.
 */
public final class MenuEnumerator {

    private static final Logger LOG = Logger.getLogger(MenuEnumerator.class.getName());

    /** Upper bound on key presses per pass, so a misbehaving menu can never loop forever. */
    static final int MAX_STEPS = 300;
    /** Wall-clock bound on one enumeration; the choice UI is hidden while it runs. */
    public static final long MAX_ENUMERATION_MS = 15_000L;
    private static final int READ_RETRIES = 12;

    /** Sends cursor-movement keys to Claude. */
    public interface Keys {
        void down() throws IOException, InterruptedException;
        void up() throws IOException, InterruptedException;
    }

    /** Pause between a key press and reading the screen. */
    public interface Pause {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * Snapshot of the visible menu window: the cursor item number and the ordered list
     * of the visible option numbers. Two readings with the same snapshot mean the key
     * press did not change the menu.
     */
    private record WindowState(int cursor, List<Integer> numbers) {
        static WindowState of(ChoiceMenuModel menu) {
            List<Integer> numbers = new ArrayList<>();
            for (ChoiceMenuModel.Option o : menu.options()) {
                try {
                    numbers.add(Integer.parseInt(o.response()));
                } catch (NumberFormatException ignored) {
                    // not a numbered item
                }
            }
            return new WindowState(menu.cursorNumber(), numbers);
        }
    }

    private final ScreenContentDetector detector;
    private final Supplier<List<String>> screen;
    private final Keys keys;
    private final Pause pause;
    private final long settleMs;
    private final long maxDurationMs;
    private final BooleanSupplier abortRequested;

    /**
     * Creates an enumerator.
     *
     * @param detector detector used to parse each window
     * @param screen   supplies the current screen lines
     * @param keys     sends arrow keys
     * @param pause    sleeps for the given time (injectable for tests)
     * @param settleMs time to wait after a key press before reading the screen
     */
    public MenuEnumerator(ScreenContentDetector detector, Supplier<List<String>> screen,
                          Keys keys, Pause pause, long settleMs) {
        this(detector, screen, keys, pause, settleMs, MAX_ENUMERATION_MS);
    }

    /** Package-private constructor with a custom time budget (for tests). */
    MenuEnumerator(ScreenContentDetector detector, Supplier<List<String>> screen,
                   Keys keys, Pause pause, long settleMs, long maxDurationMs) {
        this(detector, screen, keys, pause, settleMs, maxDurationMs, () -> false);
    }

    public MenuEnumerator(ScreenContentDetector detector, Supplier<List<String>> screen,
                          Keys keys, Pause pause, long settleMs, long maxDurationMs,
                          BooleanSupplier abortRequested) {
        this.detector = detector;
        this.screen = screen;
        this.keys = keys;
        this.pause = pause;
        this.settleMs = settleMs;
        this.maxDurationMs = maxDurationMs;
        this.abortRequested = abortRequested;
    }

    /**
     * Returns the complete menu for a scrollable {@code initial} window, with the cursor
     * restored onto the item it was on. A menu that is not scrollable, or whose cursor
     * cannot be tracked, is returned unchanged.
     *
     * @param initial the window currently shown on screen
     * @return the merged menu
     * @throws IOException          if a key cannot be written
     * @throws InterruptedException if the thread is interrupted
     */
    public ChoiceMenuModel enumerate(ChoiceMenuModel initial) throws IOException, InterruptedException {
        int start = initial.cursorNumber();
        if (!initial.scrollable() || start <= 0 || abortRequested.getAsBoolean()) return initial;

        TreeMap<Integer, ChoiceMenuModel.Option> byNumber = new TreeMap<>();
        merge(byNumber, initial);

        String expectedText = initial.text();
        ChoiceMenuModel current = initial;
        WindowState state = WindowState.of(initial);
        long deadlineNanos = System.nanoTime() + maxDurationMs * 1_000_000L;

        // 1. Walk down until the menu stops changing (bottom edge or disabled tail) or a
        //    window repeats (wrap-around).
        Set<WindowState> downSeen = new HashSet<>();
        downSeen.add(state);
        boolean wrapped = false;
        int downSteps = 0;
        while (downSteps++ < MAX_STEPS && !pastDeadline(deadlineNanos)
                && !abortRequested.getAsBoolean()) {
            keys.down();
            ChoiceMenuModel next = readWindowAfter(state, expectedText, byNumber, deadlineNanos);
            if (next == null) return menuLost(initial, byNumber, current);
            merge(byNumber, next);
            WindowState nextState = WindowState.of(next);
            if (nextState.equals(state)) break;
            current = next;
            state = nextState;
            if (!downSeen.add(state)) {
                wrapped = true;
                break;
            }
        }

        // 2. Walk up until the menu stops changing (top edge) or a window repeats.
        //    Skipped if the Down pass wrapped around: every item was already seen.
        if (!wrapped && !pastDeadline(deadlineNanos)
                && !abortRequested.getAsBoolean()) {
            Set<WindowState> upSeen = new HashSet<>();
            upSeen.add(state);
            int upSteps = 0;
            while (upSteps++ < MAX_STEPS && !pastDeadline(deadlineNanos)
                    && !abortRequested.getAsBoolean()) {
                keys.up();
                ChoiceMenuModel next = readWindowAfter(state, expectedText, byNumber, deadlineNanos);
                if (next == null) return menuLost(initial, byNumber, current);
                merge(byNumber, next);
                WindowState nextState = WindowState.of(next);
                if (nextState.equals(state)) break;
                current = next;
                state = nextState;
                if (!upSeen.add(state)) break;
            }
        }

        // 3. Restore the cursor to the item it started on (bounded best effort).
        current = restoreCursor(current, state, start, byNumber, expectedText, deadlineNanos);

        // Report the cursor position actually reached: if restoring failed, the menu
        // is still showing a different item and later arrow navigation must start from it.
        int actualCursor = current.cursorNumber() > 0 ? current.cursorNumber() : start;
        return finish(initial, byNumber, actualCursor);
    }

    /**
     * Reads the menu window after a key press, waiting until the detected window differs
     * from {@code prevState}. A stale frame (the TUI has not redrawn yet) is simply read
     * again; after {@value #READ_RETRIES} unchanged readings the window is returned as is,
     * so the caller can tell that the key had no effect. A window with different question
     * text is accepted only as a header/scroll-indicator change of the same menu,
     * confirmed by options it shares with the items already collected. A different prompt
     * shown after the /model menu is dismissed is never merged into its option list.
     * Returns {@code null} if the menu is no longer visible.
     */
    private ChoiceMenuModel readWindowAfter(WindowState prevState, String expectedText,
                                            TreeMap<Integer, ChoiceMenuModel.Option> known,
                                            long deadlineNanos)
            throws InterruptedException {
        ChoiceMenuModel lastValid = null;
        for (int i = 0; i < READ_RETRIES && !pastDeadline(deadlineNanos)
                && !abortRequested.getAsBoolean(); i++) {
            pause.sleep(settleMs);
            Optional<ChoiceMenuModel> m = detector.detectChoiceMenu(screen.get());
            if (m.isPresent() && m.get().cursorNumber() > 0
                    && isSameMenuWindow(m.get(), expectedText, prevState, known)) {
                if (!WindowState.of(m.get()).equals(prevState)) return m.get();
                lastValid = m.get();
            }
        }
        if (lastValid != null) {
            if (pastDeadline(deadlineNanos) || abortRequested.getAsBoolean()) return lastValid;
            // The key may have hit the edge, or the TUI redraw may just be slower than the
            // normal read budget. Give it one longer chance before treating the edge as final.
            pause.sleep(settleMs * 3);
            Optional<ChoiceMenuModel> late = detector.detectChoiceMenu(screen.get());
            if (late.isPresent() && late.get().cursorNumber() > 0
                    && isSameMenuWindow(late.get(), expectedText, prevState, known)
                    && !WindowState.of(late.get()).equals(prevState)) {
                return late.get();
            }
            LOG.fine("[MenuEnumerator] menu did not change after " + READ_RETRIES
                    + " reads; treating the key as having no effect (cursor="
                    + prevState.cursor() + ")");
            return lastValid;
        }
        LOG.fine("[MenuEnumerator] menu not readable, giving up");
        return null;
    }

    /**
     * Whether {@code window} shows the same menu as {@code expectedText} and the items
     * collected so far. The question text must match (or be a scroll indicator), and the
     * window's visible options must overlap the collected items with identical labels.
     * The only exception is a wrap from the last item to the first, where the windows are
     * disjoint by design.
     */
    private static boolean isSameMenuWindow(ChoiceMenuModel window, String expectedText,
                                            WindowState prevState,
                                            TreeMap<Integer, ChoiceMenuModel.Option> known) {
        boolean sameText = Objects.equals(expectedText, window.text());
        boolean bothIndicators = isScrollIndicator(expectedText)
                && isScrollIndicator(window.text());
        if (!sameText && !bothIndicators
                && !isScrollIndicator(expectedText) && !isScrollIndicator(window.text())) {
            return false;
        }
        if (optionsOverlapKnown(window.options(), known)) return true;
        // A disjoint wrap is trusted only when the question lines still agree
        // (same text or both scroll indicators), not across a header/indicator mix.
        if (!sameText && !bothIndicators) return false;
        int prevCursor = prevState.cursor();
        int nextCursor = window.cursorNumber();
        List<ChoiceMenuModel.Option> options = window.options();
        return prevCursor > 1 && nextCursor == 1 && !options.isEmpty()
                && "1".equals(options.get(0).response());
    }

    private static boolean optionsOverlapKnown(List<ChoiceMenuModel.Option> options,
                                               TreeMap<Integer, ChoiceMenuModel.Option> known) {
        boolean overlap = false;
        for (ChoiceMenuModel.Option o : options) {
            int number;
            try {
                number = Integer.parseInt(o.response());
            } catch (NumberFormatException ignored) {
                continue;
            }
            ChoiceMenuModel.Option prev = known.get(number);
            if (prev == null) continue;
            if (!displayMatches(prev.display(), o.display())) return false;
            overlap = true;
        }
        return overlap;
    }

    /** Whether two labels identify the same row; reflow truncation keeps a prefix. */
    private static boolean displayMatches(String a, String b) {
        if (a == null || b == null) return Objects.equals(a, b);
        if (a.equals(b)) return true;
        if (Math.min(a.length(), b.length()) < 6) return false;
        if (a.startsWith(b)) return a.charAt(b.length()) != '.';
        if (b.startsWith(a)) return b.charAt(a.length()) != '.';
        return false;
    }

    private static boolean isScrollIndicator(String text) {
        return text != null && (text.startsWith("↑") || text.startsWith("↓"));
    }

    /**
     * Logs and returns the items collected so far when the menu disappears mid-enumeration,
     * with the last cursor position actually observed (the PTY cursor may already have moved
     * from {@code initial}'s position before the menu vanished).
     */
    private static ChoiceMenuModel menuLost(ChoiceMenuModel initial,
                                            TreeMap<Integer, ChoiceMenuModel.Option> byNumber,
                                            ChoiceMenuModel current) {
        LOG.fine("[MenuEnumerator] menu disappeared while enumerating, keeping collected items");
        int cursor = current.cursorNumber() > 0
                ? current.cursorNumber() : initial.cursorNumber();
        return finish(initial, byNumber, cursor);
    }

    private ChoiceMenuModel restoreCursor(ChoiceMenuModel current, WindowState state, int start,
                                          TreeMap<Integer, ChoiceMenuModel.Option> byNumber,
                                          String expectedText, long deadlineNanos)
            throws IOException, InterruptedException {
        Set<Integer> tried = new HashSet<>();
        int budget = Math.max(byNumber.size(), 1) + 4;
        while (budget-- > 0 && !pastDeadline(deadlineNanos)
                && !abortRequested.getAsBoolean()) {
            int cur = current.cursorNumber();
            if (cur == start || cur <= 0) return current;
            if (!tried.add(cur)) return current; // cursor oscillates (start item not reachable)
            if (cur > start) {
                keys.up();
            } else {
                keys.down();
            }
            ChoiceMenuModel next = readWindowAfter(state, expectedText, byNumber, deadlineNanos);
            if (next == null) return current;
            merge(byNumber, next);
            WindowState nextState = WindowState.of(next);
            if (nextState.equals(state)) return current; // key had no effect
            current = next;
            state = nextState;
        }
        return current;
    }

    private static boolean pastDeadline(long deadlineNanos) {
        return System.nanoTime() >= deadlineNanos;
    }

    private static void merge(TreeMap<Integer, ChoiceMenuModel.Option> byNumber, ChoiceMenuModel window) {
        for (ChoiceMenuModel.Option o : window.options()) {
            int number;
            try {
                number = Integer.parseInt(o.response());
            } catch (NumberFormatException ignored) {
                continue; // not a numbered item
            }
            ChoiceMenuModel.Option prev = byNumber.get(number);
            if (prev != null && prev.display() != null && o.display() != null
                    && o.display().length() < prev.display().length()) {
                continue; // keep the fuller label over a transient truncated frame
            }
            byNumber.put(number, o);
        }
    }

    private static ChoiceMenuModel finish(ChoiceMenuModel initial,
                                          TreeMap<Integer, ChoiceMenuModel.Option> byNumber,
                                          int cursor) {
        List<ChoiceMenuModel.Option> options = new ArrayList<>(byNumber.values());
        int idx = 0;
        for (int i = 0; i < options.size(); i++) {
            if (options.get(i).response().equals(String.valueOf(cursor))) idx = i;
        }
        LOG.fine("[MenuEnumerator] enumerated " + options.size() + " items, cursor=" + cursor);
        return new ChoiceMenuModel(initial.text(), options, idx, true, cursor);
    }

    /**
     * Renders a numbered menu as screen lines ({@code ❯ 3.  Sonnet 5.5 …}), so line-based
     * parsers such as {@link ModelMenuParser} can read the merged list.
     *
     * @param menu the menu
     * @return one line per option
     */
    public static List<String> toScreenLines(ChoiceMenuModel menu) {
        List<String> lines = new ArrayList<>();
        for (ChoiceMenuModel.Option o : menu.options()) {
            boolean cursor = o.response().equals(String.valueOf(menu.cursorNumber()));
            lines.add((cursor ? "❯ " : "  ") + o.response() + ".  " + o.display());
        }
        return lines;
    }
}

"""
Probe: how arrow keys navigate a scrolling /model menu in Claude Code 2.1.x.

Reproduces the GrandOrgue session shape: a long scrolling /model menu
(the production case had 17 items with 10 visible, the current custom model
at item 14, and unsupported/disabled entries in the tail) opened in a
terminal where only a subset of the items fits.

Observations to verify:
  A. Pressing Down past item 14 lands on 15 and then stops moving the cursor
     while the window may keep scrolling (items 16+ are unsupported).
  B. Pressing Up walks the cursor back through the items; does the window
     scroll up to item 1 and does navigation wrap?
  C. How long after a key press does the screen change (settle-time hints)?

The script prints the cursor / window sequence for Down and Up presses and
then checks that repeated Up reaches item 1.
"""

import os
import re
import shutil
import sys
import tempfile
import time

import pexpect

CLAUDE = os.environ.get('CLAUDE_BIN', '/usr/local/bin/claude')
ROWS, COLS = 24, 100
DOWN, UP, ESC = '\x1b[B', '\x1b[A', '\x1b'
CUSTOM_MODEL = os.environ.get('MODEL', 'deepseek-v4.1-flash')

CURSOR_RE = re.compile(r'^\s*[❯▶>]\s*(\d+)\.\s+(.*)$')
OPTION_RE = re.compile(r'^\s*[❯▶>↑↓]?\s*(\d+)\.\s+(.*)$')


class Screen:
    """Minimal ANSI terminal emulator (enough for Ink's cursor-addressed redraws)."""

    def __init__(self, rows, cols):
        self.rows = rows
        self.cols = cols
        self.grid = [[' '] * cols for _ in range(rows)]
        self.r = 0
        self.c = 0

    def _scroll(self):
        self.grid.pop(0)
        self.grid.append([' '] * self.cols)

    def _put(self, ch):
        if self.c >= self.cols:
            self.c = 0
            self.r += 1
            if self.r >= self.rows:
                self.r = self.rows - 1
                self._scroll()
        self.grid[self.r][self.c] = ch
        self.c += 1

    def feed(self, data):
        i = 0
        n = len(data)
        while i < n:
            ch = data[i]
            if ch == '\x1b':
                osc = re.match(r'\x1b\].*?(?:\x07|\x1b\\)', data[i:], re.S)
                if osc:
                    i += osc.end()
                    continue
                m = re.match(r'\x1b\[([0-9;?]*)([A-Za-z])', data[i:])
                if not m:
                    i += 1
                    continue
                params, cmd = m.group(1), m.group(2)
                if '?' not in params and '>' not in params and '<' not in params:
                    nums = [int(x) if x.isdigit() else 0 for x in params.split(';')] if params else []
                    p0 = nums[0] if nums else 0
                    if cmd == 'A':
                        self.r = max(0, self.r - max(p0, 1))
                    elif cmd == 'B':
                        self.r = min(self.rows - 1, self.r + max(p0, 1))
                    elif cmd == 'C':
                        self.c = min(self.cols - 1, self.c + max(p0, 1))
                    elif cmd == 'D':
                        self.c = max(0, self.c - max(p0, 1))
                    elif cmd == 'G':
                        self.c = max(0, (p0 or 1) - 1)
                    elif cmd == 'd':
                        self.r = max(0, (p0 or 1) - 1)
                    elif cmd == 'H':
                        self.r = max(0, (nums[0] if nums else 1) - 1)
                        self.c = max(0, (nums[1] if len(nums) > 1 else 1) - 1)
                    elif cmd == 'K':
                        for j in range(self.c, self.cols):
                            self.grid[self.r][j] = ' '
                    elif cmd == 'J':
                        for rr in range(self.r, self.rows):
                            self.grid[rr] = [' '] * self.cols
                i += m.end()
                continue
            if ch == '\r':
                self.c = 0
            elif ch == '\n':
                self.r += 1
                if self.r >= self.rows:
                    self.r = self.rows - 1
                    self._scroll()
            elif ch >= ' ':
                self._put(ch)
            i += 1

    def lines(self):
        return [''.join(row).rstrip() for row in self.grid]


def pump(child, screen, secs=0.3):
    end = time.time() + secs
    while time.time() < end:
        try:
            data = child.read_nonblocking(65536, timeout=0.05)
            if data:
                screen.feed(data)
        except pexpect.TIMEOUT:
            pass
        except pexpect.EOF:
            break


def parse_menu(screen):
    """Returns (cursor_number, tuple(numbers), top_number, bottom_number)."""
    cursor = None
    nums = []
    for line in screen.lines():
        m = CURSOR_RE.match(line)
        if m:
            cursor = int(m.group(1))
        m2 = OPTION_RE.match(line.strip())
        if m2:
            nums.append(int(m2.group(1)))
    return cursor, tuple(nums), (nums[0] if nums else None), (nums[-1] if nums else None)


def dump_window(title, screen):
    print(f'--- {title} ---')
    for line in screen.lines():
        if line.strip():
            print(line)


def main():
    env = dict(os.environ)
    for key in ('CLAUDECODE', 'CLAUDE_CODE_ENTRYPOINT', 'CLAUDE_CODE_CHILD_SESSION',
                'CLAUDE_CODE_SESSION_ID', 'CLAUDE_CODE_SESSION_ATTENDED'):
        env.pop(key, None)
    env['TERM'] = 'xterm-256color'

    args = []
    if CUSTOM_MODEL:
        args += ['--model', CUSTOM_MODEL]

    cwd = tempfile.mkdtemp(prefix='claude-model-probe-')
    child = pexpect.spawn(CLAUDE, args, cwd=cwd, dimensions=(ROWS, COLS),
                          encoding='utf-8', codec_errors='replace', env=env)
    screen = Screen(ROWS, COLS)
    try:
        pump(child, screen, 12)
        # wait for prompt
        deadline = time.time() + 20
        while time.time() < deadline:
            pump(child, screen, 0.5)
            if any('❯' in l for l in screen.lines()):
                break
        time.sleep(1.0)

        # open /model: type, dismiss autocomplete, Enter
        child.send('/model')
        pump(child, screen, 0.3)
        child.send(ESC)
        pump(child, screen, 0.3)
        child.send('\r')
        pump(child, screen, 1.5)

        cursor, nums, top, bottom = parse_menu(screen)
        dump_window('menu opened', screen)
        if not nums:
            print('FAIL: /model menu not detected')
            return 1
        print(f'initial: cursor={cursor} window={nums[0]}..{nums[-1]}')

        seen = set(nums)
        down_seq = [cursor]
        for i in range(20):
            child.send(DOWN)
            pump(child, screen, 0.35)
            cursor, nums, top, bottom = parse_menu(screen)
            down_seq.append((cursor, top, bottom))
            if nums:
                seen.update(nums)
        print('down sequence (cursor, top, bottom):', down_seq)
        dump_window('after 20 Down', screen)

        up_seq = [cursor]
        for i in range(25):
            child.send(UP)
            pump(child, screen, 0.35)
            cursor, nums, top, bottom = parse_menu(screen)
            up_seq.append((cursor, top, bottom))
            if nums:
                seen.update(nums)
        print('up sequence (cursor, top, bottom):', up_seq)
        dump_window('after 25 Up', screen)

        all_nums = sorted(seen)
        print('collected item numbers:', all_nums)
        reached_top = any(s[1] == 1 for s in up_seq if isinstance(s, tuple))
        contiguous = bool(all_nums) and all_nums == list(range(1, all_nums[-1] + 1))
        print(f'RESULT: reached_item_1={reached_top} contiguous={contiguous} numbers={all_nums}')

        child.send(ESC)
        pump(child, screen, 0.5)
        return 0 if reached_top and contiguous else 1
    finally:
        child.close(force=True)
        shutil.rmtree(cwd, ignore_errors=True)


if __name__ == '__main__':
    sys.exit(main())

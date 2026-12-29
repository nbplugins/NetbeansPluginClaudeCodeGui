"""
Issue #208: how does claude redraw an AskUserQuestion dialog when the PTY height changes?

The plugin shrinks the terminal (56 -> 49 rows) when it shows the choice panel.
This test does the same and reports, for every output chunk after each resize, what
is visible on the emulated screen: whether the frame goes through an incomplete
state (only option 1) and whether it completes.

Observed on Linux (2.1.358): each resize is repainted completely in one chunk, so the
stall seen in the reporter's Windows log (2.1.347) does not reproduce here.

Requires: pexpect, pyte and a logged-in claude. Uses the haiku model.
"""
import os
import re
import tempfile
import time

import pexpect
import pyte

CLAUDE = os.environ.get('CLAUDE_BIN', 'claude')
COLS, TALL, SHORT = 183, 56, 49
OPTION = re.compile(r'^\s*(❯)?\s*(\d+)\.\s')
PROMPT = ('Use the AskUserQuestion tool now with three made-up questions, each with three '
          'options with a one-line description. Say nothing else.')


def options(screen):
    return [int(m.group(2)) for m in (OPTION.match(l) for l in screen.display) if m]


def pump(child, screen, stream, secs, trace=None):
    start = time.time()
    while time.time() - start < secs:
        try:
            data = child.read_nonblocking(65536, timeout=0.1)
        except pexpect.TIMEOUT:
            continue
        stream.feed(data)
        if trace is not None:
            trace.append((round(time.time() - start, 3), len(data), options(screen)))


def main():
    cwd = tempfile.mkdtemp()
    child = pexpect.spawn(CLAUDE, ['--model', 'haiku'], cwd=cwd, dimensions=(TALL, COLS),
                          encoding='utf-8', codec_errors='replace',
                          env=dict(os.environ, TERM='xterm-256color'))
    screen = pyte.Screen(COLS, TALL)
    stream = pyte.Stream(screen)
    try:
        pump(child, screen, stream, 8)
        if any('trust' in l.lower() for l in screen.display):
            child.send('\r')
            pump(child, screen, stream, 5)
        child.send(PROMPT)
        pump(child, screen, stream, 1)
        child.send('\r')
        deadline = time.time() + 90
        while time.time() < deadline and len(options(screen)) < 3:
            pump(child, screen, stream, 1)
        pump(child, screen, stream, 2)
        assert len(options(screen)) >= 3, 'dialog not shown:\n' + '\n'.join(screen.display)

        results = {}
        for cycle in range(3):
            for rows in (SHORT, TALL):
                screen.resize(rows, COLS)
                child.setwinsize(rows, COLS)
                trace = []
                pump(child, screen, stream, 3, trace)
                print(f'--- cycle {cycle}: resize to {rows} rows ---')
                for t, size, opts in trace:
                    print(f'  t={t}s chunk={size} options={opts}')
                results[(cycle, rows)] = options(screen)
        print('\nfinal options per resize:', results)
        complete = all(len(v) >= 3 for v in results.values())
        print('PASS: every redraw completes' if complete else 'NOTE: some redraws stay incomplete')
        print('\n'.join(l.rstrip() for l in screen.display if l.strip()))
    finally:
        child.send('\x1b')
        time.sleep(0.5)
        child.terminate(force=True)


if __name__ == '__main__':
    main()

#!/usr/bin/env python3
"""
Check that enabledPlugins["cc-plugin-plan@builtin"] in .claude/settings.local.json
controls whether Shift+Tab can reach plan mode in the Claude Code TUI.

No prompt is sent. Uses the Term helper of test_edit_mode_footer.py.

    pip install pyte pywinpty     # pywinpty only on Windows
    python test_plan_mode_setting.py
"""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import time

from test_edit_mode_footer import SHIFT_TAB, Term

KEY = 'cc-plugin-plan@builtin'


def write_settings(cwd, name, value):
    with open(os.path.join(cwd, '.claude', name), 'w') as f:
        json.dump({'enabledPlugins': {KEY: value}}, f)


def footers(claude, project=None, local=None):
    cwd = tempfile.mkdtemp(prefix='cc-plan-mode-')
    os.mkdir(os.path.join(cwd, '.claude'))
    if project is not None:
        write_settings(cwd, 'settings.json', project)
    if local is not None:
        write_settings(cwd, 'settings.local.json', local)
    term = Term([claude], cwd)
    seen = []
    try:
        if term.wait_for('trust', 15):
            time.sleep(1)
            if any('No, exit' in l and '\u276f' in l for l in term.lines()):
                term.write('\x1b[B')
                time.sleep(0.5)
            term.write('\r')
        time.sleep(6)
        for _ in range(6):
            term.write(SHIFT_TAB)
            time.sleep(1.5)
            seen.append(' / '.join(l.strip() for l in term.bottom(2)))
    finally:
        term.close()
        shutil.rmtree(cwd, ignore_errors=True)
    return seen


def main():
    claude = shutil.which('claude')
    if claude is None:
        sys.exit('claude not found on PATH')
    plugins = subprocess.run([claude, 'plugin', 'list'], capture_output=True, text=True).stdout
    if KEY not in plugins:
        print(f'SKIPPED: this claude does not list {KEY}, so the override cannot be checked')
        return
    cases = [
        ('no override', {}, None),
        ('local=false', {'local': False}, True),
        ('local=true', {'local': True}, False),
        ('project=false, local=true', {'project': False, 'local': True}, False),
    ]
    failed = False
    for label, kwargs, expected in cases:
        seen = footers(claude, **kwargs)
        reached = any('plan mode on' in s for s in seen)
        print(f'=== {label}: plan mode reachable = {reached} (expected {expected})')
        for s in seen:
            print('    ' + s)
        failed |= expected is not None and reached != expected
    sys.exit(1 if failed else 0)


if __name__ == '__main__':
    main()

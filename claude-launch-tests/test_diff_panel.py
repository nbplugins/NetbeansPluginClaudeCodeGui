#!/usr/bin/env python3
"""
Which setting keeps Claude Code's diff panel (the right-hand split screen) closed
in a clean environment?

Every case gets its own empty CLAUDE_CONFIG_DIR and git repository, asks Claude
to edit a file and looks for the panel on the screen. Proxy variables
are inherited unchanged.

    ANTHROPIC_BASE_URL=... ANTHROPIC_AUTH_TOKEN=... \
        python test_diff_panel.py [--model MODEL] [--dump] [case ...]
"""

import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time

from test_edit_mode_footer import Term

COLS, ROWS = 180, 45
PLUGIN = 'cc-plugin-diff@builtin'
FILE = 'greeting.txt'
MARKER = 'goodbye'

# name -> (settings.local.json, extra .claude.json keys)
CASES = {
    'baseline': (None, {}),
    'local-sidebar': ({'diffSidebarOpen': False}, {}),
    'global-sidebar': (None, {'diffSidebarOpen': False}),
    'local-plugin': ({'enabledPlugins': {PLUGIN: False}}, {}),
    # The key is added only after a first session has already shown the panel
    'global-sidebar-late': (None, {}),
}


def panel_shown(lines):
    """Whether the right half of the screen lists the changed files. Detected by
    text: the panel is not always drawn with a border."""
    return any('file changed' in l[COLS // 3:] for l in lines)


def show(label, lines):
    print(f'--- {label}')
    for l in lines:
        print('   |' + l)


def git(cwd, *args):
    subprocess.run(['git', '-c', 'user.name=t', '-c', 'user.email=t@localhost', *args],
                   cwd=cwd, check=True, capture_output=True)


def run(claude, model, name, dump):
    local, global_keys = CASES[name]
    root = tempfile.mkdtemp(prefix='cc-diff-panel-')
    cwd, config = os.path.join(root, 'repo'), os.path.join(root, 'config')
    os.makedirs(os.path.join(cwd, '.claude'))
    os.makedirs(config)
    with open(os.path.join(cwd, FILE), 'w') as f:
        f.write('hello\n')
    git(cwd, 'init')
    git(cwd, 'add', FILE)
    git(cwd, 'commit', '-m', 'init')
    if local is not None:
        with open(os.path.join(cwd, '.claude', 'settings.local.json'), 'w') as f:
            json.dump(local, f)
    state = {'hasCompletedOnboarding': True, 'theme': 'dark',
             'projects': {os.path.realpath(cwd): {'hasTrustDialogAccepted': True}}}
    state.update(global_keys)
    with open(os.path.join(config, '.claude.json'), 'w') as f:
        json.dump(state, f)

    # The panel is a side pane of the fullscreen renderer
    with open(os.path.join(config, 'settings.json'), 'w') as f:
        json.dump({'tui': 'fullscreen'}, f)

    os.environ['CLAUDE_CONFIG_DIR'] = config
    argv = [claude, '--model', model, '--permission-mode', 'acceptEdits']
    try:
        if name == 'global-sidebar-late':
            first = session(argv, cwd, config, f'{name} (first session)', dump)
            print(f'    first session: {first}')
            git(cwd, 'checkout', FILE)
            with open(os.path.join(config, '.claude.json')) as f:
                state = json.load(f)
            state['diffSidebarOpen'] = False
            with open(os.path.join(config, '.claude.json'), 'w') as f:
                json.dump(state, f)
        return session(argv, cwd, config, name, dump)
    finally:
        shutil.rmtree(root, ignore_errors=True)


def session(argv, cwd, config, name, dump):
    term = Term(argv, cwd, COLS, ROWS)
    result = {}
    try:
        if term.wait_for('Yes, I trust', 8):
            term.write('\x1b[B')
            time.sleep(0.5)
            term.write('\r')
        time.sleep(5)
        term.write(f'Use the Edit tool to replace "hello" with "{MARKER}" in {FILE}. Then reply "done".')
        time.sleep(1)
        term.write('\r')
        end = time.time() + 120
        edited = False
        while time.time() < end and not edited:
            with open(os.path.join(cwd, FILE)) as f:
                edited = MARKER in f.read()
            time.sleep(0.5)
        time.sleep(10)
        result['edited'] = edited
        result['panel'] = panel_shown(term.lines())
        if dump or not edited:
            show(f'{name}: after edit', term.lines())
        term.write('/diff')
        time.sleep(1.5)
        term.write('\r')
        time.sleep(5)
        result['after /diff'] = panel_shown(term.lines())
        if dump:
            show(f'{name}: after /diff', term.lines())
        try:
            with open(os.path.join(config, '.claude.json')) as f:
                result['stored diffSidebarOpen'] = json.load(f).get('diffSidebarOpen', 'absent')
        except (OSError, ValueError) as e:
            result['stored diffSidebarOpen'] = f'unreadable: {e}'
    finally:
        term.close()
        time.sleep(1)
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--model', default='deepseek-v4.1-flash')
    parser.add_argument('--dump', action='store_true')
    parser.add_argument('cases', nargs='*', default=list(CASES))
    args = parser.parse_args()
    claude = shutil.which('claude')
    if claude is None:
        sys.exit('claude not found on PATH')
    if not os.environ.get('ANTHROPIC_AUTH_TOKEN'):
        sys.exit('set ANTHROPIC_BASE_URL and ANTHROPIC_AUTH_TOKEN')
    # A clean environment: nothing inherited from an outer Claude Code session
    for key in list(os.environ):
        if key.startswith('CLAUDE'):
            del os.environ[key]
    for name in args.cases:
        print(f'=== {name}: {run(claude, args.model, name, args.dump)}', flush=True)


if __name__ == '__main__':
    main()

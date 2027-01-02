#!/usr/bin/env python3
"""
Follow-up to test_diff_panel.py for the chosen switch, diffSidebarOpen in
.claude.json, written only if the key is absent:

* is a /diff choice remembered by the next session?
* does removing the key bring the panel back?
* does a brand-new .claude.json holding only that key work, onboarding included?
* does it work with several profiles, run concurrently?

Proxy variables are inherited unchanged.

    ANTHROPIC_BASE_URL=... ANTHROPIC_AUTH_TOKEN=... \
        python test_diff_panel_persistence.py [--model MODEL] [--dump] [scenario ...]
"""

import argparse
import concurrent.futures
import json
import os
import shutil
import sys
import tempfile
import time

from test_diff_panel import COLS, FILE, MARKER, ROWS, git, panel_shown, show
from test_edit_mode_footer import Term

KEY = 'diffSidebarOpen'


class Profile:
    """A config directory of its own, or the default ~/.claude.json under a temporary HOME."""

    def __init__(self, root, name, default=False, onboarded=True):
        self.name = name
        home = os.path.join(root, name)
        config = os.path.join(home, '.claude') if default else home
        os.makedirs(config)
        # USERPROFILE is where claude looks on Windows
        self.env = ({'HOME': home, 'USERPROFILE': home} if default
                    else {'CLAUDE_CONFIG_DIR': config})
        self.state_file = os.path.join(home, '.claude.json')
        self.onboarded = onboarded
        # The panel is a side pane of the fullscreen renderer
        with open(os.path.join(config, 'settings.json'), 'w') as f:
            json.dump({'tui': 'fullscreen'}, f)

    def state(self):
        try:
            with open(self.state_file) as f:
                return json.load(f)
        except FileNotFoundError:
            return {}

    def write_state(self, state):
        with open(self.state_file, 'w') as f:
            json.dump(state, f)

    def add_key(self):
        """What the plugin would do before a session."""
        state = self.state()
        if KEY not in state:
            state[KEY] = False
            self.write_state(state)

    def repo(self, root, suffix=''):
        cwd = os.path.join(root, f'repo-{self.name}{suffix}')
        os.makedirs(cwd)
        with open(os.path.join(cwd, FILE), 'w') as f:
            f.write('hello\n')
        git(cwd, 'init')
        git(cwd, 'add', FILE)
        git(cwd, 'commit', '-m', 'init')
        if self.onboarded:
            state = self.state()
            state.update({'hasCompletedOnboarding': True, 'theme': 'dark'})
            state.setdefault('projects', {})[os.path.realpath(cwd)] = {'hasTrustDialogAccepted': True}
            self.write_state(state)
        return cwd


def start(claude, model, profile, cwd, dump):
    term = Term([claude, '--model', model, '--permission-mode', 'acceptEdits'], cwd,
                COLS, ROWS, profile.env)
    end = time.time() + 60
    while time.time() < end:
        time.sleep(2)
        lines = term.lines()
        text = '\n'.join(lines)
        if 'shift+tab' in text:
            time.sleep(3)
            return term
        if dump:
            show(f'{profile.name}: startup dialog', [l for l in lines if l.strip()])
        if any('No, exit' in l and '\u276f' in l for l in lines):
            term.write('\x1b[B')
            time.sleep(0.5)
        term.write('\r')
    show(f'{profile.name}: never reached the prompt', lines)
    term.close()
    raise RuntimeError('claude did not reach the prompt')


def command(term, text):
    term.write(text)
    time.sleep(1.5)
    term.write('\r')


def session(claude, model, profile, cwd, dump, toggle):
    """One session: edit the file, look for the panel, optionally type /diff."""
    git(cwd, 'checkout', FILE)
    term = start(claude, model, profile, cwd, dump)
    try:
        command(term, f'Use the Edit tool to replace "hello" with "{MARKER}" in {FILE}. Then reply "done".')
        end = time.time() + 120
        edited = False
        while time.time() < end and not edited:
            with open(os.path.join(cwd, FILE)) as f:
                edited = MARKER in f.read()
            time.sleep(0.5)
        time.sleep(10)
        result = {'edited': edited, 'panel': panel_shown(term.lines())}
        if dump or not edited:
            show(f'{profile.name}: after edit', term.lines())
        if toggle:
            command(term, '/diff')
            time.sleep(5)
            result['after /diff'] = panel_shown(term.lines())
        command(term, '/exit')
        time.sleep(3)
    finally:
        term.close()
        time.sleep(1)
    result['stored'] = profile.state().get(KEY, 'absent')
    return result


def report(label, result):
    print(f'    {label}: {result}', flush=True)


def remember_open(claude, model, root, dump):
    profile = Profile(root, 'open')
    cwd = profile.repo(root)
    profile.add_key()
    report('session 1 (/diff opens)', session(claude, model, profile, cwd, dump, True))
    profile.add_key()
    report('session 2', session(claude, model, profile, cwd, dump, False))


def remember_closed(claude, model, root, dump):
    profile = Profile(root, 'closed')
    cwd = profile.repo(root)
    report('session 1, no key (/diff hides)', session(claude, model, profile, cwd, dump, True))
    report('session 2, no key', session(claude, model, profile, cwd, dump, False))


def reopen_then_close(claude, model, root, dump):
    profile = Profile(root, 'reclose')
    cwd = profile.repo(root)
    profile.add_key()
    report('session 1 (/diff opens)', session(claude, model, profile, cwd, dump, True))
    report('session 2 (/diff hides)', session(claude, model, profile, cwd, dump, True))
    report('session 3', session(claude, model, profile, cwd, dump, False))


def remove_key(claude, model, root, dump):
    profile = Profile(root, 'removed')
    cwd = profile.repo(root)
    profile.add_key()
    report('session 1, key added', session(claude, model, profile, cwd, dump, False))
    state = profile.state()
    del state[KEY]
    profile.write_state(state)
    report('session 2, key removed', session(claude, model, profile, cwd, dump, False))


def legacy_config(claude, model, root, dump):
    profile = Profile(root, 'legacy')
    profile.state_file = os.path.join(os.path.dirname(profile.state_file), '.config.json')
    cwd = profile.repo(root)
    profile.add_key()
    report('key in .config.json', session(claude, model, profile, cwd, dump, False))


def new_json(claude, model, root, dump):
    for default in (False, True):
        profile = Profile(root, 'new-default' if default else 'new-dir', default, onboarded=False)
        cwd = profile.repo(root)
        profile.add_key()
        print(f'    {profile.name}: .claude.json before = {profile.state()}')
        report(f'{profile.name} session 1', session(claude, model, profile, cwd, dump, False))
        report(f'{profile.name} session 2', session(claude, model, profile, cwd, dump, False))


def profiles(claude, model, root, dump):
    first, second = Profile(root, 'first'), Profile(root, 'second')
    default, shared = Profile(root, 'default', default=True), Profile(root, 'shared')
    control = Profile(root, 'control')  # no key: the panel must appear
    runs = [('first', first, first.repo(root)), ('second', second, second.repo(root)),
            ('default ~/.claude.json', default, default.repo(root)),
            ('shared A', shared, shared.repo(root, '-a')), ('shared B', shared, shared.repo(root, '-b')),
            ('control, no key', control, control.repo(root))]
    for profile in (first, second, default, shared):
        profile.add_key()
    with concurrent.futures.ThreadPoolExecutor(len(runs)) as pool:
        futures = {label: pool.submit(session, claude, model, profile, cwd, dump, False)
                   for label, profile, cwd in runs}
        for label, future in futures.items():
            report(label, future.result())


SCENARIOS = {
    'remember-open': remember_open,
    'remember-closed': remember_closed,
    'reopen-then-close': reopen_then_close,
    'remove-key': remove_key,
    'legacy-config': legacy_config,
    'new-json': new_json,
    'profiles': profiles,
}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--model', default='deepseek-v4.1-flash')
    parser.add_argument('--dump', action='store_true')
    parser.add_argument('scenarios', nargs='*', default=list(SCENARIOS))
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
    for name in args.scenarios:
        print(f'=== {name}', flush=True)
        root = tempfile.mkdtemp(prefix='cc-diff-panel-')
        try:
            SCENARIOS[name](claude, args.model, root, args.dump)
        finally:
            shutil.rmtree(root, ignore_errors=True)


if __name__ == '__main__':
    main()

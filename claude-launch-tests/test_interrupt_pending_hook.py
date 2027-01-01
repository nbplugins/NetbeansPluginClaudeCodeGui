#!/usr/bin/env python3
"""
What happens to a PreToolUse hook that is still waiting when the user presses
Esc or Ctrl+C in the terminal: is the turn interrupted, and does Claude Code
close the hook connection?

Usage:
    python3 test_interrupt_pending_hook.py [--model haiku]
"""

import argparse
import http.server
import json
import os
import pty
import re
import select
import signal
import socket
import subprocess
import tempfile
import threading
import time

parser = argparse.ArgumentParser()
parser.add_argument("--model", default="haiku")
args = parser.parse_args()

called = threading.Event()
state = {}


class Hook(http.server.BaseHTTPRequestHandler):
    """Never answers; records whether the client closes the connection."""

    def log_message(self, *a):
        pass

    def do_POST(self):
        self.rfile.read(int(self.headers["Content-Length"]))
        called.set()
        deadline = time.time() + 40
        while time.time() < deadline:
            if select.select([self.connection], [], [], 0.5)[0]:
                if self.connection.recv(1, socket.MSG_PEEK) == b"":
                    state["closed_after"] = time.time() - state.get("key_sent", time.time())
                    return


server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Hook)
server.daemon_threads = True
threading.Thread(target=server.serve_forever, daemon=True).start()
url = f"http://127.0.0.1:{server.server_address[1]}/hook"
env = {k: v for k, v in os.environ.items() if not k.startswith("CLAUDE")}
env["TERM"] = "xterm-256color"

for name, key in (("Esc", b"\x1b"), ("Ctrl+C", b"\x03")):
    workdir = tempfile.mkdtemp(prefix="interrupt_test_")
    os.makedirs(os.path.join(workdir, ".claude"))
    with open(os.path.join(workdir, ".claude", "settings.local.json"), "w") as f:
        json.dump({"hooks": {"PreToolUse": [{"matcher": "Bash", "hooks": [{"type": "http", "url": url}]}]}}, f)
    called.clear()
    state.clear()
    master, slave = pty.openpty()
    process = subprocess.Popen(
        ["claude", "--model", args.model, "Run exactly this Bash command once: ls"],
        cwd=workdir, env=env, stdin=slave, stdout=slave, stderr=slave, start_new_session=True)
    os.close(slave)
    screen = bytearray()

    def pump(seconds, until=None):
        end = time.time() + seconds
        while time.time() < end:
            if select.select([master], [], [], 0.2)[0]:
                screen.extend(os.read(master, 65536))
            if until and until():
                return True
        return False

    # A new directory is not trusted yet: confirm the dialog if it appears
    pump(8, called.is_set)
    if not called.is_set():
        os.write(master, b"\r")
    if not pump(60, called.is_set):
        print(f"{name}: the hook was never called")
    else:
        pump(2)
        mark = len(screen)
        state["key_sent"] = time.time()
        os.write(master, key)
        pump(12)
        text = re.sub(r"\x1b\[[0-9;?]*[A-Za-z]", "", screen[mark:].decode(errors="replace"))
        print(f"{name}: interrupted={'nterrupted' in text} "
              f"hook_connection_closed={'closed_after' in state}")
    os.killpg(process.pid, signal.SIGKILL)
    process.wait()
    os.close(master)

server.shutdown()

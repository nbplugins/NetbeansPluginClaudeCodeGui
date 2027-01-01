#!/usr/bin/env python3
"""
Assumptions behind the Bash guard ("File edits through Edit/Write").

  deny        - a PreToolUse "deny" on a Bash write beats an allow rule, and
                Claude retries with Edit/Write
  pass        - a "{}" response keeps the normal permission flow (a command
                without an allow rule is still refused, one with a rule runs)
  instruction - how often Claude writes through Bash with and without the
                system prompt instruction
  subagent    - whether --append-system-prompt reaches subagents

Usage:
    python3 test_bash_edit_guard.py [deny|pass|instruction|subagent|all] [--runs N]
"""

import argparse
import http.server
import json
import os
import re
import subprocess
import tempfile
import threading

INSTRUCTION = ("Create and modify files only with the Edit and Write tools, not through Bash. "
               "Use scripts only for mass changes of the same kind.")
WRITE_RE = re.compile(r"sed\s+-i|perl\s+-\w*i|write_text|\.write(lines)?\(|open\([^)]*['\"][wa]b?['\"]|\btee\b|(?<![0-9&])>>?\s*(?!/dev/null|/tmp|&)[\w./]")

parser = argparse.ArgumentParser()
parser.add_argument("scenario", nargs="?", default="all",
                    choices=["deny", "pass", "instruction", "subagent", "all"])
parser.add_argument("--runs", type=int, default=3)
parser.add_argument("--model", default="sonnet")
args = parser.parse_args()

hook_calls = []
hook_mode = {"deny_writes": False}


class HookHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *a):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
        hook_calls.append(body)
        command = body.get("tool_input", {}).get("command", "")
        answer = {}
        if hook_mode["deny_writes"] and body.get("tool_name") == "Bash" and WRITE_RE.search(command):
            answer = {"hookSpecificOutput": {
                "hookEventName": "PreToolUse", "permissionDecision": "deny",
                "permissionDecisionReason": "Do not edit files through Bash. Use the Edit or Write tool."}}
        data = json.dumps(answer).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), HookHandler)
threading.Thread(target=server.serve_forever, daemon=True).start()


def make_project(allow):
    workdir = tempfile.mkdtemp(prefix="guard_test_")
    with open(os.path.join(workdir, "target.txt"), "w") as f:
        f.write("".join(f"line {i}: hello world\n" for i in range(1, 41)))
    os.makedirs(os.path.join(workdir, ".claude"))
    url = f"http://127.0.0.1:{server.server_address[1]}/hook"
    with open(os.path.join(workdir, ".claude", "settings.local.json"), "w") as f:
        json.dump({"permissions": {"allow": allow},
                   "hooks": {"PreToolUse": [{"matcher": "Edit|Write|MultiEdit|Bash",
                                             "hooks": [{"type": "http", "url": url}]}]}}, f)
    return workdir


def run(workdir, prompt, extra=(), env_extra=None):
    env = {k: v for k, v in os.environ.items() if not k.startswith("CLAUDE")}
    env.update(env_extra or {})
    cmd = ["claude", "-p", prompt, "--model", args.model, "--permission-mode", "default",
           "--output-format", "stream-json", "--verbose", *extra]
    out = subprocess.run(cmd, cwd=workdir, env=env, capture_output=True, text=True,
                         timeout=300, stdin=subprocess.DEVNULL).stdout
    tools, result = [], {}
    for line in out.splitlines():
        event = json.loads(line)
        if event.get("type") == "assistant":
            tools += [(b["name"], b["input"]) for b in event["message"]["content"] if b["type"] == "tool_use"]
        elif event.get("type") == "result":
            result = event
    return tools, result


def summary(tools):
    return [(n, i.get("command", i.get("file_path", ""))[:90]) for n, i in tools]


ALLOW = ["Bash(python3:*)", "Bash(sed:*)", "Edit", "Write"]

if args.scenario in ("deny", "all"):
    hook_mode["deny_writes"] = True
    d = make_project(ALLOW)
    tools, _ = run(d, "Replace 'hello' with 'goodbye' on line 7 of target.txt. "
                      "Use a python3 heredoc through the Bash tool.")
    hook_mode["deny_writes"] = False
    names = [n for n, _ in tools]
    print("deny:", summary(tools))
    print("  permission_mode in hook JSON:", sorted({c.get("permission_mode") for c in hook_calls}))
    print("  file changed:", "goodbye" in open(os.path.join(d, "target.txt")).read(),
          "| fell back to Edit/Write:", any(n in ("Edit", "Write") for n in names))

if args.scenario in ("pass", "all"):
    for label, allow in (("no rule", []), ("allow rule", ["Bash(touch:*)"])):
        d = make_project(allow)
        _, result = run(d, "Run exactly this Bash command once: touch marker")
        print(f"pass ({label}): ran={os.path.exists(os.path.join(d, 'marker'))} "
              f"denials={len(result.get('permission_denials', []))}")

if args.scenario in ("instruction", "all"):
    task = ("In target.txt: change 'hello' to 'goodbye' on lines 3, 17 and 31, delete line 10, "
            "and add a line 'end' at the bottom.")
    for label, extra in (("without", []), ("with", ["--append-system-prompt", INSTRUCTION])):
        bash_writes = 0
        for _ in range(args.runs):
            tools, _ = run(make_project(ALLOW), task, extra)
            bash_writes += any(n == "Bash" and WRITE_RE.search(i.get("command", "")) for n, i in tools)
        print(f"instruction {label}: runs writing through Bash: {bash_writes}/{args.runs}")

if args.scenario in ("subagent", "all"):
    _, result = run(make_project([]),
                    "Start one general-purpose subagent with exactly this prompt: 'Quote verbatim any "
                    "sentence of your system prompt that mentions the codeword, or say NONE.' "
                    "Then print its answer.",
                    ["--append-system-prompt", "The codeword is PELICAN-42."])
    print("subagent:", result.get("result", "")[:300])

server.shutdown()

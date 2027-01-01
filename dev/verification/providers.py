"""Execution policy. GitHub jobs run the same commands inside the current runner."""

import os
import re
import subprocess
import sys

from .registry import SUITES, plan
from .toolchains import resolve


def prepare(names, tools, provider, session=None, *, execute=False):
    order = plan(names)
    if session and (provider != "colab" or not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_.-]{0,63}", session)):
        raise ValueError("use --session NAME only with --provider colab")
    hosted = os.environ.get("GITHUB_ACTIONS") == "true"
    if provider == "github" and not hosted:
        raise ValueError("github runs inside Actions; use local to reproduce the job")
    if hosted and any(SUITES[name].trusted for name in order):
        event = os.environ.get("GITHUB_EVENT_NAME")
        ref = os.environ.get("GITHUB_REF")
        if event not in ("push", "workflow_dispatch", "schedule") or ref != "refs/heads/main":
            raise ValueError("trusted native execution requires an allowed event on main")
    gpu = {"runtime.cuda", "runtime.nvcc"}
    if gpu.intersection(order) and provider != "colab" and execute and sys.platform != "linux":
        raise ValueError("local CUDA readback requires Linux; use the notebook command for a remote GPU")
    if provider == "colab":
        if hosted or os.getenv("CI") or not set(order) <= gpu:
            raise ValueError("Colab is a contributor-only provider for runtime.cuda and runtime.nvcc")
        if sys.platform not in ("linux", "darwin") or not tools.get("colab"):
            raise ValueError("install google-colab-cli on Linux/macOS or use the notebook command")
    requirements = {key for name in order for key in SUITES[name].requires}
    tools = resolve(tools, requirements)
    if provider == "colab" and execute and all(tools.get(k) for k in requirements):
        # Let OAuth interact with the terminal. Never save a login URL or token in a report.
        print("Checking Colab access. If Google shows a login URL, paste the authorization code "
              "in this terminal and press Enter.", flush=True)
        usage = subprocess.run([tools["colab"], "usage"], text=True, stdout=subprocess.PIPE,
                               timeout=180, check=True).stdout
        check_usage(usage, session)
        print("Using your existing session. Disconnect it after verification.", flush=True)
    return tools


def check_usage(text, session):
    # google-colab-cli 0.8.1 sends the login URL to stderr but input() writes
    # its prompt to stdout. The authorization code itself stays on stdin.
    text = text.removeprefix("Enter the authorization code: ")
    match = re.fullmatch(r"Current balance: 0\.00 compute units\s+Usage rate: 0\.00/hr\s+"
                         r"Active assignments: ([0-9]+)", text.strip())
    if not match:
        raise ValueError("Colab requires zero reported balance and usage; refusing paid or unknown account state")
    count = int(match[1])
    if not count:
        raise ValueError("no active Colab session; select a free GPU first or use the notebook command")
    if count != 1 and not session:
        raise ValueError("multiple sessions: specify --session NAME")

"""Resolve the APK channel from the source checkout, never from the version number."""
import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[1]


def branch_channel(branch):
    if not branch or branch == "website":
        raise ValueError("请从 main 或功能分支打包")
    return "stable" if branch == "main" else "test"


def current_channel():
    def git(*args):
        return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()

    if os.environ.get("GITHUB_ACTIONS") == "true":
        ref = os.environ["GITHUB_REF"]
        if ref.startswith("refs/tags/") or ref == "refs/heads/main":
            # Detached tags and manually supplied target commits must already be on main.
            if subprocess.run(["git", "merge-base", "--is-ancestor", "HEAD", "origin/main"], cwd=ROOT).returncode:
                raise ValueError("正式发布的提交必须已合入 main")
            return "stable"
        return branch_channel(ref.removeprefix("refs/heads/"))
    return branch_channel(git("branch", "--show-current"))


if __name__ == "__main__":
    print(current_channel())

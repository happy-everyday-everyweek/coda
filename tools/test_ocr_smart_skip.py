"""旧工作流可能仍从默认分支下载 ocr_smart_skip.py。任何历史都不能授权跳过。"""

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).with_name("ocr_smart_skip.py")
SHA = "a" * 40


class LegacySmartSkipTest(unittest.TestCase):
    def check_run(self, *extra):
        with tempfile.TemporaryDirectory() as td:
            output = Path(td) / "decision"
            output.write_text("skip=true\nreason=old\n", encoding="utf-8")
            proc = subprocess.run(
                [sys.executable, str(SCRIPT), "sync-passthrough", "--root", td,
                 "--head", SHA, "--github-output", str(output), *extra],
                capture_output=True, text=True, check=True, timeout=10,
                env={"PATH": td},  # 兼容入口不应依赖 git 或 gh。
            )
            response = json.loads(proc.stdout)
            self.assertEqual(response["decision"], "run")
            self.assertEqual(output.read_text(encoding="utf-8").splitlines(),
                             ["skip=false", "reason=" + response["reason"]])

    def test_same_branch_cannot_authorize_another_pr(self):
        self.check_run("--repo", "org/repo", "--branch", "release/x", "--upstream", "origin/dev",
                       "--upstream", "origin/main")

    def test_explicit_same_head_cannot_authorize_skip(self):
        self.check_run("--prev-success", SHA, "--upstream", "origin/dev")

    def test_previous_head_cannot_authorize_sync(self):
        self.check_run("--prev-success", "b" * 40, "--upstream", "origin/dev")

    def test_no_history_clears_stale_skip(self):
        self.check_run()


if __name__ == "__main__":
    unittest.main()

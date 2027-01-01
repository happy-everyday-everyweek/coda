"""执行工作流里的实际门禁：真实 git merge-base 和 ZIP，只有 gh API 使用 shell 替身。"""

import json
import os
import stat
import subprocess
import sys
import tempfile
import textwrap
import unittest
import warnings
import zipfile
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
WORKFLOW = (ROOT / ".github/workflows/ocr-review.yml").read_text(encoding="utf-8")


def step(name):
    return WORKFLOW.split("      - name: " + name + "\n", 1)[1].split("\n      - name:", 1)[0]


def script(name):
    return textwrap.dedent(step(name).split("        run: |\n", 1)[1])


class WorkflowTest(unittest.TestCase):
    def test_no_smart_skip_or_historical_run_lookup(self):
        self.assertNotIn("smart-skip", WORKFLOW)
        self.assertNotIn("ocr_smart_skip", WORKFLOW)
        self.assertNotIn("/actions/workflows/", WORKFLOW)
        self.assertNotIn("skip=true", WORKFLOW)

    def test_ocr_and_gate_are_mandatory(self):
        for name in ("Run OpenCodeReview", "Enforce severity gate"):
            self.assertNotIn("\n        if:", step(name))
            self.assertNotIn("continue-on-error", step(name))
        self.assertIn("shell: python3 -I {0}", step("Enforce severity gate"))

    def test_report_producer_version_is_pinned(self):
        self.assertIn("ocr_version: '1.14.10'", step("Run OpenCodeReview"))

    def test_checkpoints_are_disabled_even_for_synchronize(self):
        action = step("Run OpenCodeReview")
        self.assertIn("checkpoint_range: 'false'", action)
        self.assertIn("full_review: 'true'", action)
        self.assertNotIn("steps.checkpoint", WORKFLOW)

    def test_manual_review_captures_both_pr_tips(self):
        for side in ("head", "base"):
            for attr in ("ref", "sha"):
                key = f"{side}_{attr}"
                self.assertIn(f"core.setOutput('{key}', pullRequest.{side}.{attr})", step("Get PR context"))
                self.assertIn(f"steps.pr-context.outputs.{key} || github.event.pull_request.{side}.{attr}",
                              step("Enforce severity gate"))

    def test_missing_credentials_never_pass(self):
        guard = script("Check secrets")
        subprocess.run(["bash", "-n"], input=guard, text=True, check=True)
        for url, token in [("", ""), ("endpoint", ""), ("", "token"), ("endpoint", "token")]:
            with self.subTest(url=url, token=token):
                result = subprocess.run(["bash", "-c", guard], capture_output=True,
                                        env={"OCR_URL": url, "OCR_TOKEN": token})
                self.assertEqual(result.returncode == 0, bool(url and token))


# 每个 API 只允许本次 run / attempt / PR 的确切路径。查询历史成功记录也会失败。
GH = """#!/bin/bash
set -eu
[[ "$1" == api && $# == 2 ]]
case "$2" in
  "repos/org/repo/actions/runs/17/artifacts?name=ocr-review-result-17-2") cat listing.json ;;
  "repos/org/repo/actions/artifacts/42/zip") cat result.zip ;;
  "repos/org/repo/pulls/13") [[ -z "${FAIL_LIVE:-}" ]] && cat live.json ;;
  *) echo "unexpected API request $2" >&2; exit 1 ;;
esac
"""


class GateTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.root = Path(temp.name)
        (cls.root / "gate.py").write_text(script("Enforce severity gate"), encoding="utf-8")
        gh = cls.root / "gh"
        gh.write_text(GH, encoding="utf-8")
        gh.chmod(0o755)

        def git(*args):
            return subprocess.check_output(
                ["git", "-c", "user.name=Test", "-c", "user.email=test@example.org", *args],
                cwd=cls.root, text=True, input="",
            ).strip()

        git("init", "-q")
        tree = git("mktree")
        cls.merge_base = git("commit-tree", tree, "-m", "common")
        cls.base = git("commit-tree", tree, "-p", cls.merge_base, "-m", "upstream")
        cls.before = git("commit-tree", tree, "-p", cls.merge_base, "-m", "earlier review")
        cls.head = git("commit-tree", tree, "-p", cls.before, "-m", "change")

    def setUp(self):
        self.env = {
            "PATH": str(self.root) + os.pathsep + os.environ["PATH"],
            "GITHUB_REPOSITORY": "org/repo", "GITHUB_RUN_ID": "17", "GITHUB_RUN_ATTEMPT": "2",
            "PR_NUMBER": "13", "BASE_SHA": self.base, "BASE_REF": "dev",
            "HEAD_SHA": self.head, "HEAD_REF": "feature", "RANGE_MODE": "", "RANGE_FROM": "",
        }
        self.live = {
            "number": 13, "state": "open", "base": {"ref": "dev", "sha": self.base},
            "head": {"ref": "feature", "sha": self.head},
        }
        self.artifact = {"name": "ocr-review-result-17-2", "expired": False, "id": 42}
        self.listing = {"total_count": 1, "artifacts": [self.artifact]}
        self.inputs = {"mode": "range", "resolved_base": self.merge_base, "resolved_head": self.head}
        self.coverage = {
            "selected": [{"item_id": "a"}], "completed": [{"item_id": "a"}],
            "failed": [], "waived": [], "reused": [], "excluded": [],
        }
        self.manifest = {
            "terminal_state": "complete", "schema_version": "ocr.run-manifest/v1", "operation": "review",
            "input": self.inputs, "coverage": self.coverage,
        }
        self.summary = {"comments": 0, "files_reviewed": 1}
        self.calls = {"total": 0, "by_tool": {}, "failure": 0, "failure_by_tool": {}, "failure_details": []}
        self.report = {"status": "complete", "manifest": self.manifest, "summary": self.summary,
                       "tool_calls": self.calls, "comments": []}

    def check_gate(self, *, passes=False, files=None, invalid_zip=False):
        for name, data in [("listing", self.listing), ("live", self.live)]:
            (self.root / f"{name}.json").write_text(json.dumps(data), encoding="utf-8")
        archive = self.root / "result.zip"
        if invalid_zip:
            archive.write_bytes(b"broken")
        else:
            if files is None:
                files = [("logs/ocr.log", "ok"), ("logs/ocr-result.json", json.dumps(self.report))]
            with zipfile.ZipFile(archive, "w") as z:
                for name, content in files:
                    z.writestr(name, content)
        result = subprocess.run([sys.executable, "-I", "gate.py"], cwd=self.root, env=self.env,
                                capture_output=True, text=True, timeout=15)
        self.assertEqual(result.returncode == 0, passes, result.stdout + result.stderr)
        self.assertEqual("门禁通过" in result.stdout, passes)
        return result

    def comments(self, *severities):
        self.report["comments"] = [{"severity": value} for value in severities]
        self.summary["comments"] = len(severities)
        self.calls.update(total=1, by_tool={"code_comment": 1})  # 一次调用可批量提交。

    def failed_call(self, name):
        self.calls["total"] += 1
        self.calls["by_tool"][name] = self.calls["by_tool"].get(name, 0) + 1
        self.calls["failure"] += 1
        failures = self.calls["failure_by_tool"]
        failures[name] = failures.get(name, 0) + 1
        self.calls["failure_details"].append({
            "tool_call_number": self.calls["total"], "tool_name": name, "arguments": "{}", "error": "rejected",
        })

    def test_clean_full_range_diverged_from_base_tip(self):
        self.check_gate(passes=True)

    def test_go_nil_slice_with_explicit_zero_is_clean(self):
        self.report["comments"] = None
        self.check_gate(passes=True)

    def test_complete_zero_comments_with_matching_coverage_and_tool_calls(self):
        self.coverage["selected"].append({"item_id": "b"})
        self.coverage["completed"].append({"item_id": "b"})
        self.coverage["excluded"].append({"item_id": "c"})
        self.summary["files_reviewed"] = 2
        self.calls.update(total=3, by_tool={"file_read": 2, "code_search": 1})
        self.check_gate(passes=True)

    def test_complete_zero_comments_with_rejected_code_comment(self):
        self.failed_call("code_comment")
        self.assertIn("code_comment", self.check_gate().stderr)

    def test_rejected_code_comment_among_other_failures_with_nil_comments(self):
        self.report["comments"] = None
        self.failed_call("file_read")
        self.failed_call("code_comment")
        self.failed_call("code_comment")
        self.assertIn("code_comment", self.check_gate().stderr)

    def test_rejected_code_comment_despite_other_findings(self):
        self.comments("low")
        self.failed_call("code_comment")
        self.check_gate()

    def test_unrelated_tool_failure_does_not_block(self):
        self.failed_call("file_read")
        self.check_gate(passes=True)

    def test_failure_details_cannot_hide_rejection_behind_other_tool_count(self):
        self.failed_call("file_read")
        self.calls["failure_details"][0]["tool_name"] = "code_comment"
        self.check_gate()

    def test_failure_count_cannot_exceed_calls_for_that_tool(self):
        self.failed_call("file_read")
        self.calls["by_tool"] = {"code_search": 1}
        self.check_gate()

    def test_missing_tool_calls(self):
        del self.report["tool_calls"]
        self.check_gate()

    def test_missing_or_inconsistent_tool_counts(self):
        for field, value in [
            ("failure_by_tool", None), ("failure_by_tool", {"code_comment": False}),
            ("failure_by_tool", {"code_comment": 1}), ("failure_details", None),
            ("failure", 1), ("total", 1), ("by_tool", {"file_read": -1}),
        ]:
            with self.subTest(field=field, value=value):
                self.report["tool_calls"] = {**self.calls, field: value}
                self.check_gate()

    def test_medium_and_low_do_not_block(self):
        self.comments("medium", "LOW", " Medium ")
        self.check_gate(passes=True)

    def test_critical_blocks(self):
        self.comments("critical")
        self.check_gate()

    def test_high_blocks_after_nonblocking_comments(self):
        self.comments("low", "medium", "high")
        self.check_gate()

    def test_severity_normalized_before_gating(self):
        self.comments("HIGH", "  cRiTiCaL\n")
        result = self.check_gate()
        self.assertIn("2 个 critical/high", result.stderr)

    def test_unknown_severity(self):
        self.comments("urgent")
        self.check_gate()

    def test_missing_severity(self):
        self.report["comments"] = [{}]
        self.summary["comments"] = 1
        self.check_gate()

    def test_blank_severity(self):
        self.comments("  ")
        self.check_gate()

    def test_non_string_severity(self):
        self.comments(["low"])
        self.check_gate()

    def test_duplicate_severity_key_cannot_hide_high(self):
        self.comments("low")
        data = json.dumps(self.report).replace('"severity": "low"', '"severity": "high", "severity": "low"')
        self.check_gate(files=[("ocr-result.json", data)])

    def test_zero_comments_array_conflicts_with_summary(self):
        self.summary["comments"] = 1
        self.check_gate()

    def test_nil_comments_conflict_with_summary(self):
        self.report["comments"] = None
        self.summary["comments"] = 1
        self.check_gate()

    def test_more_comments_than_summary(self):
        self.comments("medium", "low")
        self.summary["comments"] = 1
        self.check_gate()

    def test_boolean_is_not_zero_count(self):
        self.summary["comments"] = False
        self.check_gate()

    def test_summary_count_missing(self):
        del self.summary["comments"]
        self.check_gate()

    def test_comments_field_missing(self):
        del self.report["comments"]
        self.check_gate()

    def test_comments_wrong_type(self):
        self.report["comments"] = {}
        self.check_gate()

    def test_previous_attempt_artifact_rejected(self):
        self.artifact["name"] = "ocr-review-result-17-1"
        self.check_gate()

    def test_expired_artifact(self):
        self.artifact["expired"] = True
        self.check_gate()

    def test_no_artifact(self):
        self.listing = {"total_count": 0, "artifacts": []}
        self.check_gate()

    def test_ambiguous_artifact_list_even_if_paginated(self):
        self.listing["total_count"] = 2
        self.check_gate()

    def test_corrupt_archive(self):
        self.check_gate(invalid_zip=True)

    def test_no_report_in_archive(self):
        self.check_gate(files=[("logs/ocr.log", "only logs")])

    def test_multiple_reports_in_different_folders(self):
        clean = json.dumps(self.report)
        self.comments("high")
        self.check_gate(files=[("ocr-result.json", clean), ("other/ocr-result.json", json.dumps(self.report))])

    def test_repeated_zip_entry_does_not_overwrite_evidence(self):
        entry = ("ocr-result.json", json.dumps(self.report))
        with warnings.catch_warnings():
            warnings.filterwarnings("ignore", message="Duplicate name:")
            self.check_gate(files=[entry, entry])

    def test_symlink_not_a_report(self):
        link = zipfile.ZipInfo("ocr-result.json")
        link.external_attr = stat.S_IFLNK << 16
        self.check_gate(files=[(link, json.dumps(self.report))])

    def test_empty_report(self):
        self.check_gate(files=[("ocr-result.json", "")])

    def test_non_json_numeric_constant(self):
        self.summary["total_tokens"] = float("nan")
        self.check_gate()

    def test_multiple_json_documents(self):
        self.check_gate(files=[("ocr-result.json", json.dumps(self.report) * 2)])

    def test_partial_status(self):
        self.report["status"] = "partial"
        self.check_gate()

    def test_partial_manifest(self):
        self.manifest["terminal_state"] = "partial"
        self.check_gate()

    def test_run_failure_despite_complete_status(self):
        self.manifest["run_failure"] = {}
        self.check_gate()

    def test_missing_manifest(self):
        del self.report["manifest"]
        self.check_gate()

    def test_no_files_reviewed(self):
        self.summary["files_reviewed"] = 0
        self.check_gate()

    def test_boolean_is_not_one_reviewed_file(self):
        self.summary["files_reviewed"] = True
        self.assertIn("files_reviewed", self.check_gate().stderr)

    def test_files_reviewed_must_match_complete_coverage(self):
        self.coverage["selected"].append({"item_id": "b"})
        self.coverage["completed"].append({"item_id": "b"})
        for count in (1, 3, 2.0):
            with self.subTest(count=count):
                self.summary["files_reviewed"] = count
                self.assertIn("files_reviewed", self.check_gate().stderr)

    def test_empty_coverage(self):
        self.coverage.update(selected=[], completed=[])
        self.check_gate()

    def test_missing_completed_file(self):
        self.coverage["selected"].append({"item_id": "b"})
        self.check_gate()

    def test_coverage_failure_despite_complete_status(self):
        self.coverage["failed"].append({"item_id": "a"})
        self.check_gate()

    def test_selected_file_cannot_also_be_excluded(self):
        self.coverage["excluded"].append({"item_id": "a"})
        self.check_gate()

    def test_exhausted_budget_despite_complete_status(self):
        self.summary["budget_exceeded"] = True
        self.check_gate()

    def test_limit_warning_despite_complete_status(self):
        for warning in ("review_limit_reached", "token_budget_reached"):
            with self.subTest(warning=warning):
                self.report["warnings"] = [{"type": warning}]
                self.check_gate()

    def test_pre_gate_checkpoint_never_accepted(self):
        self.env.update(RANGE_MODE="checkpoint", RANGE_FROM=self.before, APPROVED="16:" + self.before)
        self.check_gate()

    def test_nonempty_range_from_without_mode(self):
        self.env["RANGE_FROM"] = self.before
        self.check_gate()

    def test_checkpoint_disguised_as_full_range(self):
        self.inputs["resolved_base"] = self.before
        self.check_gate()

    def test_merge_base_failure_is_not_a_clean_review(self):
        self.env["BASE_SHA"] = self.live["base"]["sha"] = "0" * 40
        self.inputs["resolved_base"] = self.head
        self.check_gate()

    def test_action_fallback_to_head(self):
        self.inputs["resolved_base"] = self.head
        self.check_gate()

    def test_missing_resolved_base(self):
        del self.inputs["resolved_base"]
        self.check_gate()

    def test_report_for_old_head(self):
        self.inputs["resolved_head"] = self.before
        self.check_gate()

    def test_live_head_advanced_during_review(self):
        self.live["head"]["sha"] = "b" * 40
        self.check_gate()

    def test_live_base_advanced_on_rerun(self):
        self.live["base"]["sha"] = "a" * 40
        self.check_gate()

    def test_retargeted_pr_even_at_same_base_sha(self):
        self.live["base"]["ref"] = "main"
        self.check_gate()

    def test_same_head_but_other_pr(self):
        self.live["number"] = 14
        self.check_gate()

    def test_closed_pr(self):
        self.live["state"] = "closed"
        self.check_gate()

    def test_cannot_refresh_live_pr(self):
        self.env["FAIL_LIVE"] = "1"
        self.check_gate()


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""ocr_smart_skip.py（OCR 规则 3：纯同步直通）的判定测试。

全部用真实的临时 git 仓库构造历史，不 mock git：判定逻辑依赖 merge-base、
rev-list、tree 这些真实语义，mock 掉就等于没测。
"""
import importlib.util
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
TOOL = os.path.join(HERE, "ocr_smart_skip.py")
SPEC = importlib.util.spec_from_file_location("ocr_smart_skip", TOOL)
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)

GIT_ENV = {
    "GIT_AUTHOR_NAME": "test",
    "GIT_AUTHOR_EMAIL": "test@example.com",
    "GIT_COMMITTER_NAME": "test",
    "GIT_COMMITTER_EMAIL": "test@example.com",
    "GIT_CONFIG_GLOBAL": "/dev/null",
    "GIT_CONFIG_SYSTEM": "/dev/null",
}


class Repo:
    """一个临时 git 仓库，带 dev / main 两个上游分支和一条特性分支。"""

    def __init__(self):
        self.path = tempfile.mkdtemp(prefix="ocr-skip-test-")
        self.env = dict(os.environ)
        self.env.update(GIT_ENV)
        self.git("init", "-q", "-b", "dev")
        self.write("README.md", "base\n")
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "chore: init")
        self.git("checkout", "-q", "-b", "main")
        self.git("checkout", "-q", "dev")
        self.base = self.head()

    def git(self, *args):
        proc = subprocess.run(
            ["git", "-C", self.path, *args],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=self.env,
            check=False,
        )
        if proc.returncode != 0:
            raise AssertionError("git %s 失败：%s" % (" ".join(args), proc.stderr))
        return proc.stdout

    def git_may_fail(self, *args):
        return subprocess.run(
            ["git", "-C", self.path, *args],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=self.env,
            check=False,
        )

    def head(self, ref="HEAD"):
        return self.git("rev-parse", ref).strip()

    def write(self, name, content):
        full = os.path.join(self.path, name)
        os.makedirs(os.path.dirname(full) or self.path, exist_ok=True)
        with open(full, "w", encoding="utf-8") as handle:
            handle.write(content)

    def commit(self, name, content, message):
        self.write(name, content)
        self.git("add", "-A")
        self.git("commit", "-q", "-m", message)
        return self.head()

    def feature(self, branch="agent/x"):
        """从 dev 切出特性分支并推一个已通过审查的提交。"""
        self.git("checkout", "-q", "-b", branch, "dev")
        return self.commit("app/x.kt", "v1\n", "feat: x")

    def advance_dev(self, name, content):
        """dev 前进：模拟别的 PR 合并进上游。"""
        self.git("checkout", "-q", "dev")
        sha = self.commit(name, content, "feat: upstream %s" % name)
        return sha

    def cleanup(self):
        shutil.rmtree(self.path, ignore_errors=True)


class SyncPassthroughTest(unittest.TestCase):
    def setUp(self):
        self.repo = Repo()
        self.addCleanup(self.repo.cleanup)
        self.upstreams = ["refs/heads/dev"]

    def decide(self, prev):
        return MODULE.decide_sync_passthrough(
            self.repo.path, prev, self.repo.head(), self.upstreams
        )

    def test_no_previous_success_runs_review(self):
        decision = self.decide(None)
        self.assertFalse(decision.skip)
        self.assertIn("找不到", decision.reason)

    def test_head_is_previous_success_skips(self):
        sha = self.repo.feature()
        decision = self.decide(sha)
        self.assertTrue(decision.skip)

    def test_previous_success_rebased_away_runs_review(self):
        old = self.repo.feature()
        self.repo.git("checkout", "-q", "dev")
        self.repo.git("checkout", "-q", "-B", "agent/x", "dev")
        self.repo.commit("app/x.kt", "v2\n", "feat: x")
        decision = self.decide(old)
        self.assertFalse(decision.skip)
        self.assertIn("rebase", decision.reason)

    def test_new_own_commit_runs_review(self):
        sha = self.repo.feature()
        self.repo.commit("app/x.kt", "v2\n", "feat: more")
        decision = self.decide(sha)
        self.assertFalse(decision.skip)
        self.assertIn("新增了提交", decision.reason)

    def test_pure_upstream_merge_skips(self):
        sha = self.repo.feature()
        self.repo.advance_dev("app/y.kt", "y\n")
        self.repo.git("checkout", "-q", "agent/x")
        self.repo.git("merge", "-q", "--no-ff", "-m", "Merge branch 'dev'", "dev")
        decision = self.decide(sha)
        self.assertTrue(decision.skip, decision.reason)
        self.assertIn("全部来自上游同步", decision.reason)

    def test_merge_conflict_resolution_runs_review(self):
        # 特性分支改了同一行，同步 dev 时手工解冲突：合并结果不等于干净重放。
        sha = self.repo.feature()
        self.repo.git("checkout", "-q", "dev")
        self.repo.commit("app/x.kt", "upstream\n", "feat: upstream x")
        self.repo.git("checkout", "-q", "agent/x")
        proc = self.repo.git_may_fail("merge", "--no-ff", "-m", "Merge branch 'dev'", "dev")
        self.assertNotEqual(proc.returncode, 0, "预期产生冲突")
        self.repo.commit("app/x.kt", "manual\n", "fix: resolve conflict")
        decision = self.decide(sha)
        self.assertFalse(decision.skip)
        self.assertIn("按原逻辑审查", decision.reason)

    def test_merge_with_manual_edit_in_merge_commit_runs_review(self):
        sha = self.repo.feature()
        self.repo.advance_dev("app/y.kt", "y\n")
        self.repo.git("checkout", "-q", "agent/x")
        self.repo.git("merge", "-q", "--no-ff", "--no-commit", "dev")
        # 合并时顺手改了自己的文件：结果 tree 与干净重放不同。
        self.repo.write("app/x.kt", "v1\nhand edited\n")
        self.repo.git("add", "-A")
        self.repo.git("commit", "-q", "-m", "Merge branch 'dev'")
        decision = self.decide(sha)
        self.assertFalse(decision.skip)
        self.assertIn("重放", decision.reason)

    def test_merge_of_feature_branch_runs_review(self):
        sha = self.repo.feature()
        self.repo.git("checkout", "-q", "-b", "other", "dev")
        self.repo.commit("app/z.kt", "z\n", "feat: z")
        self.repo.git("checkout", "-q", "agent/x")
        self.repo.git("merge", "-q", "--no-ff", "-m", "Merge branch 'other'", "other")
        decision = self.decide(sha)
        self.assertFalse(decision.skip)
        self.assertIn("按原逻辑审查", decision.reason)

    def test_octopus_merge_runs_review(self):
        sha = self.repo.feature()
        self.repo.git("checkout", "-q", "-b", "u1", "dev")
        self.repo.commit("app/u1.kt", "1\n", "feat: u1")
        self.repo.git("checkout", "-q", "-b", "u2", "dev")
        self.repo.commit("app/u2.kt", "2\n", "feat: u2")
        self.repo.git("checkout", "-q", "agent/x")
        self.repo.git("merge", "-q", "--no-ff", "-m", "octopus", "u1", "u2")
        decision = self.decide(sha)
        self.assertFalse(decision.skip)
        self.assertIn("按原逻辑审查", decision.reason)

    def test_head_already_in_upstream_skips(self):
        sha = self.repo.feature()
        self.repo.git("checkout", "-q", "dev")
        self.repo.git("merge", "-q", "--ff-only", "agent/x")
        decision = self.decide(sha)
        self.assertTrue(decision.skip)

    def test_sync_branch_that_only_brings_upstream_commits_skips(self):
        # 分支落后于 dev、且没有自己的改动：直接快进同步。
        self.repo.git("checkout", "-q", "-b", "agent/x", "dev")
        sha = self.repo.head()
        self.repo.advance_dev("app/y.kt", "y\n")
        self.repo.git("checkout", "-q", "agent/x")
        self.repo.git("merge", "-q", "--ff-only", "dev")
        decision = self.decide(sha)
        self.assertTrue(decision.skip)

    def test_too_many_new_commits_runs_review(self):
        sha = self.repo.feature()
        for i in range(MODULE.MAX_HISTORY + 1):
            self.repo.commit("app/x.kt", "v%d\n" % i, "feat: more %d" % i)
        decision = self.decide(sha)
        self.assertFalse(decision.skip)
        self.assertIn("上限", decision.reason)

    def test_missing_upstream_runs_review(self):
        sha = self.repo.feature()
        decision = MODULE.decide_sync_passthrough(
            self.repo.path, sha, self.repo.head(), ["refs/heads/nope"]
        )
        self.assertFalse(decision.skip)

    def test_missing_upstream_list_runs_review(self):
        sha = self.repo.feature()
        decision = MODULE.decide_sync_passthrough(self.repo.path, sha, self.repo.head(), [])
        self.assertFalse(decision.skip)

    def test_unrelated_upstream_cannot_justify_skip(self):
        # 传入的上游引用与合并进来的分支无关：合并父提交不是它的祖先，不能算同步。
        sha = self.repo.feature()
        self.repo.advance_dev("app/y.kt", "y\n")
        self.repo.git("checkout", "-q", "agent/x")
        self.repo.git("merge", "-q", "--no-ff", "-m", "Merge branch 'dev'", "dev")
        self.repo.git("checkout", "-q", "--orphan", "isolated")
        self.repo.write("other.txt", "x\n")
        self.repo.git("add", "-A")
        self.repo.git("commit", "-q", "-m", "chore: isolated")
        self.repo.git("checkout", "-q", "agent/x")
        decision = MODULE.decide_sync_passthrough(
            self.repo.path, sha, self.repo.head(), ["refs/heads/isolated"]
        )
        self.assertFalse(decision.skip)
        # 上游引用指错时，同步带入的提交也认不出来，判定必须退回 OCR。
        self.assertIn("按原逻辑审查", decision.reason)

    def test_worktree_leftovers_are_cleaned(self):
        sha = self.repo.feature()
        self.repo.advance_dev("app/y.kt", "y\n")
        self.repo.git("checkout", "-q", "agent/x")
        self.repo.git("merge", "-q", "--no-ff", "-m", "Merge branch 'dev'", "dev")
        self.assertTrue(self.decide(sha).skip)
        self.assertEqual(self.repo.git("worktree", "list").count("\n"), 1)


class DiscoverPrevSuccessTest(unittest.TestCase):
    """从分支的成功运行里挑出可继承的提交。"""

    def setUp(self):
        self.repo = Repo()
        self.addCleanup(self.repo.cleanup)

    def discover(self, runs, head=None):
        original = MODULE._successful_runs
        original_artifact = MODULE._has_result_artifact
        MODULE._successful_runs = lambda repo, branch: runs
        MODULE._has_result_artifact = lambda repo, run_id: run_id != 0
        self.addCleanup(setattr, MODULE, "_successful_runs", original)
        self.addCleanup(setattr, MODULE, "_has_result_artifact", original_artifact)
        return MODULE.discover_prev_success(
            "o/r", self.repo.path, head or self.repo.head(), "agent/x"
        )

    def test_skips_runs_without_artifact(self):
        sha = self.repo.feature()
        # run 0 是「成功了但没留下结果」的那种运行，不能当作审查证据。
        self.assertIsNone(self.discover([{"id": 0, "sha": sha}]))

    def test_picks_newest_ancestor_with_artifact(self):
        sha = self.repo.feature()
        self.repo.commit("app/x.kt", "v2\n", "feat: more")
        self.assertEqual(self.discover([{"id": 7, "sha": sha}]), sha)

    def test_ignores_runs_not_on_branch_history(self):
        sha = self.repo.feature()
        self.repo.git("checkout", "-q", "dev")
        self.repo.git("checkout", "-q", "-B", "agent/x", "dev")
        self.repo.commit("app/x.kt", "v2\n", "feat: rebased")
        self.assertIsNone(self.discover([{"id": 7, "sha": sha}]))

    def test_duplicate_shas_are_collapsed(self):
        sha = self.repo.feature()
        runs = [{"id": 0, "sha": sha}, {"id": 7, "sha": sha}]
        self.assertEqual(self.discover(runs), sha)

    def test_without_branch_returns_none(self):
        self.repo.feature()
        self.assertIsNone(
            MODULE.discover_prev_success("o/r", self.repo.path, self.repo.head(), "")
        )


class ArtifactCheckTest(unittest.TestCase):
    """gh 的 --jq 对字符串结果输出原始文本（不带引号），必须按行原文比对。"""

    def _run_with(self, lines):
        calls = []
        original = MODULE._gh

        def fake_gh(args):
            calls.append(args)
            return lines

        MODULE._gh = fake_gh
        self.addCleanup(setattr, MODULE, "_gh", original)
        return calls

    def test_paginated_lines_are_parsed(self):
        lines = "other-artifact\nocr-review-result-1-1\n"
        calls = self._run_with(lines)
        self.assertTrue(MODULE._has_result_artifact("o/r", 1))
        self.assertIn("--paginate", calls[0])

    def test_quoted_lines_are_not_required(self):
        # 真实 gh 不会加引号；带引号的输入按原文匹配应为 False，
        # 但绝不能像 json.loads 那样抛异常。
        calls = self._run_with('"ocr-review-result-1-1"\n')
        self.assertFalse(MODULE._has_result_artifact("o/r", 1))

    def test_only_unrelated_artifacts_is_false(self):
        self._run_with("build-log\n")
        self.assertFalse(MODULE._has_result_artifact("o/r", 1))


class SuccessfulRunsTest(unittest.TestCase):
    """分支历史成功运行的查询：分页与转义。"""

    def collect(self, pages, branch="agent/x", total=None):
        """pages: 每页过滤后的 runs；total: 该分支上的总运行数（默认按页数推算）。"""
        calls = []
        original = MODULE._gh
        total = total if total is not None else len(pages) * 100

        def fake_gh(args):
            calls.append(args)
            index = int([a for a in args if a.startswith("repos/")][0].rsplit("page=", 1)[1])
            return json.dumps({"total": total, "runs": pages[index - 1]})

        MODULE._gh = fake_gh
        self.addCleanup(setattr, MODULE, "_gh", original)
        runs = MODULE._successful_runs("o/r", branch)
        return runs, calls

    def test_branch_is_url_encoded(self):
        _, calls = self.collect([[]])
        url = [a for a in calls[0] if a.startswith("repos/")][0]
        self.assertIn("branch=agent%2Fx", url)

    def test_ampersand_in_branch_is_escaped(self):
        # 分支名里合法地可以出现 &：不转义就会注入额外的查询参数。
        _, calls = self.collect([[]], branch="dev&branch=other")
        url = [a for a in calls[0] if a.startswith("repos/")][0]
        self.assertIn("branch=dev%26branch%3Dother", url)
        self.assertNotIn("&branch=other", url)

    def test_stops_when_all_pages_read(self):
        # 一页里过滤后只剩几条，也不代表没有下一页：按 total_count 判断。
        page = [{"id": i, "sha": "s%d" % i} for i in range(3)]
        runs, calls = self.collect([page, [{"id": 9, "sha": "last"}]], total=150)
        self.assertEqual(len(calls), 2)
        self.assertEqual(len(runs), 4)

    def test_single_page_when_total_fits(self):
        page = [{"id": i, "sha": "s%d" % i} for i in range(3)]
        runs, calls = self.collect([page], total=3)
        self.assertEqual(len(calls), 1)
        self.assertEqual(len(runs), 3)

    def test_page_cap(self):
        page = [{"id": i, "sha": "s%d" % i} for i in range(100)]
        runs, calls = self.collect([page] * 12, total=5000)
        self.assertEqual(len(calls), 10)
        self.assertEqual(len(runs), 1000)


class UpstreamVolumeTest(unittest.TestCase):
    """规则 3 的主场景：分支自己零改动，只同步了大量上游提交。"""

    def test_many_upstream_commits_still_inherit(self):
        repo = Repo()
        self.addCleanup(repo.cleanup)
        sha = repo.feature()
        # 上游独立推进 100 个提交（超过 MAX_HISTORY），分支只做同步合并。
        for i in range(100):
            repo.advance_dev("upstream/%d.txt" % i, "u%d\n" % i)
        repo.git("checkout", "-q", "agent/x")
        repo.git("merge", "-q", "--no-ff", "-m", "Merge branch 'dev'", "dev")
        decision = MODULE.decide_sync_passthrough(
            repo.path, sha, repo.head(), ["refs/heads/dev"]
        )
        self.assertTrue(decision.skip, decision.reason)
        # 100 个上游提交 + 1 个同步合并提交
        self.assertIn("101", decision.reason)

    def test_too_many_own_commits_runs_review(self):
        repo = Repo()
        self.addCleanup(repo.cleanup)
        sha = repo.feature()
        for i in range(MODULE.MAX_HISTORY + 1):
            repo.commit("app/x.kt", "v%d\n" % i, "feat: own %d" % i)
        decision = MODULE.decide_sync_passthrough(
            repo.path, sha, repo.head(), ["refs/heads/dev"]
        )
        self.assertFalse(decision.skip)
        self.assertIn("上限", decision.reason)


class ReplayCapTest(unittest.TestCase):
    def test_too_many_sync_merges_runs_review(self):
        repo = Repo()
        self.addCleanup(repo.cleanup)
        sha = repo.feature()
        for i in range(MODULE.MAX_MERGE_REPLAYS + 1):
            repo.advance_dev("up/%d.txt" % i, "v%d\n" % i)
            repo.git("checkout", "-q", "agent/x")
            repo.git("merge", "-q", "--no-ff", "-m", "Merge dev %d" % i, "dev")
        decision = MODULE.decide_sync_passthrough(
            repo.path, sha, repo.head(), ["refs/heads/dev"]
        )
        self.assertFalse(decision.skip)
        self.assertIn("上限", decision.reason)

    def test_two_upstreams_still_skip(self):
        repo = Repo()
        self.addCleanup(repo.cleanup)
        sha = repo.feature()
        repo.advance_dev("up/a.txt", "a\n")
        # main 是另一条上游：这里让它停在一个较早的提交，模拟 dev/main 分叉。
        repo.git("branch", "-f", "main", "dev~1")
        repo.git("checkout", "-q", "agent/x")
        repo.git("merge", "-q", "--no-ff", "-m", "Merge dev", "dev")
        decision = MODULE.decide_sync_passthrough(
            repo.path, sha, repo.head(), ["refs/heads/dev", "refs/heads/main"]
        )
        self.assertTrue(decision.skip, decision.reason)


class RunTimeoutTest(unittest.TestCase):
    def test_timeout_is_a_failure_not_a_hang(self):
        proc = MODULE._run(["sleep", "5"], timeout=0.2)
        self.assertEqual(proc.returncode, 124)
        self.assertIn("超时", proc.stderr)

    def test_normal_command_succeeds(self):
        self.assertEqual(MODULE._run(["true"], timeout=30).returncode, 0)


class ReplayMergeTest(unittest.TestCase):
    def test_empty_parents_is_fail_closed(self):
        self.assertFalse(MODULE._replay_merge("/nonexistent", "x", []))

    def test_missing_parent_fails_closed(self):
        repo = Repo()
        self.addCleanup(repo.cleanup)
        self.assertFalse(MODULE._replay_merge(repo.path, "deadbeef", ["deadbeef"]))


class PrevSuccessTest(unittest.TestCase):
    def test_picks_newest_reviewed_commit(self):
        seen = []

        def evidence(sha):
            seen.append(sha)
            return sha == "b"

        self.assertEqual(MODULE.find_prev_success(["a", "b", "c"], evidence), "b")

    def test_returns_none_when_nothing_reviewed(self):
        self.assertIsNone(MODULE.find_prev_success(["a", "b"], lambda sha: False))

    def test_api_errors_do_not_abort_search(self):
        def evidence(sha):
            if sha == "a":
                raise RuntimeError("boom")
            return True

        self.assertEqual(MODULE.find_prev_success(["a", "b"], evidence), "b")


class CliTest(unittest.TestCase):
    def setUp(self):
        self.repo = Repo()
        self.addCleanup(self.repo.cleanup)

    def run_cli(self, *args):
        return subprocess.run(
            [sys.executable, TOOL, "sync-passthrough", "--root", self.repo.path, *args],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env={**os.environ, **GIT_ENV},
            check=False,
        )

    def test_skip_prints_notice_and_github_output(self):
        sha = self.repo.feature()
        out_file = os.path.join(self.repo.path, "github_output")
        proc = self.run_cli(
            "--prev-success",
            sha,
            "--head",
            "HEAD",
            "--upstream",
            "refs/heads/dev",
            "--github-output",
            out_file,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("::notice::", proc.stdout)
        with open(out_file, encoding="utf-8") as handle:
            body = handle.read()
        self.assertIn("skip=true", body)
        self.assertIn("reason=", body)
        # 覆盖写：同一个 key 只出现一次，不依赖重复 key 的「后者生效」。
        self.assertEqual(body.count("skip="), 1)
        self.assertEqual(body.count("reason="), 1)

    def test_default_value_is_replaced_not_duplicated(self):
        sha = self.repo.feature()
        out_file = os.path.join(self.repo.path, "github_output")
        with open(out_file, "w", encoding="utf-8") as handle:
            handle.write("skip=false\nreason=未执行判定\n")
        proc = self.run_cli(
            "--prev-success",
            sha,
            "--head",
            "HEAD",
            "--upstream",
            "refs/heads/dev",
            "--github-output",
            out_file,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        with open(out_file, encoding="utf-8") as handle:
            body = handle.read()
        self.assertEqual(body.count("skip="), 1)
        self.assertIn("skip=true", body)

    def test_run_decision_has_no_notice(self):
        self.repo.feature()
        out_file = os.path.join(self.repo.path, "github_output")
        proc = self.run_cli(
            "--prev-success",
            "HEAD",
            "--head",
            "HEAD",
            "--upstream",
            "refs/heads/dev",
            "--github-output",
            out_file,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        with open(out_file, encoding="utf-8") as handle:
            self.assertIn("skip=true", handle.read())

        proc = self.run_cli("--prev-success", "0000000", "--head", "HEAD")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertNotIn("::notice::", proc.stdout)
        payload = json.loads(proc.stdout.strip().splitlines()[0])
        self.assertEqual(payload["decision"], "run")

    def test_gh_failure_is_fail_closed(self):
        # 没有 --prev-success 也没有 --repo：直接判定为 run，绝不跳过。
        proc = self.run_cli("--head", "HEAD", "--upstream", "refs/heads/dev")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        payload = json.loads(proc.stdout.strip().splitlines()[0])
        self.assertEqual(payload["decision"], "run")


if __name__ == "__main__":
    unittest.main()

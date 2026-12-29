"""用临时 Git 提交图检查正式版门禁；模拟 Tag 对象，不在仓库里打 Tag。"""

import os
import subprocess
import tempfile
import unittest
from unittest import mock

if __package__:
    from . import verify_release_tag as guard
else:
    import verify_release_tag as guard


TAG = "v0.1.0"
MANUAL = {"GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_REF": "refs/heads/main", "INPUT_TAG": TAG}
PUSH = {"GITHUB_EVENT_NAME": "push", "GITHUB_REF": f"refs/tags/{TAG}"}


class ReleaseTagTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        repo = tempfile.TemporaryDirectory()
        cls.addClassCleanup(repo.cleanup)
        env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}

        def git(*args):
            return subprocess.check_output(
                ["git", "-c", "user.name=Test", "-c", "user.email=test@example.org", *args],
                cwd=repo.name, env=env, text=True, input="", stderr=subprocess.PIPE,
            ).strip()

        git("init", "--quiet", "--bare")
        cls.tree = git("mktree")
        cls.base = git("commit-tree", cls.tree, "-m", "base")
        cls.main = git("commit-tree", cls.tree, "-p", cls.base, "-m", "main")
        cls.side = git("commit-tree", cls.tree, "-p", cls.base, "-m", "side")
        git("update-ref", "refs/remotes/origin/main", cls.main)
        git("update-ref", f"refs/heads/{TAG}", cls.main)
        cls.git = staticmethod(git)

    def setUp(self):
        # 只模拟精确的 Tag 查找和附注对象的解引用。真实 Git 处理同名分支和祖先判定。
        self.tag_oid = None
        self.annotated = "a" * 40

        def lookup(*args):
            if self.tag_oid and args == ("show-ref", "--verify", "--hash", f"refs/tags/{TAG}"):
                return self.tag_oid
            if args == ("rev-parse", "--verify", f"{self.annotated}^{{commit}}"):
                return self.base
            return self.git(*args)

        patch = mock.patch.object(guard, "git", lookup)
        patch.start()
        self.addCleanup(patch.stop)

    def test_stable_tag_only(self):
        for tag in ("", "0.1.0", "v1.2", "v01.2.3", "v1.02.3", "v1.2.03", "v1.2.3-rc.1",
                    "v1.2.3+build", "v1.2.３", "refs/tags/v1.2.3", "v1.2.3\n", "v1.2.3\nX=1"):
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "形如"):
                guard.verify({**MANUAL, "INPUT_TAG": tag})
        self.assertTrue(guard.STABLE_TAG.fullmatch("v12.345.0"))
        with self.assertRaisesRegex(ValueError, "形如"):
            guard.verify({**PUSH, "GITHUB_REF": "refs/tags/v0.1.0-rc.1"})

    def test_version_branch_and_missing_tag_do_not_resolve(self):
        for tag in (TAG, "v9.9.9"):
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "不存在"):
                guard.verify({**MANUAL, "INPUT_TAG": tag})

    def test_tag_must_point_to_a_commit(self):
        self.tag_oid = self.tree
        with self.assertRaisesRegex(ValueError, "未指向提交"):
            guard.verify(MANUAL)

    def test_dispatch_uses_tag_not_same_named_branch_or_dispatch_sha(self):
        self.tag_oid = self.base
        self.assertEqual(guard.verify({**MANUAL, "GITHUB_SHA": self.main}), (TAG, self.base, self.base))

    def test_annotated_tag_preserves_object_and_peels_commit(self):
        self.tag_oid = self.annotated
        for env in (MANUAL, {**PUSH, "GITHUB_SHA": self.base}, {**PUSH, "GITHUB_SHA": self.annotated}):
            self.assertEqual(guard.verify(env), (TAG, self.annotated, self.base))

    def test_push_matches_main_tip(self):
        self.tag_oid = self.main
        self.assertEqual(guard.verify({**PUSH, "GITHUB_SHA": self.main}), (TAG, self.main, self.main))

    def test_off_main_is_rejected_on_both_paths(self):
        self.tag_oid = self.side
        for env in (MANUAL, {**PUSH, "GITHUB_SHA": self.side}):
            with self.assertRaisesRegex(ValueError, "origin/main"):
                guard.verify(env)

    def test_moved_deleted_or_wrong_event_ref_is_rejected(self):
        self.tag_oid = self.main
        for env in ({**PUSH, "GITHUB_SHA": self.base},
                    {**PUSH, "GITHUB_SHA": self.main, "PUSH_DELETED": "true"},
                    {**PUSH, "GITHUB_SHA": self.main, "GITHUB_REF": f"refs/heads/{TAG}"},
                    {**MANUAL, "GITHUB_REF": "refs/heads/dev"}):
            with self.subTest(env=env), self.assertRaises(ValueError):
                guard.verify(env)


if __name__ == "__main__":
    unittest.main()

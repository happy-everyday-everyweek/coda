"""用一次性 Release 模拟 gh，不向真实仓库发布、不修改本地标签。"""

import copy
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

if __package__:
    from . import publish_dev_prerelease as publisher
else:
    import publish_dev_prerelease as publisher


SHA = "a" * 40
OLD = "b" * 40
REPO = "owner/repo"
API = f"repos/{REPO}/"
UPLOAD = "https://uploads.example.invalid/assets"
TAG = "dev-latest"
FILES = ("coda-dev.apk", "coda-webui.zip", "sha256.txt", "update-dev.json")


class DevPrereleaseTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(tmp.name)
        for name in FILES:
            Path(name).write_bytes(name.encode())
        Path("notes.md").write_text("新构建", encoding="utf-8")
        self.tag = OLD
        self.release = {
            "id": 1, "tag_name": TAG, "target_commitish": OLD, "draft": False, "prerelease": True,
            "name": "旧标题", "body": "旧说明", "upload_url": UPLOAD + "{?name,label}",
            "assets": [
                {"id": i, "name": name, "label": "", "digest": OLD, "state": "uploaded"}
                for i, name in enumerate(FILES, 1)
            ],
        }
        self.original = copy.deepcopy(self.release)
        self.other_releases = []
        self.writes = []
        self.after_write = {}
        self.ignore_write = self.fail_after = self.corrupt_staged = None

    def gh(self, command, path, *args, **fields):
        self.assertEqual(command, "api")
        if path == UPLOAD:
            name = args[args.index("--input") + 1]
            params = dict(args[i + 1].split("=", 1) for i, arg in enumerate(args) if arg == "-f")
            self.assertTrue(params["name"].startswith("staged-"))
            self.assertTrue(params["name"].endswith(name))
            self.assertEqual(params["label"], f"{name} @ {SHA}")
            asset = {
                **params, "id": 100 + FILES.index(name), "state": "uploaded",
                "digest": "sha256:" + hashlib.sha256(Path(name).read_bytes()).hexdigest(),
            }
            if self.corrupt_staged and name == "coda-dev.apk":
                asset[self.corrupt_staged] = OLD
            self.release["assets"].append(asset)
            operation = f"upload {name}"
            if self.fail_after == operation:
                asset["state"] = "starter"
            result = asset
        else:
            self.assertTrue(path.startswith(API))
            path = path.removeprefix(API)
            flag, method = args
            self.assertEqual(flag, "-X")
            if method == "GET":
                return json.dumps(self.read(path))
            operation, result = self.write(method, path, fields)
        # 并发修改只影响后续读到的状态，不改变服务端已经生成的响应。
        response = json.dumps(result) if result is not None else ""
        self.writes.append(operation)
        if operation in self.after_write:
            self.after_write.pop(operation)()
        if self.fail_after == operation:
            self.fail_after = None  # 写入后丢失响应，回滚请求仍可成功。
            raise subprocess.CalledProcessError(1, operation)
        return response

    def read(self, path):
        if path == "git/ref/heads/dev":
            return {"object": {"sha": SHA}}
        if path == f"git/matching-refs/tags/{TAG}":
            return [{"ref": f"refs/tags/{TAG}", "object": {"sha": self.tag}}] if self.tag else []
        if path == f"releases/tags/{TAG}":
            if not self.release or self.release["draft"]:
                raise subprocess.CalledProcessError(1, "gh", output=json.dumps({"status": "404"}))
            return self.release
        if path.startswith("releases?per_page=100&page="):
            start = (int(path.rsplit("=", 1)[1]) - 1) * 100
            releases = self.other_releases + ([self.release] if self.release else [])
            return releases[start:start + 100]
        if path == "releases/1":
            return self.release
        self.fail(path)

    def write(self, method, path, fields):
        if path in ("git/refs", f"git/refs/tags/{TAG}"):
            if method == "POST":
                self.assertEqual(fields["ref"], f"refs/tags/{TAG}")
                self.assertIsNone(self.tag)
            elif method == "PATCH":
                self.assertIs(fields["force"], True)
            else:
                self.assertEqual(method, "DELETE")
            if self.ignore_write != "tag":
                self.tag = fields.get("sha")
            return "tag", None
        if path == "releases" and method == "POST":
            self.assertTrue(fields["draft"])
            self.release = {**fields, "id": 1, "assets": [], "upload_url": UPLOAD + "{?name,label}"}
            return "draft", self.release
        if path == "releases/1":
            if method == "DELETE":
                self.release = None
                return "delete draft", None
            self.assertEqual(method, "PATCH")
            self.assertEqual(fields.get("tag_name", TAG), TAG)
            op = "target" if "target_commitish" in fields else "notes"
            if self.ignore_write != op:
                self.release.update(fields)
            return op, self.release
        if path.startswith("releases/assets/"):
            assets = self.release["assets"]
            asset = next(a for a in assets if a["id"] == int(path.split("/")[-1]))
            if method == "DELETE":
                assets.remove(asset)
                return "delete " + asset["name"], None
            self.assertEqual(method, "PATCH")
            name = fields["name"]
            self.assertNotIn(name, [a["name"] for a in assets if a is not asset])
            asset.update(fields)
            return f"rename {name}", asset
        self.fail(path)

    def publish(self, sha=SHA):
        with mock.patch.object(publisher, "gh", self.gh):
            publisher.publish(REPO, sha)

    def assert_restored(self):
        self.assertEqual(self.tag, OLD)
        self.assertEqual(self.release, self.original)

    def test_existing_release_stages_then_swaps_manifest_last(self):
        self.publish()
        self.assertEqual(self.tag, SHA)
        self.assertEqual(self.release["target_commitish"], SHA)
        self.assertEqual(self.release["body"], "新构建")
        self.assertEqual(self.writes[:2], ["target", "tag"])
        self.assertCountEqual(self.writes[2:6], [f"upload {name}" for name in FILES])
        self.assertEqual(self.writes[-6:-4], ["rename update-dev.json", "notes"])
        self.assertTrue(all(op.startswith("delete backup-") for op in self.writes[-4:]))
        self.assertCountEqual([a["name"] for a in self.release["assets"]], FILES)
        for asset in self.release["assets"]:
            self.assertEqual(asset["label"], f"{asset['name']} @ {SHA}")

    def test_first_publication_uses_draft_until_verified(self):
        self.tag = self.release = None
        self.publish()
        self.assertEqual(self.tag, SHA)
        self.assertEqual(self.release["target_commitish"], SHA)
        self.assertFalse(self.release["draft"])
        self.assertEqual(self.writes[:2], ["draft", "tag"])
        self.assertEqual(self.writes[-2:], ["rename update-dev.json", "notes"])

    def test_stale_run_does_not_write(self):
        self.publish(OLD)
        self.assertEqual(self.writes, [])

    def test_ignored_target_edit_keeps_tag_and_assets(self):
        self.ignore_write = "target"
        with self.assertRaisesRegex(SystemExit, TAG):
            self.publish()
        self.assertEqual(self.writes, ["target"])
        self.assert_restored()

    def test_ignored_target_does_not_undo_concurrent_move_to_requested_sha(self):
        def other_writer():
            self.tag = SHA

        self.ignore_write = "target"
        self.after_write["target"] = other_writer
        with self.assertRaisesRegex(SystemExit, TAG):
            self.publish()
        self.assertEqual(self.tag, SHA)
        self.assertEqual(self.writes, ["target"])

    def test_ignored_target_does_not_revert_unattempted_notes(self):
        self.ignore_write = "target"
        edits = {"name": "其他标题", "body": "新构建", "prerelease": False}
        self.after_write["target"] = lambda: self.release.update(edits)
        with self.assertRaisesRegex(SystemExit, TAG):
            self.publish()
        self.assertEqual(self.release, {**self.original, **edits})
        self.assertEqual(self.writes, ["target"])

    def test_lost_notes_response_restores_only_fields_still_matching_our_write(self):
        self.release["prerelease"] = self.original["prerelease"] = False
        self.fail_after = "notes"
        self.after_write["notes"] = lambda: self.release.update(body="并发修改")
        with self.assertRaises(subprocess.CalledProcessError):
            self.publish()
        self.assertEqual(self.tag, OLD)
        self.assertEqual(self.release, {**self.original, "body": "并发修改"})

    def test_ignored_tag_edit_restores_target_before_upload(self):
        self.ignore_write = "tag"
        with self.assertRaisesRegex(SystemExit, TAG):
            self.publish()
        self.assertFalse(any(op.startswith("upload") for op in self.writes))
        self.assert_restored()

    def test_lost_tag_response_restores_previous_ref_before_upload(self):
        for tag in (None, OLD):
            with self.subTest(tag=tag):
                self.tag = tag
                self.fail_after = "tag"
                with self.assertRaises(subprocess.CalledProcessError):
                    self.publish()
                self.assertFalse(any(op.startswith("upload") for op in self.writes))
                self.assertEqual(self.tag, tag)
                self.assertEqual(self.release, self.original)

    def test_rejected_tag_creation_keeps_concurrent_ref_at_same_sha(self):
        self.tag = None
        write = self.write

        def conflict(method, path, fields):
            if method == "POST" and path == "git/refs":
                self.tag = SHA  # 另一个发布者先创建了同一标签。
                raise subprocess.CalledProcessError(1, "gh", output=json.dumps({"status": "422"}))
            return write(method, path, fields)

        with mock.patch.object(self, "write", conflict):
            with self.assertRaises(subprocess.CalledProcessError):
                self.publish()
        self.assertEqual(self.tag, SHA)
        self.assertEqual(self.writes, ["target", "target"])
        self.assertEqual(self.release, self.original)

    def test_rollback_leaves_concurrent_tag_move_alone(self):
        def moved_elsewhere(*args):
            self.tag = "c" * 40
            raise RuntimeError("other writer")

        with mock.patch.object(publisher, "replace_assets", moved_elsewhere):
            with self.assertRaisesRegex(RuntimeError, "other writer"):
                self.publish()
        self.assertEqual(self.tag, "c" * 40)

    def test_apk_failure_cleans_partial_uploads_without_renaming_live_assets(self):
        self.fail_after = "upload coda-dev.apk"
        with self.assertRaises(subprocess.CalledProcessError):
            self.publish()
        self.assertIn("upload coda-webui.zip", self.writes)
        self.assertFalse(any(op.startswith("rename") for op in self.writes))
        self.assert_restored()

    def test_failed_first_upload_removes_only_new_tag_and_draft(self):
        for tag in (None, OLD):
            with self.subTest(tag=tag):
                self.release = None
                self.tag = tag
                self.fail_after = "upload coda-dev.apk"
                with self.assertRaises(subprocess.CalledProcessError):
                    self.publish()
                self.assertIsNone(self.release)
                self.assertEqual(self.tag, tag)

    def assert_takeover_untouched(self, operation, take_over, rejected_status=None):
        self.tag = self.release = None
        self.writes.clear()
        self.fail_after = operation
        snapshot = {}

        def other_writer():
            take_over()
            snapshot.update(release=copy.deepcopy(self.release), writes=self.writes.copy())
            if rejected_status:
                raise subprocess.CalledProcessError(1, "gh", output=json.dumps({"status": rejected_status}))

        self.after_write[operation] = other_writer
        with self.assertRaises(subprocess.CalledProcessError):
            self.publish()
        self.assertEqual(self.tag, SHA)
        self.assertEqual(self.release, snapshot["release"])
        self.assertEqual(self.writes, snapshot["writes"])

    def test_failed_first_upload_keeps_draft_taken_over_by_another_writer(self):
        # 即使并发发布的内容恰好和计划相同，本次也还没尝试公开草稿。
        published = {"draft": False, "name": "开发预览版", "body": "新构建"}
        for edits in (published, {"name": "其他草稿"}, {"body": "他人说明"}, {"id": 2}):
            with self.subTest(edits=edits):
                self.assert_takeover_untouched("upload coda-dev.apk", lambda: self.release.update(edits))

    def test_first_upload_keeps_peer_asset_with_same_staged_name(self):
        def relabel():
            self.release["assets"][-1]["label"] = "其他上传"

        self.assert_takeover_untouched("upload coda-dev.apk", relabel)
        self.assert_takeover_untouched("upload coda-dev.apk", lambda: None, rejected_status=422)

    def test_replaced_staged_asset_stops_first_swap(self):
        self.release = None
        self.after_write["upload update-dev.json"] = lambda: self.release["assets"][-1].update(id=200)
        with self.assertRaisesRegex(SystemExit, TAG):
            self.publish()
        self.assertEqual(self.tag, SHA)
        self.assertEqual(self.release["assets"][-1]["id"], 200)
        self.assertEqual(self.writes[-1], "upload update-dev.json")

    def test_lost_first_publish_response_keeps_peer_edits_and_assets(self):
        changes = {
            "body": lambda: self.release.update(body="并发修改"),
            "add": lambda: self.release["assets"].append({"id": 200, "name": "peer.zip"}),
            "replace": lambda: self.release["assets"][0].update(id=200),
            "relabel": lambda: self.release["assets"][0].update(label="并发修改"),
            "remove": lambda: self.release["assets"].pop(),
        }
        for change, take_over in changes.items():
            with self.subTest(change=change):
                self.assert_takeover_untouched("notes", take_over)

    def test_failed_first_rename_or_publication_removes_unchanged_release(self):
        for operation in ("rename coda-dev.apk", "notes"):
            with self.subTest(operation=operation):
                self.tag = self.release = None
                self.fail_after = operation
                with self.assertRaises(subprocess.CalledProcessError):
                    self.publish()
                self.assertIsNone(self.release)
                self.assertIsNone(self.tag)

    def test_rejected_first_rename_keeps_peer_rename_of_same_asset(self):
        # 另一发布者已将同一暂存附件改成正式名，本次 PATCH 明确被拒绝。
        for status in (403, 422):
            with self.subTest(status=status):
                self.assert_takeover_untouched("rename coda-dev.apk", lambda: None, rejected_status=status)

    def test_rejected_first_publish_keeps_concurrent_publication(self):
        # 服务端已有同样内容，但本次 PATCH 明确被拒绝。
        self.assert_takeover_untouched("notes", lambda: None, rejected_status=422)
        self.assertFalse(self.release["draft"])

    def test_lost_draft_response_removes_only_matching_draft(self):
        def other_releases():
            # 首页放满其他发布，只有第二页的本次草稿可删除。
            self.other_releases = [
                {**self.release, "id": 2, "draft": False},
                {**self.release, "id": 3, "tag_name": "other"},
                {**self.release, "id": 4, "target_commitish": OLD},
            ] + [{**self.release, "id": i, "name": "其他草稿"} for i in range(5, 102)]

        self.release = None
        self.fail_after = "draft"
        self.after_write["draft"] = other_releases
        with self.assertRaises(subprocess.CalledProcessError):
            self.publish()
        self.assertIsNone(self.release)
        self.assertRegex(self.other_releases[0]["name"], rf"^staged-{TAG}-[0-9a-f]{{32}}$")
        self.assertEqual(self.tag, OLD)
        self.assertEqual(self.writes, ["draft", "delete draft"])

    def test_lost_draft_response_keeps_draft_published_after_listing(self):
        self.release = None
        self.fail_after = "draft"
        read = self.read

        def published(path):
            if path == "releases/1":
                self.release["draft"] = False
            return read(path)

        with mock.patch.object(self, "read", published):
            with self.assertRaises(subprocess.CalledProcessError):
                self.publish()
        self.assertFalse(self.release["draft"])
        self.assertEqual(self.writes, ["draft"])

    def test_lost_draft_response_keeps_draft_with_peer_asset(self):
        self.release = None
        self.fail_after = "draft"
        peer = {"id": 200, "name": "peer.zip"}
        self.after_write["draft"] = lambda: self.release["assets"].append(peer)
        with self.assertRaises(subprocess.CalledProcessError):
            self.publish()
        self.assertEqual(self.writes, ["draft"])
        self.assertEqual(self.release["assets"], [peer])

    def test_invalid_staged_asset_does_not_replace_live_assets(self):
        for field in ("label", "digest", "state"):
            with self.subTest(field=field):
                self.corrupt_staged = field
                with self.assertRaisesRegex(SystemExit, "coda-dev.apk"):
                    self.publish()
                self.assertFalse(any(op.startswith("rename") for op in self.writes))
                self.assert_restored()

    def test_partial_swap_and_notes_failure_restore_all_original_ids(self):
        for op in ("rename coda-dev.apk", "rename update-dev.json", "notes"):
            with self.subTest(op=op):
                self.fail_after = op
                with self.assertRaises(subprocess.CalledProcessError):
                    self.publish()
                self.assert_restored()

    def test_bad_live_apk_stops_manifest_swap_and_restores_backups(self):
        read = self.read

        def corrupt_apk(path):
            result = read(path)
            if path == "releases/1" and self.writes[-1:] == ["rename coda-dev.apk"]:
                apk = next(a for a in result["assets"] if a["name"] == "coda-dev.apk")
                apk["digest"] = OLD
            return result

        with mock.patch.object(self, "read", corrupt_apk):
            with self.assertRaisesRegex(SystemExit, "coda-dev.apk"):
                self.publish()
        self.assertNotIn("rename update-dev.json", self.writes)
        self.assert_restored()

"""只模拟 gh，不向真实仓库发布、不修改本地标签。"""

import json
import subprocess
import unittest
from unittest import mock

if __package__:
    from . import publish_dev_prerelease as publisher
else:
    import publish_dev_prerelease as publisher


SHA = "a" * 40
OLD = "b" * 40
REPO = "owner/repo"
API = f"repos/{REPO}"
TAG = "dev-latest"
FILES = ("coda-dev.apk", "coda-webui.zip", "sha256.txt", "update-dev.json")


class DevPrereleaseTest(unittest.TestCase):
    def setUp(self):
        self.tag = OLD
        self.target = OLD
        self.ignore_write = None
        self.assets = [
            {"name": name, "label": f"{name} @ {SHA}", "digest": f"sha256:{name}"}
            for name in FILES
        ]
        self.writes = []

    def gh(self, command, path, *args):
        if command == "release" or args:
            self.writes.append((command, path, *args))
            if command == "api" and self.ignore_write != "tag":
                self.tag = next(arg[4:] for arg in args if arg.startswith("sha="))
            if "--target" in args and self.ignore_write != "target":
                self.target = args[args.index("--target") + 1]
            return ""
        if path == f"{API}/git/ref/heads/dev":
            return json.dumps({"object": {"sha": SHA}})
        if path == f"{API}/git/matching-refs/tags/{TAG}":
            tag = {"ref": f"refs/tags/{TAG}", "object": {"sha": self.tag}}
            return json.dumps([tag] if self.tag else [])
        if path == f"{API}/git/ref/tags/{TAG}":
            return json.dumps({"object": {"sha": self.tag}})
        if path == f"{API}/releases/tags/{TAG}":
            if not self.target:
                raise subprocess.CalledProcessError(1, "gh", output=json.dumps({"status": "404"}))
            return json.dumps({"target_commitish": self.target, "assets": self.assets})
        self.fail(path)

    def publish(self, sha=SHA):
        with mock.patch.object(publisher, "gh", self.gh), mock.patch.object(
            publisher, "digest", lambda name: f"sha256:{name}"
        ):
            publisher.publish(REPO, sha)

    def test_existing_release_moves_tag_and_labels_each_asset(self):
        self.publish()
        tag, target, upload, notes = self.writes
        self.assertEqual(tag, (
            "api", f"{API}/git/refs/tags/{TAG}", "-X", "PATCH", "-f", f"sha={SHA}", "-F", "force=true",
        ))
        self.assertEqual(target, ("release", "edit", TAG, "--target", SHA))
        self.assertEqual(upload[:3], ("release", "upload", TAG))
        self.assertIn("--clobber", upload)
        self.assertIn("--notes-file", notes)
        for name in FILES:
            self.assertIn(f"{name}#{name} @ {SHA}", upload)

    def test_first_publication_creates_tag_and_release(self):
        self.tag = self.target = None
        self.publish()
        tag, release = self.writes
        self.assertEqual(tag, (
            "api", f"{API}/git/refs", "-f", f"ref=refs/tags/{TAG}", "-f", f"sha={SHA}",
        ))
        self.assertEqual(release[:3], ("release", "create", TAG))
        self.assertEqual(release[release.index("--target") + 1], SHA)
        for name in FILES:
            self.assertIn(f"{name}#{name} @ {SHA}", release)

    def test_stale_run_does_not_write(self):
        self.publish(OLD)
        self.assertEqual(self.writes, [])

    def test_failed_tag_verification_does_not_replace_assets(self):
        self.ignore_write = "tag"
        with self.assertRaisesRegex(SystemExit, TAG):
            self.publish()
        self.assertEqual(len(self.writes), 1)

    def test_failed_target_verification_does_not_replace_assets(self):
        self.ignore_write = "target"
        with self.assertRaisesRegex(SystemExit, TAG):
            self.publish()
        self.assertEqual([command[1] for command in self.writes if command[0] == "release"], ["edit"])

    def test_stale_asset_fails_publication(self):
        for field in ("label", "digest"):
            with self.subTest(field=field), mock.patch.dict(self.assets[0], {field: OLD}):
                with self.assertRaisesRegex(SystemExit, "coda-dev.apk"):
                    self.publish()

"""构建之后再运行工具测试，不得覆盖或清理已经可以打包的产物。"""

import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest


class BuildIsolationTest(unittest.TestCase):
    def test_discovery_preserves_existing_artifacts(self):
        # 在一次性仓库中跑真实的测试入口，即使隔离失效也不会伤到本地构建。
        tools = pathlib.Path(__file__).resolve().parent
        with tempfile.TemporaryDirectory() as td:
            repo = pathlib.Path(td)
            (repo / "tools").mkdir()
            for name in (
                "test_build_wheels.py", "test_sync_maibot_core.py", "wheel_helpers.py",
                "build-jiter-wheel.py", "build-pydantic-wheel.py", "build-rpds-wheel.py",
                "sync-maibot-core.sh", "build-android-wheels.sh",
            ):
                shutil.copyfile(tools / name, repo / "tools" / name)

            app = repo / "app"
            artifacts = {
                "wheels/jiter-0.18.0-cp312-cp312-android_26_arm64_v8a.whl": b"native jiter",
                "wheels/pydantic_core-2.51.0-cp312-cp312-android_26_arm64_v8a.whl": b"native pydantic",
                "wheels/rpds_py-0.25.0-py3-none-any.whl": b"built rpds",
                "build/maibot-core/src/lite_runtime.py": b"production runtime",
            }
            for name, data in artifacts.items():
                (app / name).parent.mkdir(parents=True, exist_ok=True)
                (app / name).write_bytes(data)

            # 脚本会解析符号链接；覆盖 macOS 等平台上 TMPDIR 和真实路径不同的情况。
            (repo / "tmp").mkdir()
            alias = repo / "tmp-link"
            alias.symlink_to(repo / "tmp", target_is_directory=True)
            result = subprocess.run(
                [sys.executable, "-m", "unittest", "discover", "-s", "tools"],
                cwd=repo, env={**os.environ, "TMPDIR": str(alias)}, capture_output=True, text=True,
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual({
                p.relative_to(app).as_posix(): p.read_bytes()
                for p in app.rglob("*") if p.is_file()
            }, artifacts)

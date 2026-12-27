"""原地更新 dev-latest，核对远端标签、Release 目标与每个附件的来源。"""

import hashlib
import json
import os
import subprocess

TAG = "dev-latest"
ASSETS = ("coda-dev.apk", "coda-webui.zip", "sha256.txt", "update-dev.json")


def gh(*args):
    return subprocess.check_output(["gh", *args], text=True)


def digest(name):
    sha = hashlib.sha256()
    with open(name, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            sha.update(chunk)
    return "sha256:" + sha.hexdigest()


def publish(repo, sha):
    def api(path):
        return json.loads(gh("api", f"repos/{repo}/{path}"))

    def verify_tag():
        actual = api(f"git/ref/tags/{TAG}")["object"]["sha"]
        if actual != sha:
            raise SystemExit(f"{TAG} 指向 {actual}，期望 {sha}")

    if api("git/ref/heads/dev")["object"]["sha"] != sha:
        print(f"dev 已更新，跳过旧构建 {sha}")
        return

    # 保留固定文件名和下载地址；在每个附件自己的 label 中记录完整提交。
    expected = {name: (f"{name} @ {sha}", digest(name)) for name in ASSETS}
    uploads = [f"{name}#{label}" for name, (label, _) in expected.items()]
    release_path = f"releases/tags/{TAG}"
    try:
        release = api(release_path)
    except subprocess.CalledProcessError as exc:
        if json.loads(exc.output).get("status") != "404":
            raise
        release = None

    # --target 不会移动已有 Git 标签。首次发布时也可能已有同名标签。
    ref = f"refs/tags/{TAG}"
    refs = api(f"git/matching-refs/tags/{TAG}")
    current = next((r["object"]["sha"] for r in refs if r["ref"] == ref), None)
    if current is None:
        gh("api", f"repos/{repo}/git/refs", "-f", f"ref={ref}", "-f", f"sha={sha}")
    elif current != sha:
        gh("api", f"repos/{repo}/git/{ref}", "-X", "PATCH", "-f", f"sha={sha}", "-F", "force=true")
    verify_tag()

    options = ("--title", "开发预览版", "--notes-file", "notes.md", "--prerelease", "--target", sha)
    if release is None:
        gh("release", "create", TAG, *uploads, "--verify-tag", *options)
    else:
        # 保留 Release 和固定链接，不删除重建。先确认目标可更新再覆盖附件。
        if release["target_commitish"] != sha:
            gh("release", "edit", TAG, "--target", sha)
            if api(release_path)["target_commitish"] != sha:
                raise SystemExit(f"{TAG} Release 目标未更新到 {sha}")
        gh("release", "upload", TAG, *uploads, "--clobber")
        gh("release", "edit", TAG, *options)

    verify_tag()
    published = api(release_path)
    if published["target_commitish"] != sha:
        raise SystemExit(f"{TAG} Release 目标与 {sha} 不一致")
    assets = {a["name"]: (a["label"], a["digest"]) for a in published["assets"]}
    for name, metadata in expected.items():
        if assets.get(name) != metadata:
            raise SystemExit(f"{name} 缺失或来源提交、SHA-256 不匹配")


if __name__ == "__main__":
    publish(os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_SHA"])

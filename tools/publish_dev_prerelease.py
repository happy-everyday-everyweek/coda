"""原地更新 dev-latest，核对远端标签、Release 目标与每个附件的来源。"""

from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import subprocess
import uuid

TAG = "dev-latest"
REF = f"refs/tags/{TAG}"
MANIFEST = "update-dev.json"
# 先换其他附件，再换 APK，最后才让客户端看到新清单。
ASSETS = {
    "coda-webui.zip": "application/zip",
    "sha256.txt": "text/plain; charset=utf-8",
    "coda-dev.apk": "application/vnd.android.package-archive",
    MANIFEST: "application/json",
}


def gh(*args, **fields):
    # 说明可能很长；不把正文放进命令行参数。
    if fields:
        args += ("-H", "Content-Type: application/json", "--input", "-")
    return subprocess.check_output(
        ["gh", *args], text=True, input=json.dumps(fields) if fields else None,
    )


def digest(name):
    sha = hashlib.sha256()
    with open(name, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            sha.update(chunk)
    return "sha256:" + sha.hexdigest()


def read_tag(api):
    refs = api(f"git/matching-refs/tags/{TAG}")
    return next((r["object"]["sha"] for r in refs if r["ref"] == REF), None)


def move_tag(api, old, new):
    if new is None:
        api(f"git/{REF}", "DELETE")
    elif old is None:
        api("git/refs", "POST", ref=REF, sha=new)
    elif old != new:
        api(f"git/{REF}", "PATCH", sha=new, force=True)
    if read_tag(api) != new:
        raise SystemExit(f"{TAG} 标签未指向 {new}")


def restore_tag(api, sha, previous):
    # 只回退自己移到 sha 的标签，不覆盖其他发布者后续写入的值。
    if read_tag(api) == sha:
        move_tag(api, sha, previous)


def verify_target(release, sha):
    if release["target_commitish"] != sha:
        raise SystemExit(f"{TAG} Release 目标未更新到 {sha}")


def restore_release(api, path, sha, previous):
    current = api(path)
    if current["target_commitish"] not in (sha, previous["target_commitish"]):
        return
    if any(current[k] != v for k, v in previous.items()):
        api(path, "PATCH", tag_name=TAG, **previous)
        verify_target(api(path), previous["target_commitish"])


def verify_assets(release, expected, prefix=""):
    assets = {a["name"]: a for a in release["assets"]}
    for name, metadata in expected.items():
        asset = assets.get(prefix + name)
        if not asset or asset["state"] != "uploaded" or (asset["label"], asset["digest"]) != metadata:
            raise SystemExit(f"{name} 缺失或来源提交、SHA-256 不匹配")
    return {name: assets[prefix + name]["id"] for name in expected}


def replace_assets(api, release, expected, rollback):
    path = f"releases/{release['id']}"
    upload_url = release["upload_url"].split("{")[0]
    previous = {a["name"]: a["id"] for a in release["assets"] if a["name"] in expected}
    batch = uuid.uuid4().hex
    prefix = f"staged-{batch}-"

    def rename(asset_id, name):
        asset = api(f"releases/assets/{asset_id}", "PATCH", name=name)
        if asset["name"] != name:
            raise SystemExit(f"附件 {asset_id} 未改名为 {name}")

    def remove_staged():
        # 上传中断时服务端也可能留下没有返回 ID 的 starter 附件。
        for asset in api(path)["assets"]:
            if asset["name"].startswith(prefix):
                api(f"releases/assets/{asset['id']}", "DELETE")

    rollback.callback(remove_staged)
    for name, content_type in ASSETS.items():
        # --input 读取原始文件，-f 字段作为上传 URL 的查询参数。
        gh(
            "api", upload_url, "--input", name, "-H", f"Content-Type: {content_type}",
            "-f", f"name={prefix}{name}", "-f", f"label={expected[name][0]}",
        )
    staged = verify_assets(api(path), expected, prefix)

    # 固定链接仅在两次改名之间短暂不可用。先登记逆操作，覆盖写入成功但响应丢失的情况。
    for name, asset_id in staged.items():
        if name == MANIFEST:
            verify_assets(api(path), {k: v for k, v in expected.items() if k != MANIFEST})
        if name in previous:
            rollback.callback(rename, previous[name], name)
            rename(previous[name], f"backup-{batch}-{name}")
        rollback.callback(rename, asset_id, prefix + name)
        rename(asset_id, name)
    return previous


def publish(repo, sha):
    def api(path, method="GET", **fields):
        output = gh("api", f"repos/{repo}/{path}", "-X", method, **fields)
        return json.loads(output) if output else None

    if api("git/ref/heads/dev")["object"]["sha"] != sha:
        print(f"dev 已更新，跳过旧构建 {sha}")
        return

    notes = Path("notes.md").read_text(encoding="utf-8")
    expected = {name: (f"{name} @ {sha}", digest(name)) for name in ASSETS}
    release_path = f"releases/tags/{TAG}"
    try:
        release = api(release_path)
    except subprocess.CalledProcessError as exc:
        if not exc.output or json.loads(exc.output).get("status") != "404":
            raise
        release = None

    previous_tag = read_tag(api)
    with ExitStack() as rollback:
        if previous_tag != sha:
            rollback.callback(restore_tag, api, sha, previous_tag)
        if release is None:
            # 首次发布先建草稿；失败只清理本次创建的 Release，不删已有 Release。
            release = api(
                "releases", "POST", tag_name=TAG, target_commitish=sha, draft=True, prerelease=True,
            )
            path = f"releases/{release['id']}"
            rollback.callback(api, path, "DELETE")
        else:
            path = f"releases/{release['id']}"
            previous = {k: release[k] for k in ("name", "body", "prerelease", "target_commitish")}
            rollback.callback(restore_release, api, path, sha, previous)
            if release["target_commitish"] != sha:
                api(path, "PATCH", tag_name=TAG, target_commitish=sha)
        # 已有标签时 GitHub 可能忽略 target_commitish。先回读确认，再移动标签。
        verify_target(api(path), sha)
        move_tag(api, previous_tag, sha)
        backups = replace_assets(api, release, expected, rollback)
        api(path, "PATCH", tag_name=TAG, name="开发预览版", body=notes, prerelease=True, draft=False)

        published = api(release_path)
        if published["id"] != release["id"] or read_tag(api) != sha:
            raise SystemExit(f"{TAG} 标签或 Release 已变化")
        verify_target(published, sha)
        verify_assets(published, expected)
        rollback.pop_all()

    # 核验全部通过才删除备份；清理失败不能再回滚已经提交的发布。
    for asset_id in backups.values():
        try:
            api(f"releases/assets/{asset_id}", "DELETE")
        except subprocess.CalledProcessError:
            print(f"::warning::请手动清理 {TAG} 的备份附件 {asset_id}")


if __name__ == "__main__":
    publish(os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_SHA"])

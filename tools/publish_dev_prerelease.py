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
# 明确拒绝写入的状态。超时、5xx 或丢失响应都不能说明写入未生效。
REJECTED = {400, 401, 403, 404, 409, 422}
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


def api_status(exc):
    try:
        return int(json.loads(exc.output)["status"])
    except (TypeError, ValueError, KeyError):
        return None


def digest(name):
    sha = hashlib.sha256()
    with open(name, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            sha.update(chunk)
    return "sha256:" + sha.hexdigest()


def read_tag(api):
    refs = api(f"git/matching-refs/tags/{TAG}")
    return next((r["object"]["sha"] for r in refs if r["ref"] == REF), None)


def move_tag(api, old, new, rollback=None):
    try:
        if new is None:
            api(f"git/{REF}", "DELETE")
        elif old is None:
            api("git/refs", "POST", ref=REF, sha=new)
        elif old != new:
            api(f"git/{REF}", "PATCH", sha=new, force=True)
    except subprocess.CalledProcessError as exc:
        if old is None and api_status(exc) in REJECTED:
            # POST 被拒绝时，即使标签恰好指向 new，也不是本次创建的。
            rollback = None
        raise
    finally:
        if rollback is not None and old != new:
            rollback.callback(restore_tag, api, new, old)
    if read_tag(api) != new:
        raise SystemExit(f"{TAG} 标签未指向 {new}")


def restore_tag(api, sha, previous):
    # 只回退自己移到 sha 的标签，不覆盖其他发布者后续写入的值。
    if read_tag(api) == sha:
        move_tag(api, sha, previous)


def verify_target(release, sha):
    if release["target_commitish"] != sha:
        raise SystemExit(f"{TAG} Release 目标未更新到 {sha}")


def patch_release(api, release, rollback, **fields):
    path = f"releases/{release['id']}"

    def restore():
        current = api(path)
        target = fields.get("target_commitish", release["target_commitish"])
        if current["tag_name"] != TAG or current["target_commitish"] != target:
            return
        # 只还原这次 PATCH 尝试修改、且此后未被别人改写的字段。
        previous = {
            k: release[k] for k, v in fields.items() if current[k] == v and release[k] != v
        }
        if previous:
            api(path, "PATCH", **previous)
            if "target_commitish" in previous:
                verify_target(api(path), previous["target_commitish"])

    if not release["draft"]:  # 首次发布的清理由创建草稿时登记的回调负责。
        rollback.callback(restore)
    api(path, "PATCH", tag_name=TAG, **fields)


def matches(record, fields):
    return all(record.get(k) == v for k, v in fields.items())


class CreatedRelease:
    """首次发布时，草稿、附件和标签只能一起回滚。"""

    def __init__(self, release_id, draft):
        self.id = release_id
        self.draft = draft
        self.publication = None
        self.assets = {}
        self.unconfirmed_upload = self.renaming = None
        self.tag_rollback = ExitStack()

    def owns(self, current):
        if current["id"] != self.id:
            return False
        if current["draft"]:
            if not matches(current, self.draft) or current.get("body"):
                return False
        elif not self.publication or not matches(current, {**self.draft, **self.publication}):
            return False

        remaining = self.assets.copy()
        pending = self.unconfirmed_upload
        for asset in current["assets"]:
            # 丢失响应的上传没有已知 ID；只接受该次唯一暂存名，starter 可能还没有摘要。
            if pending and asset["name"] == pending["name"]:
                if asset["state"] == "starter" and asset.get("label") in (None, pending["label"]):
                    continue
                if matches(asset, pending):
                    continue
            fields = remaining.pop(asset["id"], None)
            if fields is None:
                return False
            # 改名响应丢失时，同一 ID 可能仍用暂存名，也可能已换成正式名。
            if self.renaming == (asset["id"], asset["name"]):
                fields = {**fields, "name": asset["name"]}
            if not matches(asset, fields):
                return False
        return not remaining

    def rollback(self, api):
        path = f"releases/{self.id}"
        if self.owns(api(path)):
            # 删除 Release 会一并清理附件，不单独改名或删除；接手后也不能撤销标签。
            api(path, "DELETE")
            self.tag_rollback.close()


def remove_unconfirmed_draft(api, draft):
    # 草稿不能按标签查找。按本次唯一名称和创建参数匹配，删除前再按 ID 复核。
    page = 1
    while True:
        releases = api(f"releases?per_page=100&page={page}")
        for release in releases:
            if matches(release, draft):
                CreatedRelease(release["id"], draft).rollback(api)
                return
        if len(releases) < 100:
            return
        page += 1


def verify_assets(release, expected, prefix=""):
    assets = {a["name"]: a for a in release["assets"]}
    for name, metadata in expected.items():
        asset = assets.get(prefix + name)
        if not asset or asset["state"] != "uploaded" or (asset["label"], asset["digest"]) != metadata:
            raise SystemExit(f"{name} 缺失或来源提交、SHA-256 不匹配")
    return {name: assets[prefix + name]["id"] for name in expected}


def read_release(api, path, created):
    current = api(path)
    if created and not created.owns(current):
        raise SystemExit(f"{TAG} 草稿或附件已变化")
    return current


def replace_assets(api, release, expected, rollback, created):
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

    if not created:
        rollback.callback(remove_staged)
    for name, content_type in ASSETS.items():
        # --input 读取原始文件，-f 字段作为上传 URL 的查询参数。
        label, sha256 = expected[name]
        try:
            response = gh(
                "api", upload_url, "--input", name, "-H", f"Content-Type: {content_type}",
                "-f", f"name={prefix}{name}", "-f", f"label={label}",
            )
        except subprocess.CalledProcessError as exc:
            if created and api_status(exc) not in REJECTED:
                created.unconfirmed_upload = dict(
                    name=prefix + name, label=label, digest=sha256, state="uploaded",
                )
            raise
        if created:
            asset = json.loads(response)
            created.assets[asset["id"]] = {k: asset[k] for k in ("name", "label", "digest", "state")}
    staged = verify_assets(read_release(api, path, created), expected, prefix)

    # 固定链接仅在两次改名之间短暂不可用。先登记逆操作，覆盖写入成功但响应丢失的情况。
    for name, asset_id in staged.items():
        if name == MANIFEST:
            current = read_release(api, path, created)
            verify_assets(current, {k: v for k, v in expected.items() if k != MANIFEST})
        if name in previous:
            rollback.callback(rename, previous[name], name)
            rename(previous[name], f"backup-{batch}-{name}")
        if created:
            created.renaming = (asset_id, name)
        else:
            rollback.callback(rename, asset_id, prefix + name)
        try:
            rename(asset_id, name)
        except subprocess.CalledProcessError as exc:
            if created and api_status(exc) in REJECTED:
                created.renaming = None
            raise
        if created:
            created.assets[asset_id]["name"] = name
            created.renaming = None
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
        if api_status(exc) != 404:
            raise
        release = None

    with ExitStack() as rollback:
        created = None
        if release is None:
            draft = dict(
                tag_name=TAG, target_commitish=sha, draft=True, prerelease=True,
                name=f"staged-{TAG}-{uuid.uuid4().hex}",
            )
            # POST 响应丢失时才遍历草稿；拿到 ID 后也要复核标记，避免误删别人接手的发布。
            with ExitStack() as pending:
                pending.callback(remove_unconfirmed_draft, api, draft)
                release = api("releases", "POST", **draft)
                created = CreatedRelease(release["id"], draft)
                rollback.callback(created.rollback, api)
                pending.pop_all()
        elif release["target_commitish"] != sha:
            patch_release(api, release, rollback, target_commitish=sha)
        # 已有标签时 GitHub 可能忽略 target_commitish。先回读确认，再移动标签。
        release = read_release(api, f"releases/{release['id']}", created)
        verify_target(release, sha)
        move_tag(api, read_tag(api), sha, created.tag_rollback if created else rollback)
        backups = replace_assets(api, release, expected, rollback, created)
        # 仅当本次确实尝试公开草稿且写入可能生效时，才允许按发布后的字段清理。
        publication = dict(name="开发预览版", body=notes, prerelease=True, draft=False)
        if created:
            created.publication = publication
        try:
            patch_release(api, release, rollback, **publication)
        except subprocess.CalledProcessError as exc:
            if created and api_status(exc) in REJECTED:
                created.publication = None
            raise

        published = read_release(api, release_path, created)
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

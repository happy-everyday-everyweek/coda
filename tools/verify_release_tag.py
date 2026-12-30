"""在已全量拉取的 main 上验证正式版来源；仅成功时向 stdout 写 GITHUB_ENV 条目。"""

from collections.abc import Mapping
import os
import re
import subprocess
import sys


NUMBER = r"(?:0|[1-9][0-9]*)"
STABLE_TAG = re.compile(rf"v{NUMBER}\.{NUMBER}\.{NUMBER}")


def git(*args: str) -> str:
    return subprocess.check_output(["git", *args], text=True).strip()


def verify(env: Mapping[str, str]) -> tuple[str, str, str]:
    event = env["GITHUB_EVENT_NAME"]
    ref = env["GITHUB_REF"]
    if event == "workflow_dispatch" and ref == "refs/heads/main":
        tag = env.get("INPUT_TAG", "")
    elif event == "push" and ref.startswith("refs/tags/") and env.get("PUSH_DELETED") != "true":
        tag = ref.removeprefix("refs/tags/")
    else:
        raise ValueError("正式版仅接受推送 Tag 或从 main 手动触发")

    if not STABLE_TAG.fullmatch(tag):
        raise ValueError("正式版 Tag 必须形如 v1.2.3，不允许前导零、预发行或构建后缀")

    # 精确查找 Tag，不能让 Git 把同名分支当作版本。保留原始对象 ID 供发布前复核。
    try:
        oid = git("show-ref", "--verify", "--hash", f"refs/tags/{tag}")
        commit = git("rev-parse", "--verify", f"{oid}^{{commit}}")
    except subprocess.CalledProcessError as exc:
        raise ValueError(f"Tag {tag} 不存在或未指向提交") from exc

    if event == "push" and env["GITHUB_SHA"] not in (oid, commit):
        raise ValueError(f"Tag {tag} 与推送事件不符，拒绝发布")
    try:
        git("merge-base", "--is-ancestor", commit, "refs/remotes/origin/main")
    except subprocess.CalledProcessError as exc:
        raise ValueError(f"无法确认 Tag {tag} 的提交 {commit} 在 origin/main 历史中") from exc
    return tag, oid, commit


if __name__ == "__main__":
    try:
        tag, oid, commit = verify(os.environ)
    except ValueError as exc:
        sys.exit(f"::error::{exc}")
    print(f"CODA_TAG={tag}")
    print(f"CODA_TAG_OID={oid}")
    print(f"CODA_RELEASE_COMMIT={commit}")

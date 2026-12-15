#!/usr/bin/env python3
"""OCR 门禁的智能跳过判定（工单 #1093）。

当前实现第 3 条规则：**纯同步直通**。

    若该分支此前 `OpenCodeReview` 已经 success，而从那以后新增的内容全部来自
    上游分支（dev / main）的合并，分支自身没有新增实质改动，则本次跳过扫描，
    直接按「继承上一次审查结论」通过。

判定算法（只认 git 对象与真实的审查证据，不认提交标题/作者这类可伪造的元数据）：

1. 找上一次「确实审过且通过」的提交 S：从该分支的历史成功运行里，取最近的、
   仍是 head 祖先、且留下了 OCR 结果 artifact 的那个提交。只有成功结论而没有
   artifact 的运行（例如未配置 secret 时 guard 的跳过）不算审查证据。
2. S 必须仍是 head 的祖先（rebase / 强推过就无法继承，交给 OCR 重跑）。
3. S..head 之间的每个提交：
   - 是某个上游分支的祖先 → 同步带入的上游内容，允许；
   - 是双父合并提交，且第二个父提交是某个上游分支的祖先 → 同步合并，逐个验证；
   - 其它情况（分支自己新写的提交、合并了别的特性分支、八爪鱼合并）→ 无法判定，
     交给 OCR 重跑。
4. 每个同步合并都在临时 worktree 里用同样的两个父提交重放一遍：有冲突，或重放
   出来的 tree 与原始合并提交的 tree 不一致（说明合并时手工改过内容），就交给
   OCR 重跑。

**fail-closed**：任何无法确定的情况（没有历史成功记录、git 命令失败、合并冲突、
tree 对不上、API 异常、脚本异常）一律 `skip=false`，即照原逻辑跑完整的 OCR
审查，绝不「未审放行」。
"""
from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
import tempfile
import urllib.parse
from typing import NamedTuple

CHECK_NAME = "OpenCodeReview"
ARTIFACT_PREFIX = "ocr-review-result-"

# 判定只回溯这么多个提交。同步很久的分支能有上百个提交，逐个 spawn git 会把
# 判定拖到几分钟；超过上限说明「上次审查通过的提交」太旧、继承不再可靠，
# 直接退回完整审查（fail-closed）。发现历史成功运行时也只看这些提交。
MAX_HISTORY = 60

# 审查证据最多验证多少次运行（每次一次 API 调用）。超出就放弃继承、按原逻辑审查。
MAX_ARTIFACT_CHECKS = 20

# 最多重放多少次同步合并。每次重放要建临时 worktree、跑一次完整 merge，
# 超过就说明这次同步太大、继承不再可靠，交给完整审查。
MAX_MERGE_REPLAYS = 10

# 临时 worktree 里重放合并用的固定身份：CI runner 上没有配置 git 身份。
_IDENTITY = [
    "-c",
    "user.name=OCR precheck",
    "-c",
    "user.email=ocr-precheck@users.noreply.github.com",
    "-c",
    "advice.detachedHead=false",
    "-c",
    "commit.gpgsign=false",
]


class Decision(NamedTuple):
    """跳过判定的结果。skip=False 表示按原逻辑执行 OCR。"""

    skip: bool
    reason: str


def _run(cmd: list[str], timeout: float = 120.0) -> subprocess.CompletedProcess:
    """跑一条命令。超时按调用失败处理，由调用方 fail-closed。

    判定是门禁的一步：网络卡住或 git 卡住时不能无限挂着，否则整个 job 一直等到
    超时被取消，反而比直接跑一次完整审查更糟。
    """
    try:
        return subprocess.run(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            check=False,
            timeout=timeout,
        )
    except subprocess.TimeoutExpired:
        return subprocess.CompletedProcess(
            cmd, 124, stdout="", stderr="超时（%.0fs）：%s" % (timeout, " ".join(cmd))
        )


def _git(root: str, *args: str) -> subprocess.CompletedProcess:
    return _run(["git", "-C", root, *_IDENTITY, *args])


def _git_ok(root: str, *args: str) -> str:
    proc = _git(root, *args)
    if proc.returncode != 0:
        raise RuntimeError(
            "git %s 失败：%s" % (" ".join(args), proc.stderr.strip() or proc.stdout.strip())
        )
    return proc.stdout


def _rev(root: str, rev: str) -> str:
    return _git_ok(root, "rev-parse", "--verify", "%s^{commit}" % rev).strip()


def _is_ancestor(root: str, ancestor: str, descendant: str) -> bool:
    """ancestor 是否为 descendant 的祖先（含相等）。"""
    proc = _git(root, "merge-base", "--is-ancestor", ancestor, descendant)
    if proc.returncode == 0:
        return True
    if proc.returncode == 1:
        return False
    raise RuntimeError("git merge-base 失败：%s" % (proc.stderr.strip() or proc.returncode))


def _parents(root: str, rev: str) -> list[str]:
    fields = _git_ok(root, "rev-list", "--parents", "-n", "1", rev).split()
    if not fields or fields[0] != _rev(root, rev):
        raise RuntimeError("无法解析提交 %s 的父提交" % rev)
    return fields[1:]


def _replay_merge(root: str, commit: str, parents: list[str]) -> bool:
    """在临时 worktree 里重放合并，判断原始合并是否「没有手工改内容」。

    自身就是 fail-closed 的：参数不成立、git 命令失败、异常，一律返回 False。
    """
    if not parents:
        return False  # 没有父提交就无从重放；调用方已保证 >=2，这里兜底
    try:
        expected = _git_ok(root, "rev-parse", "%s^{tree}" % commit).strip()
    except RuntimeError:
        return False
    tmp = tempfile.mkdtemp(prefix="ocr-merge-")
    added = False
    try:
        if _git(root, "worktree", "add", "--detach", tmp, parents[0]).returncode != 0:
            return False
        added = True

        for upstream in parents[1:]:
            if _git(tmp, "merge", "--no-ff", "--no-commit", upstream).returncode != 0:
                return False  # 冲突：说明合并时改过内容，交给 OCR
            if _git(tmp, "add", "-A").returncode != 0:
                return False

        replayed = _git(tmp, "write-tree")
        if replayed.returncode != 0:
            return False
        return replayed.stdout.strip() == expected
    except Exception:  # noqa: BLE001 - 任何异常都按「无法判定」处理
        return False
    finally:
        if added:
            _git(root, "worktree", "remove", "--force", tmp)
        # worktree add 失败时 git 没登记过这个路径，prune 清不掉 mkdtemp 建的目录。
        shutil.rmtree(tmp, ignore_errors=True)
        _git(root, "worktree", "prune")


def decide_sync_passthrough(
    root: str, prev_success: str | None, head: str, upstreams: list[str]
) -> Decision:
    """规则 3：纯同步直通。

    root: 仓库工作区（需要包含 head 与 upstreams 的历史）；
    prev_success: 上次「确实审过且通过」的提交，None 表示找不到；
    head: 本次 PR 的 head；upstreams: 上游分支的本地引用，如 refs/remotes/origin/dev。
    """
    if not prev_success:
        return Decision(False, "找不到此前确实通过 OCR 的提交，按原逻辑审查")
    if not upstreams:
        return Decision(False, "没有可用的上游分支引用，按原逻辑审查")

    try:
        head_sha = _rev(root, head)
        prev_sha = _rev(root, prev_success)
        upstream_shas = [_rev(root, ref) for ref in upstreams]

        def in_upstream(sha: str) -> bool:
            return any(_is_ancestor(root, sha, upstream) for upstream in upstream_shas)

        if prev_sha == head_sha:
            return Decision(True, "head 就是上次 OCR 通过的提交，没有新增改动")

        if not _is_ancestor(root, prev_sha, head_sha):
            return Decision(
                False, "上次审查通过的提交已不在当前分支历史上（rebase/强推），按原逻辑审查"
            )

        if in_upstream(head_sha):
            return Decision(True, "分支内容已全部进入上游，没有待审查的改动")

        # 排除上游是 git 自己的活儿：一条命令算出「分支自己的提交」，不逐个 spawn。
        # 一条长命分支可能同步进上百个上游提交，逐个 merge-base 会把判定拖垮。
        commits = _git_ok(root, "rev-list", "--reverse", "%s..%s" % (prev_sha, head_sha)).split()
        own = _git_ok(
            root, "rev-list", "--reverse", "%s..%s" % (prev_sha, head_sha), "--not", *upstream_shas
        ).split()
        # 上限只约束分支自己的提交。同步进来的上游提交数量可能很大（这正是规则 3
        # 要处理的场景），它们要走 in_upstream + 合并重放两道校验，但不受这个计数限制。
        if len(own) > MAX_HISTORY:
            return Decision(
                False,
                "上次审查通过后分支新增了 %d 个提交（上限 %d），继承不再可靠，按原逻辑审查"
                % (len(own), MAX_HISTORY),
            )
        sync_merges: list[tuple[str, list[str]]] = []
        for commit in own:
            parents = _parents(root, commit)
            if len(parents) < 2:
                return Decision(
                    False, "上次审查通过后分支新增了提交 %s，按原逻辑审查" % commit[:12]
                )
            if len(parents) > 2:
                return Decision(
                    False, "合并提交 %s 是八爪鱼合并，无法判定，按原逻辑审查" % commit[:12]
                )
            if not in_upstream(parents[1]):
                return Decision(
                    False, "合并提交 %s 带入了非上游内容，按原逻辑审查" % commit[:12]
                )
            sync_merges.append((commit, parents))

        if len(sync_merges) > MAX_MERGE_REPLAYS:
            return Decision(
                False,
                "本次同步包含 %d 个合并提交（上限 %d），继承不再可靠，按原逻辑审查"
                % (len(sync_merges), MAX_MERGE_REPLAYS),
            )

        for commit, parents in sync_merges:
            if not _replay_merge(root, commit, parents):
                return Decision(
                    False,
                    "同步合并 %s 无法干净重放（冲突或结果被手工改动），按原逻辑审查"
                    % commit[:12],
                )
        if not sync_merges:
            return Decision(
                True,
                "上次审查通过后新增的 %d 个提交全部已在上游里，没有待审查的改动" % len(commits),
            )
        # commits 里既有上游提交，也有同步合并提交本身：分开报，别把合并提交算进「上游提交」。
        return Decision(
            True,
            "上次审查通过后新增的 %d 个提交全部来自上游同步（%d 次合并，合并结果与原始提交完全一致）"
            % (len(commits), len(sync_merges)),
        )
    except Exception as exc:  # noqa: BLE001 - fail-closed：任何异常都退回原逻辑
        return Decision(False, "同步直通判定出错（%s），按原逻辑审查" % exc)


def find_prev_success(candidates: list[str], evidence_of) -> str | None:
    """从新到旧找第一个有真实审查证据的提交。evidence_of 返回 bool。"""
    failures: list[str] = []
    for sha in candidates:
        try:
            if evidence_of(sha):
                return sha
        except Exception as exc:  # noqa: BLE001 - 查不到就继续往前找
            failures.append("%s: %s" % (sha[:12], exc))
            continue
    if failures:
        # 区分「真的没有审查证据」和「API 失败」：限流时否则只能看到「找不到」。
        # 只打一条，避免候选很多时刷屏。
        # 工作流命令只从 stdout 解析，打到 stderr 上就只是一个普通日志行。
        print(
            "::warning::%d 个候选提交的审查证据查询失败：%s"
            % (len(failures), "；".join(failures[:3]))
        )
    return None


def _gh(args: list[str]) -> str:
    proc = _run(["gh", *args])
    if proc.returncode != 0:
        raise RuntimeError("gh %s 失败：%s" % (" ".join(args), proc.stderr.strip()))
    return proc.stdout


def _has_result_artifact(repo: str, run_id: int) -> bool:
    """该次运行是否留下了未过期的 OCR 结果 artifact。

    分页取全（--paginate）：默认每页 30 条，一次运行里 artifact 多了就会漏看，
    把「审过」误判成「没证据」，白白丢掉一次可以跳过扫描的机会。
    """
    lines = _gh(
        [
            "api",
            "--paginate",
            "repos/%s/actions/runs/%s/artifacts?per_page=100" % (repo, run_id),
            "--jq",
            "[.artifacts[] | select(.expired == false) | .name] | .[]",
        ]
    ).splitlines()
    # --jq 输出的是原始字符串，带引号，按 JSON 解析回来。
    names = [json.loads(line) for line in lines if line.strip()]
    return any(name.startswith(ARTIFACT_PREFIX) for name in names)


def _successful_runs(repo: str, branch: str) -> list[dict]:
    """该分支上所有成功的 OCR 运行，新的在前。

    按分支查、不按提交逐个查：一个同步很久的分支有几十个提交，逐个查
    check-runs + artifacts 会把判定拖到几分钟。分页取全（上限 10 页），
    否则长命分支超过 100 次成功运行后会悄悄丢掉最旧的成功记录。
    """
    encoded = urllib.parse.quote(branch, safe="")  # 分支名可含 & 等字符
    runs: list[dict] = []
    for page in range(1, 11):
        payload = json.loads(
            _gh(
                [
                    "api",
                    "repos/%s/actions/runs?branch=%s&per_page=100&page=%d"
                    % (repo, encoded, page),
                    "--jq",
                    '{total: .total_count, runs: [.workflow_runs[]'
                    ' | select(.name == %s and .conclusion == "success")'
                    " | {id: .id, sha: .head_sha}]}" % json.dumps(CHECK_NAME),
                ]
            )
        )
        runs.extend(payload["runs"])
        # jq 是取回一页之后才过滤的，不能拿过滤后的条数判断是否还有下一页。
        if page * 100 >= payload["total"]:
            break
    return runs


def discover_prev_success(repo: str, root: str, head: str, branch: str) -> str | None:
    """从该分支的成功运行里，找最近的、仍是 head 祖先且留有结果 artifact 的提交。"""
    if not branch:
        return None
    head_sha = _git_ok(root, "rev-parse", "--verify", "%s^{commit}" % head).strip()
    # --first-parent：同步合并后，第一父链就是「分支自身」的那条线；不加的话
    # 上游提交会把这个窗口填满，把真正最近的通过记录挤出去。
    recent = set(
        _git_ok(root, "rev-list", "--first-parent", "-n", str(MAX_HISTORY), head_sha).split()
    )
    candidates: list[str] = []
    run_ids: dict[str, list[int]] = {}
    for run in _successful_runs(repo, branch):
        sha = run["sha"]
        if sha not in recent:
            continue  # 超过回溯上限的旧提交，继承不再可靠
        try:
            if not _is_ancestor(root, sha, head_sha):
                continue  # rebase / 强推之前的提交，不能继承
        except Exception:  # noqa: BLE001 - 本地没有这个提交（fork / 已删除），跳过
            continue
        if sha not in run_ids:
            candidates.append(sha)
            run_ids[sha] = []
        run_ids[sha].append(run["id"])

    # 同一个提交可能跑过多次：只要其中一次留下了结果 artifact 就算审过。
    # 限总调用次数：长分支上几十次成功运行串行查询会被限流，反而让判定失去意义。
    budget = [MAX_ARTIFACT_CHECKS]

    def evidence(sha: str) -> bool:
        for run_id in run_ids[sha]:
            if budget[0] <= 0:
                return False  # 预算用尽：按「没有证据」处理，不再逐候选报错
            budget[0] -= 1
            if _has_result_artifact(repo, run_id):
                return True
        return False

    if MAX_ARTIFACT_CHECKS <= 0:
        return None
    return find_prev_success(candidates, evidence)


def _write_github_output(path: str, decision: Decision) -> None:
    # 覆盖写：调用方负责在这之前写默认值，脚本接管后同一个 key 只出现一次，
    # 不必依赖 GITHUB_OUTPUT 重复 key 的「后者生效」行为。
    with open(path, "w", encoding="utf-8") as handle:
        handle.write("skip=%s\n" % ("true" if decision.skip else "false"))
        handle.write("reason=%s\n" % decision.reason.replace("\r", " ").replace("\n", " "))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="OCR 门禁智能跳过判定（规则 3：纯同步直通）")
    sub = parser.add_subparsers(dest="command", required=True)

    sync = sub.add_parser("sync-passthrough", help="判定本次是否只是同步上游")
    sync.add_argument("--repo", help="owner/name，用于发现上次通过 OCR 的提交")
    sync.add_argument("--head", default="HEAD", help="本次 PR 的 head（提交或引用）")
    sync.add_argument(
        "--upstream",
        action="append",
        default=[],
        help="上游分支的本地引用（可重复），如 refs/remotes/origin/dev",
    )
    sync.add_argument(
        "--branch", default=None, help="PR 的 head 分支名，用于查询该分支的历史成功运行"
    )
    sync.add_argument("--prev-success", default=None, help="直接指定上次通过 OCR 的提交")
    sync.add_argument("--root", default=".", help="仓库工作区")
    sync.add_argument("--github-output", default=None, help="写入 GITHUB_OUTPUT 的文件路径")
    args = parser.parse_args(argv)

    try:
        prev = args.prev_success
        if not prev and args.repo and args.branch:
            prev = discover_prev_success(args.repo, args.root, args.head, args.branch)
        decision = decide_sync_passthrough(args.root, prev, args.head, args.upstream)
    except Exception as exc:  # noqa: BLE001 - fail-closed
        decision = Decision(False, "判定流程异常（%s），按原逻辑审查" % exc)

    print(
        json.dumps(
            {"decision": "skip" if decision.skip else "run", "reason": decision.reason},
            ensure_ascii=False,
        )
    )
    if decision.skip:
        print("::notice::OCR 跳过扫描：%s" % decision.reason.replace("\r", " ").replace("\n", " "))
    if args.github_output:
        _write_github_output(args.github_output, decision)
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""兼容从默认分支取脚本的旧 OCR 工作流；不再根据历史运行授权跳过。

旧调用协议只有分支和提交，无法证明同一 PR、同一 base/head 的完整报告
已经通过门禁。即使指定 --prev-success，也必须重新审查。
"""

import argparse
import json
from pathlib import Path


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["sync-passthrough"])
    parser.add_argument("--github-output", type=Path)
    parser.add_argument("--upstream", action="append")
    for option in ("--root", "--repo", "--branch", "--head", "--prev-success"):
        parser.add_argument(option)
    args = parser.parse_args(argv)

    reason = "历史运行不能证明当前 PR 的完整范围已通过门禁，执行 OCR 审查"
    if args.github_output:
        args.github_output.write_text(f"skip=false\nreason={reason}\n", encoding="utf-8")
    print(json.dumps({"decision": "run", "reason": reason}, ensure_ascii=False))


if __name__ == "__main__":
    main()

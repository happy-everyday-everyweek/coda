#!/usr/bin/env bash
# 将 MaiBot Lite 中 Android Personal Agent 真正需要的运行核心复制到构建目录。
# 不复制 A_memorix、WebUI、CLI、电脑控制、插件市场或完整 Agent 包。
set -eu
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${MAIBOT_CORE_SOURCE:-$ROOT/kernel/maibot-lite}"
# 相对路径按仓库根解析（与 Gradle 侧 rootProject.file(it) 一致），
# 避免从别的目录手工执行时相对调用者的 cwd 解析、校验命中另一棵树。
case "$SRC" in
  /*) ;;
  *) SRC="$ROOT/$SRC" ;;
esac
# 先校验源树再动 staging：kernel/maibot-lite 不在仓库里（构建时获取），
# 缺失时必须原地报错，不能先 rm -rf 掉上一次的产物再抛 cp 错误。
if [ ! -d "$SRC/src" ]; then
  echo "MaiBot core source not found: $SRC/src (check out kernel/maibot-lite or set MAIBOT_CORE_SOURCE)" >&2
  exit 1
fi
MODULES="chat common config core emoji_system learners llm_models manager maisaka \
mcp_module person_info platform_io plugin_runtime prompt services web_search"
# allow-list 逐项校验：上游改名/拆分模块时直接指出缺了哪个，而不是裸 cp 错误。
for name in $MODULES; do
  if [ ! -e "$SRC/src/$name" ]; then
    echo "Expected MaiBot core module missing: $SRC/src/$name" >&2
    exit 1
  fi
done
# OCR #819：rm -rf 之后的每一条 cp 依赖都要先校验——prompts/locales/msgpack/jieba、
# agent 配置与顶层 lite_*.py 缺任何一个，都不能先毁掉上一次 staging 再裸 cp 报错。
for extra in prompts locales msgpack jieba; do
  if [ ! -d "$SRC/$extra" ]; then
    echo "Expected MaiBot core dir missing: $SRC/$extra" >&2
    exit 1
  fi
done
for f in src/__init__.py src/lite_runtime.py src/lite_android_bridge.py src/lite_coding_tool.py \
         src/agent/__init__.py src/agent/config.py; do
  if [ ! -f "$SRC/$f" ]; then
    echo "Expected MaiBot core file missing: $SRC/$f" >&2
    exit 1
  fi
done
# 输出目录可由 MAIBOT_CORE_OUTPUT 覆盖：默认值是对 Gradle 侧
# layout.buildDirectory.dir("maibot-core") 的复制，buildDir 改动时由调用方显式传入，
# 否则脚本会往老位置写、Chaquopy srcDirs 读新位置，静默打进空目录/过期载荷。
OUT="${MAIBOT_CORE_OUTPUT:-$ROOT/app/build/maibot-core}"
# 全部内容先写进带 PID 的临时 staging，成功后一次性原子替换。直接原地写 $OUT 时，
# 任一条 cp 失败（磁盘满/权限/源中途变化/Ctrl-C/OOM）都会留下半成品目录——上一次
# 可用的产物已被删掉、目录本身仍在，而它是 Gradle 任务声明的输出，会被当成合法
# 产物静默打进 APK，且只有一条 cp 报错难以定位。
STAGE="$OUT.tmp.$$"
trap 'rm -rf "$STAGE"' EXIT
rm -rf "$STAGE"
mkdir -p "$STAGE/src"
for name in $MODULES; do
  cp -a "$SRC/src/$name" "$STAGE/src/"
done

cp -a "$SRC/src/__init__.py" "$STAGE/src/"
cp -a "$SRC/src/lite_runtime.py" "$STAGE/src/"
cp -a "$SRC/src/lite_android_bridge.py" "$STAGE/src/"
cp -a "$SRC/src/lite_coding_tool.py" "$STAGE/src/"

# 配置模型只引用 agent 的配置类，不需要外接 Agent 实现与工具运行时。
mkdir -p "$STAGE/src/agent"
cp -a "$SRC/src/agent/__init__.py" "$STAGE/src/agent/"
cp -a "$SRC/src/agent/config.py" "$STAGE/src/agent/"

cp -a "$SRC/prompts" "$STAGE/prompts"
cp -a "$SRC/locales" "$STAGE/locales"
# rpds 的纯 Python 实现由 app/wheels 里的 rpds-py 垫片轮子提供，这里不再复制，避免同名文件重复。
# msgpack 兼容垫片：只为未启用的旧库迁移保留导入，不再安装原生包。
# 整目录复制（与 jieba 一致）：只拷 __init__.py 会把垫片后续新增的模块静默丢掉。
mkdir -p "$STAGE/msgpack"
cp -a "$SRC/msgpack/." "$STAGE/msgpack/"
# jieba 只有 sdist，内置纯 Python 源码给 Chaquopy 直接打包。
mkdir -p "$STAGE/jieba"
cp -a "$SRC/jieba/." "$STAGE/jieba/"
# pyproject.toml 由 app/src/main/python 提供；重复复制会让 Chaquopy 报 DuplicateFileCopying。

find "$STAGE" -type d -name __pycache__ -prune -exec rm -rf {} +
find "$STAGE" -type f \( -name '*.pyc' -o -name '*.pyo' \) -delete

# 全部复制成功后才替换正式输出：同目录内 mv 是原子重命名；替换失败或中途被杀时，
# 残留 staging 由上面的 trap 清掉，旧产物保持完整（目录缺失只会让 Gradle 重跑任务）。
rm -rf "$OUT"
mv "$STAGE" "$OUT"

echo "MaiBot core staged at $OUT"
du -sh "$OUT"

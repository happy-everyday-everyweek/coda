#!/usr/bin/env bash
# Kimi Code CLI：通过自定义 registry 导入本地 provider。
AGENT=kimi
source "$(dirname "$0")/lib.sh"
install_npm @moonshot-ai/kimi-code
start_gateway
WORK="$(mktemp -d)"
KIMI_HOME="$OUT/kimi-home"
mkdir -p "$KIMI_HOME"
HOME="$OUT/home" KIMI_CODE_HOME="$KIMI_HOME" \
  kimi provider add "$GATEWAY_URL/api.json" >"$OUT/provider-add.log" 2>&1
CONFIG="$KIMI_HOME/config.toml"
python3 - "$CONFIG" <<'PY'
import re
import sys
from pathlib import Path
path = Path(sys.argv[1])
text = path.read_text()
token = 'api_key = "test-token"'
if 'api_key = ""' in text:
    text = text.replace('api_key = ""', token, 1)
elif "api_key" not in text:
    # 新版 kimi-code（2.11+）的 `provider add` 生成 `[providers.x] registry = ...` +
    # `[provider_registries.x]` 两段，且不带 `api_key = ""` 占位；带 registry 的 provider
    # 凭据必须写在 `[provider_registries.x]` 段（写在 provider 段会被忽略，运行时报
    # `provider ... has no credential configured`）。没有 registry 段时退回 providers 段。
    header = r"(\[provider_registries\.[^\]]+\]\n)"
    if not re.search(header, text):
        header = r"(\[providers\.[^\]]+\]\n)"
    text = re.sub(header, lambda m: m.group(1) + token + "\n", text, count=1)
if "default_model" not in text:
    text = 'default_model = "coda/coda-gateway"\n' + text
path.write_text(text)
PY
cd "$WORK"
HOME="$OUT/home" KIMI_CODE_HOME="$KIMI_HOME" \
  timeout 180 kimi -p "$PROMPT" --output-format stream-json \
  </dev/null >"$OUT/transcript.jsonl" 2>"$OUT/stderr.log"
finish "$OUT/transcript.jsonl"
kimi --version >"$OUT/version.txt" 2>&1 || true

# 适配器级：用 platform/adapters/kimi-headless 驱动真实 CLI
HOME="$OUT/home" node "$ROOT/platform/tools/live/adapter-smoke.mjs" \
  --agent kimi --gateway "$GATEWAY_URL" --kimi-home "$KIMI_HOME" --out "$OUT/adapter.json"

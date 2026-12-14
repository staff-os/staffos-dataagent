#!/usr/bin/env bash
# 在独立目录加载本地离线包，验证校验和、镜像标识和模拟账本，退出后释放测试服务。
set -euo pipefail
archive=$(realpath "${1:?需要提供受信任的离线包}")
name=$(basename "$archive" .tar.gz)
(cd "$(dirname "$archive")" && sha256sum --check "$name.tar.gz.sha256")
work=$(mktemp -d /tmp/dataagent-offline.XXXXXXXX)
project="da-offline-$$"
cleanup() {
    if [[ "$PWD" = "$work/$name" ]]; then
        docker compose -p "$project" -f compose.yaml -f deploy/offline.yaml -f test.yaml down --volumes
    fi
    if [[ "$work" =~ ^/tmp/dataagent-offline\.[A-Za-z0-9]{8}$ ]]; then
        rm -rf -- "$work"
    fi
}
trap cleanup EXIT
tar -xzf "$archive" -C "$work"
cd "$work/$name"
sha256sum --check --quiet SHA256SUMS
docker load -i images.tar
python3 - <<'PY'
import json,subprocess
for name,digest in json.load(open("images.json")).items():
    actual=subprocess.check_output(["docker","image","inspect","--format","{{.Id}}",name]).decode().strip()
    assert actual==digest
PY
cat >test.yaml <<'YAML'
networks:
  analysis:
    ipam:
      config:
        - subnet: "198.19.210.0/28"
YAML
DATAAGENT_PORT=$(python3 -c "import socket; s=socket.socket(); s.bind(('127.0.0.1',0)); print(s.getsockname()[1])")
export DATAAGENT_PORT
args=(-p "$project" -f compose.yaml -f deploy/offline.yaml -f test.yaml)
docker compose "${args[@]}" config --quiet
docker compose "${args[@]}" up -d --no-build --pull never --wait
python3 - <<'PY'
import os,json
from urllib.request import Request,urlopen
base="http://127.0.0.1:"+os.environ["DATAAGENT_PORT"]+"/api/analytics/"
with urlopen(base+"catalog",timeout=10) as response:
    cat=json.load(response)
assert cat["source"]=="demo"
query={"plan":{"metric":"NET","groupBy":"REGION"},"snapshot":cat["snapshot"]}
req=Request(base+"queries",data=json.dumps(query).encode(),headers={"Content-Type":"application/json"})
with urlopen(req,timeout=10) as response:
    assert json.load(response)["total"]["current"]["NET"]==80000000
print("断开镜像拉取并禁用构建后，离线服务返回预期净额")
PY

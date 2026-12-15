#!/usr/bin/env bash
# 默认保留旧式元数据备份路径，--with-files 同时备份已登记的文件数据源。
set -euo pipefail
umask 077
out=${1:?请提供备份目录}
if [[ $# == 2 && $2 == --with-files ]]; then
    exec python3 "$(dirname -- "$0")/recovery.py" create "$out"
fi
if [[ $# != 1 ]]; then echo "用法: backup.sh 备份目录 [--with-files]" >&2; exit 2; fi
mkdir -p -- "$out"
out=$(cd "$out" && pwd -P)
name="dataagent-$(date -u +%Y%m%dT%H%M%SZ)-$$.dump"
tmp=$(mktemp "$out/.dataagent.XXXXXX")
trap 'rm -f -- "$tmp"' EXIT
docker compose exec -T analytics-meta pg_dump -U postgres -d dataagent -Fc > "$tmp"
docker compose exec -T analytics-meta pg_restore --list < "$tmp" | grep 'TABLE DATA bi bi_asset' >/dev/null
mv -- "$tmp" "$out/$name"
(cd "$out" && sha256sum "$name" > "$name.sha256")
printf '%s\n' "$out/$name"

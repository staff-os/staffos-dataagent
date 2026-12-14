#!/usr/bin/env bash
# 只备份 DataAgent 元数据库，不复制业务视图、平台底座库或配置密钥。
set -euo pipefail
umask 077
out=${1:?请提供备份目录}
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

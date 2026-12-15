#!/usr/bin/env bash
# 只在新建、无网络的临时容器中恢复。退出时销毁临时容器，不修改来源数据库。
set -euo pipefail
file=${1:?请指定备份文件}
if [[ -d "$file" && $# == 1 ]]; then
    exec python3 "$(dirname -- "$0")/recovery.py" verify "$file"
fi
[[ $# == 1 || ( $# == 2 && $2 == --catalog ) ]] || exit 2
# 校验调用者指定的文件，不让旁边的校验清单决定主机读取路径。
[[ -f "$file" && ! -L "$file" && -f "$file.sha256" && ! -L "$file.sha256" ]] || exit 1
read -r expected _ < "$file.sha256"
actual=$(sha256sum < "$file")
[[ $expected =~ ^[0-9a-f]{64}$ && $expected == ${actual%% *} ]] || { echo "元数据校验失败" >&2; exit 1; }
export POSTGRES_PASSWORD
POSTGRES_PASSWORD=$(openssl rand -hex 24)
container=$(docker run -d --pull never --network none --tmpfs /var/lib/postgresql/data:rw -e POSTGRES_DB=dataagent -e POSTGRES_PASSWORD "${RESTORE_IMAGE:-postgres:16-alpine}")
unset POSTGRES_PASSWORD
trap 'docker rm -fv "$container" >/dev/null' EXIT
for i in $(seq 1 80); do
    if docker exec "$container" pg_isready -h 127.0.0.1 -U postgres -d dataagent >/dev/null 2>&1; then break; fi
    sleep 1
done
docker exec -i "$container" psql -v ON_ERROR_STOP=1 -U postgres -d dataagent -c 'CREATE ROLE bi_metadata NOLOGIN'
docker exec -i "$container" pg_restore -U postgres -d dataagent --exit-on-error --single-transaction < "$file"
docker exec -i "$container" psql -v ON_ERROR_STOP=1 -U postgres -d dataagent <<'SQL'
SET ROLE bi_metadata;
SELECT count(*) AS assets FROM bi.bi_asset;
SELECT count(*) AS changes FROM bi.bi_change;
SELECT count(*) AS migrations FROM bi.flyway_schema_history WHERE success;
DO $check$
BEGIN
    IF EXISTS (SELECT 1 FROM bi.bi_asset a LEFT JOIN bi.bi_change c
        USING(tenant_id,kind,asset_id,revision)
        WHERE a.kind <> 'direct-connection' AND c.body IS DISTINCT FROM a.body) THEN
        RAISE EXCEPTION '资产和版本快照不一致';
    END IF;
    -- 直连配置按设计不写入变更历史。单独检查密文结构及同租户的数据源关联。
    IF EXISTS (SELECT 1 FROM bi.bi_change WHERE kind = 'direct-connection') THEN
        RAISE EXCEPTION '直连配置不应出现在版本快照中';
    END IF;
    IF EXISTS (
        WITH connections AS (
            SELECT tenant_id, asset_id, body::jsonb AS config FROM bi.bi_asset WHERE kind = 'direct-connection'
        ), sources AS (
            SELECT tenant_id, body::jsonb->>'binding' AS binding FROM bi.bi_asset
            WHERE kind = 'source' AND starts_with(body::jsonb->>'binding', 'direct_')
        )
        SELECT 1 FROM connections c FULL JOIN sources s
            ON c.tenant_id = s.tenant_id AND c.asset_id = s.binding
        WHERE c.asset_id IS NULL OR s.binding IS NULL
            OR jsonb_typeof(c.config->'settings') IS DISTINCT FROM 'object'
            OR jsonb_typeof(c.config->'encrypted') IS DISTINCT FROM 'string'
            OR octet_length(decode(c.config->>'encrypted', 'base64')) < 28
    ) THEN
        RAISE EXCEPTION '直连配置缺失、密文无效或数据源关联不完整';
    END IF;
    IF EXISTS (
        WITH uploads AS (
            SELECT tenant_id, asset_id FROM bi.bi_asset WHERE kind='file-source'
        ), bindings AS (
            SELECT tenant_id, body::jsonb->>'binding' AS binding, count(*) AS refs
            FROM bi.bi_asset WHERE kind='source' AND starts_with(body::jsonb->>'binding','upload_')
            GROUP BY tenant_id, body::jsonb->>'binding'
        )
        SELECT 1 FROM uploads u FULL JOIN bindings b ON u.tenant_id=b.tenant_id AND u.asset_id=b.binding
        WHERE u.asset_id IS NULL OR b.binding IS NULL OR b.refs <> 1
            OR u.asset_id !~ '^upload_[0-9a-f]{32}$'
    ) THEN
        RAISE EXCEPTION '上传文件与所属租户的连接不一致';
    END IF;
    IF EXISTS (SELECT 1 FROM bi.flyway_schema_history WHERE NOT success) THEN
        RAISE EXCEPTION '存在失败的迁移记录';
    END IF;
END;
$check$;
SQL

if [[ ${2-} == --catalog ]]; then
    # 仅向本地验收程序输出检查所需的标识和类型，不输出列业务名称或用户数据。
    docker exec -i "$container" psql -XqAt -v ON_ERROR_STOP=1 -U postgres -d dataagent <<'SQL'
SELECT 'FILE_CATALOG ' || jsonb_build_object(
    'tenant', tenant_id, 'id', asset_id, 'rows', (body::jsonb->>'rows')::integer,
    'checksum', body::jsonb->>'checksum',
    'columns', (SELECT jsonb_agg(jsonb_build_object('key', c->>'key', 'kind', c->>'kind') ORDER BY n)
                FROM jsonb_array_elements(body::jsonb->'columns') WITH ORDINALITY AS items(c, n))
)::text
FROM bi.bi_asset WHERE kind='file-source' ORDER BY asset_id;
SELECT 'CATALOG_TOTAL ' || count(*) FROM bi.bi_asset WHERE kind='file-source';
SQL
fi

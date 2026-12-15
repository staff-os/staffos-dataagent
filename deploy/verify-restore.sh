#!/usr/bin/env bash
# 只在新建、无网络的临时容器中恢复。退出时销毁临时容器，不修改来源数据库。
set -euo pipefail
file=${1:?请指定备份文件}
(cd "$(dirname -- "$file")" && sha256sum -c -- "$(basename -- "$file").sha256")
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
    IF EXISTS (SELECT 1 FROM bi.flyway_schema_history WHERE NOT success) THEN
        RAISE EXCEPTION '存在失败的迁移记录';
    END IF;
END;
$check$;
SQL

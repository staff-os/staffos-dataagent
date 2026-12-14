-- 仅用于 DataAgent 独立元数据库，与只读分析库分开连接。
CREATE TABLE bi_catalog_lock (tenant_id BIGINT PRIMARY KEY);
CREATE TABLE bi_asset (
    tenant_id BIGINT NOT NULL,
    kind VARCHAR(32) NOT NULL,
    asset_id VARCHAR(96) NOT NULL,
    revision INTEGER NOT NULL,
    owner_id BIGINT NOT NULL,
    body TEXT NOT NULL,
    changed_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id,kind,asset_id)
);
CREATE TABLE bi_change (
    tenant_id BIGINT NOT NULL,
    kind VARCHAR(32) NOT NULL,
    asset_id VARCHAR(96) NOT NULL,
    revision INTEGER NOT NULL,
    actor_id BIGINT NOT NULL,
    action VARCHAR(24) NOT NULL,
    body TEXT NOT NULL,
    changed_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id,kind,asset_id,revision)
);

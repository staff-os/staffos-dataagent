-- 由分析库负责人在独立 PostgreSQL 分析库执行。完成批次发布前刷新并对账。
CREATE MATERIALIZED VIEW sales_rollup_v AS
SELECT tenant_id,batch_id,posted_day,region,channel,state,kind,
       sum(amount_cents) AS total_cents, count(amount_cents) AS event_count,
       min(amount_cents) AS min_cents, max(amount_cents) AS max_cents
FROM sales_event_v
WHERE state='SUCCESS' AND kind IN ('PAY','REFUND')
GROUP BY tenant_id,batch_id,posted_day,region,channel,state,kind;
CREATE UNIQUE INDEX sales_rollup_key ON sales_rollup_v(tenant_id,batch_id,posted_day,region,channel,state,kind);
ANALYZE sales_rollup_v;

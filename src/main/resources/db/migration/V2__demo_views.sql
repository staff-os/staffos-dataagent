-- 与分析库使用相同的两张视图，模拟跨租户和批次隔离。
CREATE VIEW sales_event_v AS
SELECT tenant_id, 'demo-20261213' AS batch_id, posted_day, region, channel, kind, cents AS amount_cents, state
FROM sales_event;

CREATE VIEW sales_batch_v AS
SELECT DISTINCT tenant_id, 'demo-20261213' AS batch_id, DATE '2026-11-30' AS start_day,
       DATE '2026-12-14' AS end_exclusive, TRUE AS complete FROM sales_event;

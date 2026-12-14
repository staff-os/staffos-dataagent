-- 只在独立的验收库首次初始化时执行，不连接 StaffOS 底座库。
\set ON_ERROR_STOP on
\getenv reader_password SALES_READER_PASSWORD
\getenv tenant_id SALES_TENANT_ID
BEGIN;
CREATE ROLE sales_reader LOGIN PASSWORD :'reader_password';
ALTER ROLE sales_reader SET default_transaction_read_only = on;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;

-- 验收日期按上海时区滚动，批次号明确标识样本和统计截止日。
CREATE VIEW sales_batch_v AS
SELECT :'tenant_id'::bigint AS tenant_id,
       'acceptance-' || to_char(monday, 'YYYYMMDD') AS batch_id,
       monday - 14 AS start_day, monday AS end_exclusive, true AS complete
FROM (SELECT date_trunc('week', now() AT TIME ZONE 'Asia/Shanghai')::date AS monday) AS calendar;

CREATE VIEW sales_event_v AS
SELECT b.tenant_id, b.batch_id, b.start_day + e.day_no AS posted_day, e.region, e.channel,
       e.kind, e.amount_wan::bigint * 1000000 AS amount_cents, 'SUCCESS'::text AS state
FROM sales_batch_v b
CROSS JOIN (VALUES
    (0, '华东', '线上', 'PAY', 42),
    (1, '华东', '线下', 'PAY', 18),
    (2, '华东', '线上', 'REFUND', 4),
    (3, '华北', '线上', 'PAY', 20),
    (4, '华北', '线下', 'PAY', 40),
    (5, '华北', '线下', 'REFUND', 4),
    (7, '华东', '线上', 'PAY', 37),
    (8, '华东', '线下', 'PAY', 12),
    (9, '华东', '线上', 'REFUND', 5),
    (10, '华北', '线上', 'PAY', 23),
    (11, '华北', '线下', 'PAY', 33),
    (12, '华北', '线下', 'REFUND', 4)
) AS e(day_no, region, channel, kind, amount_wan);
GRANT USAGE ON SCHEMA public TO sales_reader;
GRANT SELECT ON sales_batch_v, sales_event_v TO sales_reader;
COMMIT;

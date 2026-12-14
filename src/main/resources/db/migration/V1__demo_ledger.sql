-- 与评审账本使用相同的冻结流水，按分存储。
CREATE TABLE sales_event (
    tenant_id BIGINT NOT NULL,
    event_id BIGINT NOT NULL,
    order_id VARCHAR(16) NOT NULL,
    posted_day DATE NOT NULL,
    region VARCHAR(16) NOT NULL,
    channel VARCHAR(16) NOT NULL,
    kind VARCHAR(8) NOT NULL CHECK (kind IN ('PAY', 'REFUND')),
    cents BIGINT NOT NULL CHECK (cents > 0),
    state VARCHAR(16) NOT NULL,
    PRIMARY KEY (tenant_id, event_id)
);

INSERT INTO sales_event VALUES
(1, 1, 'A', '2026-11-30', '华东', '线上', 'PAY', 25000000, 'SUCCESS'),
(1, 2, 'B', '2026-12-01', '华东', '线上', 'PAY', 25000000, 'SUCCESS'),
(1, 3, 'C', '2026-12-02', '华东', '线下', 'PAY', 15000000, 'SUCCESS'),
(1, 4, 'A', '2026-12-03', '华东', '线上', 'REFUND', 5000000, 'SUCCESS'),
(1, 5, 'D', '2026-12-06', '华北', '线下', 'PAY', 40000000, 'SUCCESS'),
(1, 6, 'E', '2026-12-07', '华东', '线上', 'PAY', 35000000, 'SUCCESS'),
(1, 7, 'F', '2026-12-08', '华东', '线下', 'PAY', 10000000, 'SUCCESS'),
(1, 8, 'A', '2026-12-09', '华东', '线上', 'REFUND', 7000000, 'SUCCESS'),
(1, 9, 'A', '2026-12-10', '华东', '线上', 'REFUND', 3000000, 'SUCCESS'),
(1, 10, 'G', '2026-12-13', '华北', '线下', 'PAY', 45000000, 'SUCCESS'),
(1, 11, 'H', '2026-12-07', '华东', '线上', 'PAY', 90000000, 'CANCELLED'),
(1, 12, 'I', '2026-12-14', '华东', '线上', 'PAY', 80000000, 'SUCCESS'),
(2, 1, 'A', '2026-12-07', '华东', '线上', 'PAY', 99000000, 'SUCCESS');

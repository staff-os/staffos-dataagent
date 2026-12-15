-- 分析步骤只保存已验证的查询定义，独立于后台查询队列。
CREATE TABLE bi_analysis_run (
    tenant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    task_id VARCHAR(36) NOT NULL,
    parent_id VARCHAR(36),
    plan TEXT NOT NULL,
    chart VARCHAR(12) NOT NULL,
    state VARCHAR(20) NOT NULL,
    batch TEXT,
    rating VARCHAR(16),
    changed_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL,
    PRIMARY KEY (tenant_id, user_id, run_id)
);
CREATE INDEX bi_analysis_recent ON bi_analysis_run(tenant_id,user_id,changed_at DESC);
CREATE INDEX bi_analysis_steps ON bi_analysis_run(tenant_id,user_id,task_id);
-- 同一调用只允许预留一次。未知消耗保留预留额，等待核对。
CREATE TABLE bi_model_usage (
    tenant_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    request_id VARCHAR(64) NOT NULL,
    period_start DATE NOT NULL,
    reserved BIGINT NOT NULL,
    tokens BIGINT,
    PRIMARY KEY (tenant_id,user_id,request_id)
);
CREATE INDEX bi_usage_month ON bi_model_usage(tenant_id,user_id,period_start);

-- ============================================================================
-- Token Bucket Flow Control Module - Sample Initial Data (H2 Local Profile)
-- 供 application-local.properties 啟動時自動執行，冪等初始化示範令牌桶與動態排程
-- ============================================================================

MERGE INTO token_bucket (
    UUID, bucket_name, system, token_count, capacity,
    refill_interval_minutes, refill_amount, last_refill_time, version
) KEY (bucket_name)
VALUES (
    '00000000-0000-0000-0000-000000000001',
    'flow-control',
    'FlowControlService',
    2,
    100,
    1,
    10,
    NULL,
    0
);

MERGE INTO flow_control_schedule (
    UUID, job_name, bucket_name, job_type, handler_key,
    cron_expression, enabled, description, created_at, updated_at, version
) KEY (job_name)
VALUES (
    '00000000-0000-0000-0000-000000000101',
    'process-flow-flow-control',
    'flow-control',
    'BUCKET_MAINTAIN',
    NULL,
    '0 0/1 * * * ?',
    TRUE,
    '示範令牌桶每分鐘維護補水與超時請求回收排程',
    CURRENT_TIMESTAMP,
    CURRENT_TIMESTAMP,
    0
);

MERGE INTO flow_control_schedule (
    UUID, job_name, bucket_name, job_type, handler_key,
    cron_expression, enabled, description, created_at, updated_at, version
) KEY (job_name)
VALUES (
    '00000000-0000-0000-0000-000000000102',
    'sample-flow-consume',
    'flow-control',
    'PULL_CONSUMER',
    'sample-flow-consume',
    '0/30 * * * * ?',
    TRUE,
    '示範 Pull 拉取消費排程（每 30 秒定量拉取消化排隊請求）',
    CURRENT_TIMESTAMP,
    CURRENT_TIMESTAMP,
    0
);

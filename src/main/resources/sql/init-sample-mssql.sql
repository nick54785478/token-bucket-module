-- ============================================================================
-- Token Bucket Flow Control Module - Sample Initial Data (MSSQL)
-- 供 MSSQL 環境執行完 schema-mssql.sql 後匯入示範令牌桶與動態排程（冪等可重跑）
-- ============================================================================

IF NOT EXISTS (SELECT 1 FROM dbo.token_bucket WHERE bucket_name = N'flow-control')
BEGIN
    INSERT INTO dbo.token_bucket (
        UUID, bucket_name, system, token_count, capacity,
        refill_interval_minutes, refill_amount, last_refill_time, version
    ) VALUES (
        '00000000-0000-0000-0000-000000000001',
        N'flow-control',
        N'FlowControlService',
        2,
        100,
        1,
        10,
        NULL,
        0
    );
END;
GO

IF NOT EXISTS (SELECT 1 FROM dbo.flow_control_schedule WHERE job_name = N'process-flow-flow-control')
BEGIN
    INSERT INTO dbo.flow_control_schedule (
        UUID, job_name, bucket_name, job_type, handler_key,
        cron_expression, enabled, description, created_at, updated_at, version
    ) VALUES (
        '00000000-0000-0000-0000-000000000101',
        N'process-flow-flow-control',
        N'flow-control',
        'BUCKET_MAINTAIN',
        NULL,
        '0 0/1 * * * ?',
        1,
        N'示範令牌桶每分鐘維護補水與超時請求回收排程',
        SYSUTCDATETIME(),
        SYSUTCDATETIME(),
        0
    );
END;
GO

IF NOT EXISTS (SELECT 1 FROM dbo.flow_control_schedule WHERE job_name = N'sample-flow-consume')
BEGIN
    INSERT INTO dbo.flow_control_schedule (
        UUID, job_name, bucket_name, job_type, handler_key,
        cron_expression, enabled, description, created_at, updated_at, version
    ) VALUES (
        '00000000-0000-0000-0000-000000000102',
        N'sample-flow-consume',
        N'flow-control',
        'PULL_CONSUMER',
        N'sample-flow-consume',
        '0/30 * * * * ?',
        1,
        N'示範 Pull 拉取消費排程（每 30 秒定量拉取消化排隊請求）',
        SYSUTCDATETIME(),
        SYSUTCDATETIME(),
        0
    );
END;
GO

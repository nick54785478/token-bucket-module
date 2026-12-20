-- ============================================================================
-- Token Bucket Flow Control Module - MSSQL Production Schema
-- ============================================================================

IF OBJECT_ID(N'dbo.token_bucket', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.token_bucket (
        UUID                    VARCHAR(36)   NOT NULL PRIMARY KEY,
        bucket_name             NVARCHAR(100) NOT NULL,
        system                  NVARCHAR(100) NOT NULL,
        token_count             INT           NOT NULL,
        capacity                INT           NOT NULL,
        refill_interval_minutes INT           NOT NULL,
        refill_amount           INT           NOT NULL,
        last_refill_time        DATETIME2(6)  NULL,
        version                 BIGINT        NOT NULL DEFAULT 0,
        CONSTRAINT uk_token_bucket_name UNIQUE (bucket_name)
    );
END;
GO

IF OBJECT_ID(N'dbo.queued_request', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.queued_request (
        UUID                  VARCHAR(36)   NOT NULL PRIMARY KEY,
        bucket_name           NVARCHAR(100) NOT NULL,
        system                NVARCHAR(100) NOT NULL,
        type                  NVARCHAR(100) NOT NULL,
        class_type            NVARCHAR(255) NOT NULL,
        content               NVARCHAR(MAX) NULL,
        error_message         NVARCHAR(MAX) NULL,
        status                VARCHAR(20)   NOT NULL,
        retry_count           INT           NOT NULL DEFAULT 0,
        max_retries           INT           NOT NULL DEFAULT 3,
        processing_started_at DATETIME2(6)  NULL,
        created_date          DATETIME2(6)  NOT NULL,
        last_updated_date     DATETIME2(6)  NOT NULL
    );

    CREATE INDEX idx_queued_request_poll
        ON dbo.queued_request (bucket_name, status, created_date);

    CREATE INDEX idx_queued_request_processing
        ON dbo.queued_request (status, processing_started_at);
END;
GO

IF OBJECT_ID(N'dbo.distributed_lock', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.distributed_lock (
        lock_key   NVARCHAR(100) NOT NULL PRIMARY KEY,
        owner_id   NVARCHAR(100) NOT NULL,
        expires_at DATETIME2(6)  NOT NULL,
        created_at DATETIME2(6)  NOT NULL
    );

    CREATE INDEX idx_distributed_lock_expires_at
        ON dbo.distributed_lock (expires_at);
END;
GO

IF OBJECT_ID(N'dbo.flow_control_schedule', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.flow_control_schedule (
        UUID            VARCHAR(36)   NOT NULL PRIMARY KEY,
        job_name        NVARCHAR(100) NOT NULL,
        bucket_name     NVARCHAR(100) NOT NULL,
        job_type        VARCHAR(30)   NOT NULL DEFAULT 'BUCKET_MAINTAIN',
        handler_key     NVARCHAR(100) NULL,
        cron_expression VARCHAR(100)  NOT NULL,
        enabled         BIT           NOT NULL DEFAULT 1,
        description     NVARCHAR(255) NULL,
        created_at      DATETIME2(6)  NOT NULL,
        updated_at      DATETIME2(6)  NOT NULL,
        version         BIGINT        NOT NULL DEFAULT 0,
        CONSTRAINT uk_flow_schedule_job_name UNIQUE (job_name)
    );

    CREATE INDEX idx_flow_schedule_bucket_enabled
        ON dbo.flow_control_schedule (bucket_name, enabled);
END;
GO

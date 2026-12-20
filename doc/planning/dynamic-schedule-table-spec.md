# 資料庫驅動動態排程表與同步排程設計規格（`flow_control_schedule`）

> **文件狀態**：已實作並通過全量測試（對應 Backlog `[BL-01]` 與 `[BL-03]` 排程啟停能力）  
> **適用架構**：分散式多節點 `RAMJobStore`（無須建置 Quartz 官方 11 張 `QRTZ_*` 叢集表）  
> **建立日期**：2026-12-20

---

## 一、背景與設計目標

本模組採「資料庫 `token_bucket` 表為令牌桶唯一真相來源」，並透過獨立的 `flow_control_schedule` 表與 `ScheduleSyncJob`（Reconciliation Loop）在多節點 `RAMJobStore` 環境下解決兩項核心需求：
1. **跨節點即時同步排程（`[BL-01]`）**：單一節點透過管理 API 新增／修改／刪除排程或維運人員調整 DB 設定時，其餘運行中節點可免重啟自動感知並差異對齊本地 Quartz 排程。
2. **單桶排程開關與多排程擴充（`[BL-03]`）**：無須重啟微服務即可啟停特定排程，並透過 `FlowScheduleJobType`（`BUCKET_MAINTAIN` / `PULL_CONSUMER`）統一管理維護補水與 Pull 消費排程。

本設計導入 **Control Plane（`flow_control_schedule` 表）+ Reconciliation Loop（固定同步排程 `ScheduleSyncJob`）** 模式，僅增加 1 張輕量配置表即可在多節點間達成免重啟、宣告式、冪等對齊的動態排程管理。

### 為什麼獨立建表，而非將排程欄位塞進 `token_bucket`？
1. **讀寫隔離、避免鎖競爭**：`token_bucket` 屬高頻併發異動表（每次即時請求皆 `UPDATE token_count`），`flow_control_schedule` 屬低頻配置表，拆表可避免排程巡檢與高併發扣減互相干擾。
2. **一對多擴充彈性**：同一個 `bucket_name` 未來可同時掛載「維護補水排程（`BUCKET_MAINTAIN`）」與「Pull 消費排程（`PULL_CONSUMER`）」，互不擠壓欄位結構。

---

## 二、整體架構與互動關係

```mermaid
flowchart TD
    Admin["維運人員 / 管理 API<br/>(FlowScheduleAdminController)"] -->|CRUD / 啟停開關| DB_SCH[("flow_control_schedule 表<br/>(低頻排程定義唯一真相來源)")]
    DB_SCH -.->|參考驗證 bucket_name 存在| DB_TB[("token_bucket 表<br/>(高頻 Token 狀態與容量參數)")]

    subgraph NodeA["節點 A（RAMJobStore）"]
        SyncA["ScheduleSyncJob<br/>（固定排程，每 30s/60s，不加分散式鎖）"]
        QA["本地 Quartz Scheduler<br/>process-flow-api-1 / api-2 ..."]
        SyncA -->|Diff-Only 差異比對| QA
    end

    subgraph NodeB["節點 B（RAMJobStore）"]
        SyncB["ScheduleSyncJob<br/>（固定排程，每 30s/60s，不加分散式鎖）"]
        QB["本地 Quartz Scheduler<br/>process-flow-api-1 / api-2 ..."]
        SyncB -->|Diff-Only 差異比對| QB
    end

    DB_SCH --> SyncA
    DB_SCH --> SyncB

    AOP["@FlowControl (FlowControlAspect)<br/>即時請求入口攔截"] -->|只讀寫 Token / 入隊，不碰 Quartz| DB_TB
```

---

## 三、資料表設計（`flow_control_schedule`）

### 1. 欄位規格

| 欄位名稱 | MSSQL 型別 | 必填 | 預設值 | 說明 |
| --- | --- | :---: | --- | --- |
| `UUID` | `VARCHAR(36)` PK | 是 | UUID | 主鍵識別碼 |
| `job_name` | `NVARCHAR(100)` | 是 | — | 排程唯一名稱（唯一約束 `uk_flow_schedule_job_name`，對應 Quartz `JobKey`） |
| `bucket_name` | `NVARCHAR(100)` | 是 | — | 綁定的目標令牌桶名稱（寫入 `JobDataMap`，須已存在於 `token_bucket` 表） |
| `job_type` | `VARCHAR(30)` | 是 | `'BUCKET_MAINTAIN'` | 任務類型白名單（`BUCKET_MAINTAIN` 對應 `ProcessFlowJob`；未來可擴充 `PULL_CONSUMER`） |
| `handler_key` | `NVARCHAR(100)` | 否 | `NULL` | 擴充保留欄位：當 `job_type = PULL_CONSUMER` 時對應白名單註冊之 Spring Bean／Handler 鍵值（嚴禁存放任意反射 `className`） |
| `cron_expression` | `VARCHAR(100)` | 是 | — | 標準 Quartz Cron 表達式（例如 `0 0/1 * * * ?`） |
| `enabled` | `BIT` | 是 | `1` | 排程啟停開關（`1` = 啟用並同步至各節點 Quartz；`0` = 停用並自各節點 Quartz 移除） |
| `description` | `NVARCHAR(255)` | 否 | `NULL` | 排程用途與維運備註 |
| `created_at` | `DATETIME2(6)` | 是 | UTC Now | 建立時間（UTC） |
| `updated_at` | `DATETIME2(6)` | 是 | UTC Now | 最後異動時間（UTC） |
| `version` | `BIGINT` | 是 | `0` | JPA 樂觀鎖版本號 |

### 2. MSSQL DDL（已納入 `src/main/resources/sql/schema-mssql.sql`）

```sql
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
```

---

## 四、與 `@FlowControl` 註解的互動與行為邊界（必讀）

本設計與程式碼中的 `@FlowControl`（`FlowControlAspect`）**架構上完全無衝突**（AOP 走原子扣減 SQL、排程走 CAS 原子補發 SQL，僅透過 `bucket_name` 鬆耦合銜接），但維運上必須明確區分以下 3 個行為邊界：

### 1. ⚠️ 排程開關（`flow_control_schedule.enabled=false`）≠ 關閉限流放行
| 操作 | 實際影響範圍 | 結果 |
| --- | --- | --- |
| **關閉排程開關**<br>（`flow_control_schedule.enabled = false`） | 僅停止 Quartz 補水／維護（或消費）排程，**不影響 `@FlowControl` 攔截** | 桶內現有 Token 消耗完後不再補水，後續呼叫該方法的請求會**全部被擋下**（進入 `queued_request` 排隊或回傳 429）—— 適用於「**緊急止血／暫停消化**」 |
| **關閉限流機制**<br>（讓 `@FlowControl` 直接放行原方法） | 必須由 `FlowControlAspect` 在攔截當下檢查開關（如全域 `flow-control.enabled=false` 或未來另擴單桶放行開關） | 不扣 Token、不入隊，直接執行原方法 |

### 2. `bucket_name` 一致性防護
- 新增或更新 `flow_control_schedule` 時，應用層必須驗證 `bucket_name` 已存在於 `token_bucket` 表中，避免因命名拼錯（例如 `external-api` vs `external_api`）造成排程與 `@FlowControl` 脫鉤空轉。

### 3. Cron 頻率與 `token_bucket.refill_interval_minutes` 的節奏配合
- 維護排程（`BUCKET_MAINTAIN`）的 `cron_expression` 頻率建議**小於或等於**該桶的 `refill_interval_minutes`（例如統一維持每 1 分鐘 `0 0/1 * * * ?`）。
- 若 `refill_interval_minutes = 1` 但 Cron 設為每 2 或 5 分鐘執行，底層補發達標後**單次固定僅補 1 份 `refillAmount`**（不跨區間倍數暴衝），實際補水節奏將以較慢的 Cron 為準，同時管理服務於建立／更新時會輸出 `WARN` 提醒對齊兩者設定。

---

## 五、固定同步排程（`ScheduleSyncJob`）核心演算法與 4 大鐵律

### 1. 差異對齊流程（Reconciliation Loop）

```mermaid
sequenceDiagram
    participant Sync as ScheduleSyncJob (每節點各自執行)
    participant DB as flow_control_schedule 表
    participant Q as 本節點 Quartz Scheduler

    Sync->>DB: 查詢所有排程定義（managed 群組）
    Sync->>Q: 查詢本節點 managed 群組現有 JobKey 清單
    loop 逐筆比對 DB 排程定義（每筆獨立 try-catch）
        alt enabled = false
            Sync->>Q: 若本地存在則 deleteJob(jobKey)
        else enabled = true 且 Cron 合法
            alt 本地不存在
                Sync->>Q: scheduleJob(JobDetail, CronTrigger[DoNothing])
            else 本地已存在但 Cron 或 JobDataMap 變更
                Sync->>Q: rescheduleJob(triggerKey, newCronTrigger[DoNothing])
            else 本地已存在且設定完全一致
                Note over Sync,Q: 略過不動（嚴格冪等）
            end
        end
    end
    loop 巡檢「本地存在但 DB 已刪除」之孤兒 JobKey
        Sync->>Q: deleteJob(orphanJobKey)
    end
```

### 2. 實作必須遵守的 4 條鐵律
1. **鐵律一：`ScheduleSyncJob` 絕對不可加分散式鎖**
   - `ProcessFlowJob` 需加鎖（全叢集僅需 1 台執行補水）；但 **`ScheduleSyncJob` 必須讓叢集內每一台節點各自執行**，才能將 DB 變更同步到各節點記憶體內的 Quartz Scheduler。
   - 單機內標註 `@DisallowConcurrentExecution` 與 `MISFIRE_INSTRUCTION_DO_NOTHING`，避免同節點同步重疊。
2. **鐵律二：嚴格 Diff-Only 冪等比對，禁止每輪全刪重建**
   - 僅在「新增、Cron 異動、停用或刪除」時操作 Quartz；Cron 變更一律呼叫 `scheduler.rescheduleJob(...)` 原地平滑更新，並延續 `MISFIRE_INSTRUCTION_DO_NOTHING` 策略，防止無意義重置 Trigger 導致任務永遠等不到觸發。
   - 同步範圍嚴格限定於專屬 Quartz 群組（例如 `flow-control-managed`），絕不誤刪系統排程（`clean-expired-locks`、`schedule-sync` 或宿主微服務自建的其他 Quartz Job）。
3. **鐵律三：單筆異常隔離與安全護欄**
   - 寫入 API 與同步讀取時皆以 `CronExpression.isValidExpression(cron)` 檢核語法，並設定最低觸發間隔護欄（避免誤設每秒高頻 Cron 壓垮 DB）。
   - `ScheduleSyncJob` 迴圈內每筆排程獨立 `try-catch` 記錄 ERROR 日誌，確保單筆壞資料不會中斷其他正常排程的同步。
4. **鐵律四：任務類型白名單（禁止任意類名反射）**
   - 透過受控列舉 `FlowScheduleJobType` 映射至具體 `Job` 類別（例如 `BUCKET_MAINTAIN -> ProcessFlowJob.class`）；未來若支援 `PULL_CONSUMER`，須透過註冊表白名單比對 `handler_key`，杜絕任意類別載入風險。

### 3. 與啟動初始化（`ScheduleJobRegistrar`）的收斂關係
- 導入本設計後，系統啟動時 `ScheduleJobRegistrar` 僅註冊系統固定排程：
  1. `GlobalScheduleJobListener`
  2. `CleanExpiredLocksJob`（過期分散式鎖清理）
  3. `ScheduleSyncJob`（預設每 30 秒或每 1 分鐘同步一次，並於啟動當下立即執行一次初始對齊）
- 若宿主環境改用 Quartz JDBC Cluster JobStore，可透過開關 `flow-control.schedule.sync-enabled=false` 關閉同步排程，直接由 API 操作叢集 Scheduler。

---

## 六、預計模組分層與管理 API 規劃（遵循 `AGENTS.md`）

### 1. 分層元件配置

| 層級 | 套件路徑 | 元件 | 職責 |
| --- | --- | --- | --- |
| **Application** | `application/port/out/` | `FlowScheduleManagerPort` | 排程定義表持久化查詢／建立／更新／刪除合約（純 DTO） |
| **Application** | `application/service/` | `FlowScheduleCommandService` | 驗證 `bucketName` 存在性、`CronExpression` 合法性與頻率護欄，執行排程定義 CRUD 與觸發即時同步 |
| **Application** | `application/shared/{command,dto/schedule,vo,exception}/` | `CreateFlowScheduleCommand`、`UpdateFlowScheduleCommand`、`FlowScheduleJobType`（`vo/`）、`FlowScheduleGottenResult`、`FlowScheduleSyncSummaryResult`、`FlowScheduleNotFoundException`、`FlowScheduleAlreadyExistsException` | 純資料載體、白名單任務類型列舉 VO 與專屬例外 |
| **Infrastructure** | `infrastructure/persistence/schedule/` | `FlowControlSchedule`（Entity，Unicode 欄位採 `NVARCHAR`）、`FlowControlScheduleRepository` | 持久化實體與查詢介面 |
| **Infrastructure** | `infrastructure/adapter/` | `FlowScheduleManagerAdapter` | 實作 `FlowScheduleManagerPort` 與 Entity ↔ DTO 轉換 |
| **Configuration** | `config/registration/` | `FlowScheduleSynchronizer`、`ScheduleJobRegistrar` | 實作 `ScheduleSynchronizerPort`（Diff-Only 對齊與 Cron 護欄）與啟動註冊 |
| **Presentation** | `presentation/scheduler/` | `ScheduleSyncJob`、`PullConsumerJob` | 固定差異對齊同步排程（不加分散式鎖、`@DisallowConcurrentExecution`）與白名單 Pull 消費排程介面 |
| **Presentation** | `presentation/rest/`、`assembler/`、`resource/{in,out}/` | `FlowScheduleAdminController`、`FlowScheduleResourceAssembler`、`CreateFlowScheduleResource`、`UpdateFlowScheduleResource`、`FlowScheduleCreatedResource`、`FlowScheduleUpdatedResource`、`FlowScheduleListedResource`、`FlowScheduleDeletedResource`、`FlowScheduleSyncedResource` | 管理端點與純資料載體（預設啟用，可由 `flow-control.admin.enabled=false` 關閉） |

### 2. 管理 REST API（掛載於 `${flow-control.admin.base-path:/flow-control}/schedules`）

| Method & Path | 說明 | 關鍵回傳狀態 |
| --- | --- | --- |
| `GET /flow-control/schedules` | 查詢資料庫 `flow_control_schedule` 表中所有排程定義（依 `jobName` 排序） | `200` |
| `POST /flow-control/schedules` | 新增排程定義至 `flow_control_schedule`（檢核 `bucketName` 存在與 Cron 合法性）並觸發本節點立即對齊 | `201` / `400` / `404`（桶不存在）/ `409`（名稱重複） |
| `PATCH /flow-control/schedules/{jobName}` | 更新排程的 `cronExpression`、`enabled` 或 `description` | `200` / `400` / `404` |
| `DELETE /flow-control/schedules/{jobName}` | 自 DB 刪除排程定義並於各節點同步移除本地 Quartz Job | `200` / `404` |
| `POST /flow-control/schedules/sync-now` | 手動立即觸發本節點執行一次差異對齊（便於維運與整合測試） | `200` |

---

## 七、驗收標準（Acceptance Criteria）

- [x] 新增一筆 `enabled = true` 的排程紀錄至 `flow_control_schedule` 後，執行 `ScheduleSyncJob` 應於本地 Quartz 自動註冊對應 `JobKey` 與 `CronTrigger`（含 `MISFIRE_INSTRUCTION_DO_NOTHING`）。
- [x] 連續執行多輪 `ScheduleSyncJob` 且 DB 無異動時，不得重複刪除或重建既有 Trigger（嚴格冪等）。
- [x] 修改 DB 中 `cron_expression` 後，下一輪 `ScheduleSyncJob` 應以 `rescheduleJob` 原地更新 Trigger 為新 Cron。
- [x] 將 DB 中 `enabled` 改為 `false` 或刪除紀錄後，下一輪 `ScheduleSyncJob` 應自本地 Quartz 移除該排程，且不得誤刪 `clean-expired-locks` 等系統排程。
- [x] `ScheduleSyncJob` 執行不搶佔分散式鎖，確保多節點環境每台皆能獨立同步；單筆非法 Cron 資料僅記錄錯誤並隔離，不影響其餘正常排程同步。
- [x] 管理 API 傳入不存在的 `bucketName` 回傳 `404`、非法或過高頻 Cron 回傳 `400`、重複 `jobName` 回傳 `409`；且當 `flow-control.admin.enabled=false` 時不載入該 Controller。
- [x] 補齊單元測試與 H2 整合測試（皆含 Gherkin BDD 規格註解，`FlowScheduleSyncAndAdminApiTest`），並通過 `.\mvnw.cmd clean test` 與分層依賴檢查。

# 令牌桶限流排程架構分類與協作關係說明

本文件從現行系統架構視角（As-Built），完整說明 `token-bucket-module` 內部**四大類 Quartz 排程的分類邊界、群組隔離、協作關係與個別執行行為**，協助開發與維運人員快速掌握各排程在多節點分散式環境中的角色分工。

> **相關文件**：
> - 動態排程表設計背景與規格：[dynamic-schedule-table-spec.md](../planning/dynamic-schedule-table-spec.md)
> - 排程超時重疊與多節點併發風險分析：[schedule-overrun-and-concurrency-analysis.md](schedule-overrun-and-concurrency-analysis.md)
> - 完整限流流程與狀態機：[flow-control-flow.md](flow-control-flow.md)

---

## 一、排程分類總覽（兩大 Quartz 群組 × 四類排程）

本模組將所有背景排程嚴格劃分為兩個互不干擾的 Quartz 群組：
1. **系統固定群組（`flow-control`）**：由 [ScheduleJobRegistrar.java](../../src/main/java/com/example/demo/config/registration/ScheduleJobRegistrar.java) 於 `ApplicationReadyEvent` 啟動就緒時註冊，負責模組本身的基礎設施維護與排程同步，**絕不受動態孤兒清理邏輯影響**。
2. **資料庫受管群組（`flow-control-managed`）**：定義於資料庫 `flow_control_schedule` 表，由 [FlowScheduleSynchronizer.java](../../src/main/java/com/example/demo/config/registration/FlowScheduleSynchronizer.java) 以 **Diff-Only 冪等比對** 動態建立、原地重排（`rescheduleJob`）、停用移除與孤兒清理。

| 分類 | 代表類別 | Quartz 群組 | 註冊來源 | 跨節點分散式鎖 | 單機防重疊／Misfire | 讀寫資料表 |
| --- | --- | --- | --- | :---: | :---: | --- |
| **1. 動態排程同步類** | `ScheduleSyncJob` | `flow-control` | 開機固定註冊 | **嚴禁加鎖**<br>（每節點各跑） | `@DisallowConcurrentExecution`<br>`DoNothing` | 讀 `flow_control_schedule` |
| **2. 過期鎖清理類** | `CleanExpiredLocksJob` | `flow-control` | 開機固定註冊 | 無（純冪等刪除） | `@DisallowConcurrentExecution`<br>`DoNothing` | 刪 `distributed_lock` |
| **3. 單桶維護類**<br>（`BUCKET_MAINTAIN`） | `ProcessFlowJob` | `flow-control-managed` | `flow_control_schedule` 表 | **是**<br>（`lockKey = bucketName`） | `@DisallowConcurrentExecution`<br>`DoNothing` | 讀寫 `distributed_lock`、`queued_request`、`token_bucket` |
| **4. 業務 Pull 消費類**<br>（`PULL_CONSUMER`） | `PullConsumerJob` 實作<br>（如 `SampleFlowConsumeJob`、`SampleExternalApiConsumeJob`） | `flow-control-managed` | `flow_control_schedule` 表<br>+ `handlerKey` 白名單 | **否**<br>（靠行級鎖 + 原子扣減） | `@DisallowConcurrentExecution`<br>`DoNothing` | 扣 `token_bucket`、鎖定／記帳 `queued_request` |

---

## 二、排程協作關係全景圖

本模組採 **Control Plane（排程控制面）** 與 **Data Plane（配額供給面／業務消費面／清理維護面）** 解耦設計，各排程彼此**不直接互相呼叫**，而是透過資料庫四張表的明確狀態合約進行鬆耦合協作：

```mermaid
flowchart TD
    subgraph ControlPlane["Control Plane（排程控制面）"]
        AdminAPI["FlowScheduleAdminController<br/>管理 API（交易 afterCommit 即時對齊）"]
        Reg["ScheduleJobRegistrar<br/>開機就緒（ApplicationReadyEvent）"]
        SyncJob["1. ScheduleSyncJob<br/>[group: flow-control]<br/>每 30s 巡檢（無分散式鎖）"]
        Syncer["FlowScheduleSynchronizer<br/>Diff-Only 對齊 + 白名單映射 + Cron 護欄"]
    end

    DB_SCH[("flow_control_schedule 表<br/>動態排程唯一真相來源")]
    DB_LOCK[("distributed_lock 表<br/>單桶維護跨節點互斥鎖")]
    DB_TB[("token_bucket 表<br/>令牌水位、容量與補發參數")]
    DB_Q[("queued_request 表<br/>PENDING / PROCESSING / DONE / ERROR / DEAD")]

    subgraph DataPlane["Data Plane（受管執行與基礎清理面）"]
        CleanJob["2. CleanExpiredLocksJob<br/>[group: flow-control]<br/>每小時清理過期鎖"]
        MaintainJob["3. ProcessFlowJob<br/>[group: flow-control-managed]<br/>Per-Bucket 維護（BUCKET_MAINTAIN）"]
        PullJob["4. PullConsumerJob 實作<br/>[group: flow-control-managed]<br/>業務拉取消費（PULL_CONSUMER）"]
    end

    AdminAPI -->|CRUD 寫入| DB_SCH
    AdminAPI -.->|afterCommit 觸發| Syncer
    Reg -->|註冊系統排程 + 首次對齊| SyncJob
    Reg -->|註冊系統排程| CleanJob
    SyncJob -->|委派本機對齊| Syncer
    DB_SCH -->|讀取最新排程定義| Syncer

    Syncer -->|動態管理 Job / Trigger| MaintainJob
    Syncer -->|白名單 handlerKey 動態管理| PullJob

    CleanJob -->|刪除過期超過保留時數之鎖| DB_LOCK
    MaintainJob -->|搶鎖 / 釋放鎖| DB_LOCK
    MaintainJob -->|回收超時 PROCESSING -> PENDING| DB_Q
    MaintainJob -->|CAS 定時補水（上限 capacity）| DB_TB

    PullJob -->|claimQueuedRequests：行級鎖認領 + 原子批次扣減| DB_TB
    PullJob -->|標記 PROCESSING → 業務外呼 → DONE / ERROR / DEAD| DB_Q
```

### 關鍵協作分工原則
1. **控制與執行分離**：`ScheduleSyncJob` 只負責「讓各節點 Quartz 長得跟 `flow_control_schedule` 一模一樣」，不參與任何 Token 扣補或請求消費。
2. **補水與消費嚴格分離**：`ProcessFlowJob` 只做「回收卡死請求 + 定時補發 Token」，絕不執行業務外呼；`PullConsumerJob` 只按桶內現有剩餘 Token 拉取並呼叫外部／內部業務，**絕不順帶補水**。
3. **跨節點互斥與水平擴展各司其職**：
   - `ProcessFlowJob` 必須加分散式鎖（全叢集同一桶同時僅需 1 台執行維護）。
   - `PullConsumerJob` 不加分散式鎖（靠 DB 行級鎖 `UPDLOCK, READPAST, ROWLOCK` 讓多節點同時拉取不同 `PENDING` 請求，天然具備水平擴展能力）。
   - `ScheduleSyncJob` 嚴禁加分散式鎖（因採 `RAMJobStore`，每台節點都必須各自同步本地記憶體內的 Quartz）。

---

## 三、個別種類排程行為詳解

### 1. 動態排程同步類：`ScheduleSyncJob`
- **實作位置**：[ScheduleSyncJob.java](../../src/main/java/com/example/demo/presentation/scheduler/ScheduleSyncJob.java) + [FlowScheduleSynchronizer.java](../../src/main/java/com/example/demo/config/registration/FlowScheduleSynchronizer.java)
- **預設頻率**：`flow-control.schedule.sync-cron`（預設 `0/30 * * * * ?`，每 30 秒）；可透過 `flow-control.schedule.sync-enabled=false` 關閉（例如改用 Quartz JDBC Cluster 時）。
- **核心行為**：
  1. 啟動就緒時由 `ScheduleJobRegistrar` 立即執行一次首次對齊，縮短冷啟動空窗期。
  2. 每輪由 `FlowScheduleSynchronizer.syncManagedSchedules()`（方法級 `synchronized` 防止同機與 API `afterCommit` 同時修改本地 Quartz）執行六階段對齊：
     - **停用移除**：`enabled = false` 且本地存在 → `deleteJob`。
     - **安全護欄**：驗證 `CronExpression` 語法與多點取樣最短間隔 `>= min-schedule-interval-seconds`（預設 `10` 秒）。
     - **白名單解析**：`BUCKET_MAINTAIN` → `ProcessFlowJob`；`PULL_CONSUMER` → 依 `handlerKey` 比對 Spring 容器內所有 `PullConsumerJob` Bean，嚴禁任意類名反射。
     - **新增註冊**：本地不存在 → 註冊新 `JobDetail`（注入 `JobDataMap["bucketName"]`）與 `CronTrigger`（強制 `MISFIRE_INSTRUCTION_DO_NOTHING`）。
     - **Diff-Only 原地平滑更新**：目標類別或 `bucketName` 改變才重建 `JobDetail`；僅 Cron 或 Misfire 策略改變時呼叫 `rescheduleJob` 原地替換 Trigger；設定完全一致直接略過不動。
     - **孤兒清理與保護名單**：移除「本地受管群組存在但 DB 已刪除」的任務；但本輪因壞資料檢核失敗的排程會進入 `protectedFailedJobNames`，避免誤刪原運行中的健康排程。

---

### 2. 過期分散式鎖清理類：`CleanExpiredLocksJob`
- **實作位置**：[CleanExpiredLocksJob.java](../../src/main/java/com/example/demo/presentation/scheduler/CleanExpiredLocksJob.java)
- **預設頻率**：`flow-control.schedule.clean-locks-cron`（預設 `0 15 * * * ?`，每小時第 15 分）。
- **核心行為**：
  1. 呼叫 `DistributeLockManagerPort.clearAllExpiredLocks()`（交易邊界收斂在 Adapter 層，不在 Quartz Job 標註 `@Transactional`）。
  2. 批次刪除 `distributed_lock` 表中 `expires_at` 早於「當前 UTC − `expired-lock-retention-hours`（預設 2 小時）」的陳舊鎖紀錄，避免異常當機未釋放的歷史鎖長期堆積。
  3. **為什麼不直接影響搶鎖即時性**：搶鎖本身採用兩階段 `REQUIRES_NEW` 優先搶佔過期鎖（`updateIfExpiredOrOwned`），鎖一過期（預設 30 秒）即可被他節點接手；本排程單純負責「定期垃圾回收」。

---

### 3. 單桶維護類：`ProcessFlowJob`（`jobType = BUCKET_MAINTAIN`）
- **實作位置**：[ProcessFlowJob.java](../../src/main/java/com/example/demo/presentation/scheduler/ProcessFlowJob.java)
- **命名慣例**：`JobKey = process-flow-<bucketName>`，群組 `flow-control-managed`，透過 `JobDataMap` 攜帶 `bucketName`。
- **建議頻率**：每 1 分鐘（`0 0/1 * * * ?`）；應小於或等於該桶的 `refill_interval_minutes`，補發邏輯會即時讀取資料庫最新參數。
- **核心行為**：
  1. 檢查模組總開關 `flow-control.enabled`，並自 `JobDataMap` 取得專屬 `bucketName`（落實 Per-Bucket 故障隔離，不同桶完全並行）。
  2. 產生唯一 `ownerId`（UUID），以 `lockKey = bucketName`、`TTL = lock-ttl-seconds`（預設 30 秒）嘗試搶佔分散式鎖；未取得鎖（代表由其他節點維護中）則直接略過。
  3. 取得鎖後於純 DB 短交易內呼叫 `TokenBucketCommandService.maintainBucket(bucketName)`：
     - **步驟 A（防卡死自癒）**：將 `queued_request` 中停留在 `PROCESSING` 超過 `processing-timeout-seconds`（預設 300 秒）的紀錄回收為 `PENDING`（同時清空 `processing_started_at`），避免消費節點當機導致請求永久遺失。
     - **步驟 B（CAS 定時補水）**：以統一 UTC `Clock` 與 `refill-tolerance-seconds`（預設 5 秒誤差容許）計算應補區間數，透過 `WHERE last_refill_time = :expected`（或 `IS NULL`）CAS 原子更新補水（不超過 `capacity`），即使極端情境鎖過期也絕不重複補發。
  4. 於 `finally` 依 `lockKey + ownerId` 安全釋放鎖（絕不誤刪他節點搶佔的新鎖）。

---

### 4. 業務 Pull 消費類：`PullConsumerJob` 實作（`jobType = PULL_CONSUMER`）
- **介面與示範實作**：
  - 白名單合約：[PullConsumerJob.java](../../src/main/java/com/example/demo/presentation/scheduler/PullConsumerJob.java)（定義 `String getHandlerKey()`）
  - AOP 單筆重播示範：[SampleFlowConsumeJob.java](../../src/main/java/com/example/demo/presentation/scheduler/SampleFlowConsumeJob.java)（`handlerKey = "sample-flow-consume"`）
  - 外部 API 純入隊削峰示範：[SampleExternalApiConsumeJob.java](../../src/main/java/com/example/demo/presentation/scheduler/SampleExternalApiConsumeJob.java)（`handlerKey = "sample-external-api-consume"`）
- **核心行為**：
  1. 從 `JobDataMap` 讀取綁定的 `bucketName`，呼叫 `TokenBucketCommandService.claimQueuedRequests(bucketName[, maxBatchSize])`（短交易內完成）：
     - 檢查桶內現有可用 Token 數（不觸發補水）。
     - 依 `min(availableTokens, batchLimit)` 以行級鎖（MSSQL `WITH (UPDLOCK, READPAST, ROWLOCK)` / H2 `PESSIMISTIC_WRITE`）嚴格依 `created_date ASC`（FIFO）撈取候選請求。
     - 原子批次扣減 Token，依實際扣得數裁切清單並標記 `PROCESSING` 與寫入 `processing_started_at` 後提交釋放 DB 連線。
  2. **於資料庫交易外**逐筆依 `classType` 與 `PayloadSerializerPort` 反序列化還原負載，呼叫目標業務邏輯或外部 API（避免外部 HTTP 等待佔用 HikariCP 連線池）。
  3. 逐筆回報結果：
     - 成功 → `markRequestDone(uuid)`：狀態轉 `DONE`，清除 `errorMessage`，**保留 `processing_started_at`** 作為處理耗時軌跡。
     - 失敗 → `markRequestFailed(uuid, errorMessage)`：`retryCount + 1`；未達 `maxRetries` 轉 `ERROR` 並清空 `processing_started_at` 待重試，達上限轉 `DEAD` 死信隔離並保留最後一次 `processing_started_at`。

---

## 四、跨排程端對端協作時序（以新增外部 API 限流為例）

```mermaid
sequenceDiagram
    participant Admin as 維運／管理 API
    participant DB as DB (4 張表)
    participant Sync as ScheduleSyncJob<br/>(各節點)
    participant Maintain as ProcessFlowJob<br/>(BUCKET_MAINTAIN)
    participant Pull as PullConsumerJob<br/>(PULL_CONSUMER)
    participant Clean as CleanExpiredLocksJob

    Admin->>DB: 1. POST /buckets 建桶 + POST /schedules 建維護與消費兩筆排程
    Admin->>Sync: 2. 交易 afterCommit 本機立即同步（他節點由 ScheduleSyncJob 30s 內自動對齊）
    Note over DB: 3. 業務透過 @FlowControl 或 enqueueRequestsBatch 寫入 PENDING 佇列

    loop 每分鐘（BUCKET_MAINTAIN）
        Maintain->>DB: 搶 distributed_lock (lockKey=bucketName)
        Maintain->>DB: 回收超時 PROCESSING → PENDING + CAS 依間隔補發 Token
        Maintain->>DB: 依 ownerId 釋放鎖
    end

    loop 依消費 Cron（PULL_CONSUMER）
        Pull->>DB: claimQueuedRequests（行級鎖撈取 + 原子扣 Token + 標記 PROCESSING）
        Note over Pull: 交易外反序列化並呼叫外部 API
        Pull->>DB: markRequestDone（DONE，保留 processing_started_at）或 markRequestFailed
    end

    loop 每小時第 15 分
        Clean->>DB: 清理過期超過 2 小時的 distributed_lock 殘留紀錄
    end
```

---

## 五、微服務擴充新外部 API 排程清單

未來微服務新增第二、三支受保護外部 API 時，**完全無須修改任何系統排程或註冊器程式碼**，僅需三個步驟：
1. **建立消費 Job**：實作 `PullConsumerJob`（加 `@Component` 與 `@DisallowConcurrentExecution`），回傳唯一白名單 `getHandlerKey()` 並於 `execute()` 從 `JobDataMap` 讀取 `bucketName` 呼叫 `claimQueuedRequests`。
2. **註冊令牌桶**：透過 SQL／Flyway 或 `POST /flow-control/buckets` 建立該外部 API 專屬 `token_bucket`。
3. **註冊雙排程**：透過 SQL／Flyway 或 `POST /flow-control/schedules` 新增對應的 `BUCKET_MAINTAIN` 與 `PULL_CONSUMER`（填入步驟 1 的 `handlerKey`）紀錄，叢集內所有節點即於免重啟狀態下自動對齊啟用。

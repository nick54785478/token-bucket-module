# 分散式令牌桶限流流程說明（Pull 模式）

本文件說明 `token-bucket-module` 在分散式多節點環境下的完整運作流程、狀態流轉、併發安全設計與子專案整合方式。

---

## 一、角色與職責分工

| 元件 | 所屬層級 | 核心職責 |
| --- | --- | --- |
| **`ScheduleJobRegistrar` + `FlowScheduleSynchronizer`** | `config/registration` | 啟動就緒時註冊全域監聽器、`CleanExpiredLocksJob` 與 `ScheduleSyncJob`，並依資料庫 `flow_control_schedule` 表對受管群組 `flow-control-managed` 執行 Diff-Only 差異同步 |
| **`@FlowControl` + `FlowControlAspect`** | `application/annotation`、`presentation/aspect` | 攔截外對內／內對外單筆方法：有 Token 立即放行（異常回補），無 Token 依策略排隊或拒絕 |
| **`ProcessFlowJob` / `ScheduleSyncJob` / `CleanExpiredLocksJob`** | `presentation/scheduler` | 背景維護：單桶搶分散式鎖 → 回收超時 `PROCESSING` 請求 → 定時補發 Token；每節點獨立差異同步排程表；定期清理過期鎖 |
| **`TokenBucketCommandService`** | `application/service` | 提供 Pull 模式與批次接入核心命令：`maintainBucket`、`claimQueuedRequests`、`enqueueRequestsBatch`（純入隊削峰）、`acquireAndEnqueueBatch`（批次分流）、`restoreBucketTokens`、`markRequestDone`、`markRequestFailed` |
| **`TokenBucketQueryService` + `TokenBucketController`** | `application/service`、`presentation/rest` | 提供 `GET /flow-control/monitor?bucket={name}` 即時監控查詢（含 `capacity`、`refillIntervalMinutes` 與前 10 筆排隊明細） |
| **`TokenBucketAdminController` / `FlowScheduleAdminController`** | `presentation/rest` | 提供資料庫 `token_bucket` 建刪／動態調參／手動補水清空，以及 `flow_control_schedule` 動態排程 CRUD／啟停／立即同步 API |
| **宿主子專案（使用方）** | 外部子專案 | 在目標方法掛註解，並由自身排程／消費者主動呼叫 `claimQueuedRequests` 拉取資料、反序列化執行業務並回報結果 |

> **一句話總結**：AOP 負責「攔截與入隊」、Quartz 負責「補水與防卡死」、`TokenBucketCommandService` 負責「按配額安全發牌與記帳」、子專案負責「拿牌後自己做事並回報結果」。

---

## 二、核心運作流程與異常處理

### 1. 啟動初始化流程

```mermaid
flowchart LR
    A["Spring Boot 啟動就緒<br/>(ApplicationReadyEvent)"] --> B["FlowControlAutoConfiguration<br/>組裝 FlowControlRuntimeSettings / Clock / PayloadSerializerPort"]
    B --> C["ScheduleJobRegistrar<br/>註冊監聽器、CleanExpiredLocksJob 與 ScheduleSyncJob"]
    C --> D["FlowScheduleSynchronizer<br/>讀取 DB flow_control_schedule 表執行首次 Diff-Only 對齊"]
```

- `token_bucket.bucket_name` 具備 `UNIQUE` 約束（`uk_token_bucket_name`）；多節點同時啟動時若撞到唯一鍵衝突會安全略過，確保不會建立重複桶。
- Quartz 註冊預設不覆蓋已存在 Job（`overwrite-existing-jobs=false`），避免多節點滾動重啟時中斷其他節點正在執行的排程。

---

### 2. 即時請求攔截流程（Spring AOP）與接入模式邊界

對內限流掛載於 Controller／Service，對外限流掛載於 Outbound Service／Adapter。

> **效能與連線池保護提醒**：
> - `@FlowControl` AOP 適用於**單筆、低～中併發、零侵入**呼叫，且應掛載於**無外層 `@Transactional`** 的方法上，避免外部 HTTP 等待期間持續佔用 DB 連線池（HikariCP）。
> - 若單次有**大量批次資料（如數百筆待送外部 API）**或希望避免高併發爭搶 `token_bucket` 熱點列，請改用已實作的**程式化批次分流（`acquireAndEnqueueBatch`）**或**純入隊削峰（Queue-First：`enqueueRequestsBatch`）**，詳見 [batch-and-queue-first-ingestion-spec.md](../planning/batch-and-queue-first-ingestion-spec.md)。

```mermaid
sequenceDiagram
    participant Caller as 呼叫端
    participant Aspect as FlowControlAspect
    participant Bucket as TokenBucketManagerPort (DB)
    participant Queue as RequestQueueManagerPort (DB)
    participant Target as 目標方法 (@FlowControl)

    Caller->>Aspect: 呼叫標註 @FlowControl 的方法
    Aspect->>Bucket: acquireToken(bucketName)<br/>(原子 UPDATE WHERE token_count >= 1)
    alt 取得 Token 成功
        Aspect->>Target: joinPoint.proceed()
        alt 執行成功
            Target-->>Caller: 回傳執行結果
        else 執行拋出例外
            opt refundOnException = true
                Aspect->>Bucket: restoreTokens(bucketName, 1)
            end
            Aspect-->>Caller: 重新拋出原始例外
        end
    else Token 不足
        alt overflowStrategy = REJECT
            Aspect-->>Caller: 拋出 FlowControlRejectedException (HTTP 429)
        else overflowStrategy = QUEUE
            Aspect->>Queue: enqueueRequest(序列化 JSON + classType, 狀態 PENDING)
            Aspect-->>Caller: 中止原方法，直接返回 null
        end
    end
```

---

### 3. 背景維護排程流程（Per-Bucket 獨立 Quartz Job + 分散式鎖）

每個配置於資料庫 `flow_control_schedule` 表的啟用排程，皆由 `FlowScheduleSynchronizer`（啟動首次對齊、API 交易 `afterCommit` 即時同步及 `ScheduleSyncJob` 週期差異巡檢）註冊至本地 Quartz 受管群組 `flow-control-managed`（透過 `JobDataMap` 綁定專屬 `bucketName`）。維護排程（`BUCKET_MAINTAIN` → `ProcessFlowJob`）依該排程的 `cron_expression` 巡檢並即時套用 `token_bucket` 中的 `refill_interval_minutes` 與 `refill_amount`。搭配 `@DisallowConcurrentExecution` 與 `MISFIRE_INSTRUCTION_DO_NOTHING`，可確保**同桶不重疊、超時不連環追趕、不同桶完全並行互不阻塞**。

```mermaid
sequenceDiagram
    participant Quartz as ProcessFlowJob (Per-Bucket)
    participant Lock as DistributeLockManagerPort
    participant Cmd as TokenBucketCommandService
    participant Queue as RequestQueueManagerPort
    participant Bucket as TokenBucketManagerPort

    Quartz->>Quartz: 從 JobDataMap 取得專屬 bucketName
    Quartz->>Lock: acquireLock(bucketName, ownerId, ttl)<br/>(階段1: 搶過期鎖 / 階段2: INSERT 新鎖)
    alt 取得分散式鎖
        Quartz->>Cmd: maintainBucket(bucketName)
        Cmd->>Queue: recoverTimedOutProcessingRequests(超時 PROCESSING -> PENDING)
        Cmd->>Bucket: fillTokensByInterval(bucketName)<br/>(依 UTC Clock 與容許誤差原子補發，上限 capacity)
        Quartz->>Lock: releaseLock(bucketName, ownerId)
    else 鎖由他節點持有
        Quartz-->>Quartz: 跳過本輪
    end
```

- 另有 `CleanExpiredLocksJob`（預設每小時第 15 分）呼叫 `clearAllExpiredLocks()`，清理過期超過 `expired-lock-retention-hours`（預設 2 小時）的殘留鎖紀錄。

---

### 4. 子專案 Pull 拉取消費流程

子專案於自身排程或背景消費者中，透過 `TokenBucketCommandService` 主動拉取與回報：

```mermaid
sequenceDiagram
    participant Consumer as 子專案消費者 / 排程
    participant Cmd as TokenBucketCommandService
    participant Bucket as TokenBucketManagerPort
    participant Queue as RequestQueueManagerPort

    Consumer->>Cmd: claimQueuedRequests(bucketName, maxBatchSize)
    Note over Cmd,Queue: 單一 @Transactional 內執行（嚴格分離：不觸發補發）
    Cmd->>Bucket: getAvailableTokenCount(bucketName)
    Cmd->>Queue: dequeueRequests(bucketName, min(availableTokens, maxBatchSize))<br/>(MSSQL: UPDLOCK, READPAST, ROWLOCK)
    Cmd->>Bucket: acquireTokens(bucketName, candidates.size())<br/>(原子批次扣減並回傳實際扣得數量)
    Cmd->>Queue: markProcessing(前 actualAcquired 筆 ID)<br/>(寫入 PROCESSING 與 processing_started_at)
    Cmd-->>Consumer: 回傳 List<QueuedRequestGottenResult>

    loop 逐筆處理認領清單
        Consumer->>Consumer: 依 classType 與 content 反序列化並執行業務
        alt 執行成功
            Consumer->>Cmd: markRequestDone(uuid)
        else 執行失敗
            Consumer->>Cmd: markRequestFailed(uuid, errorMessage)
        end
    end
```

---

### 5. 排隊請求狀態機（`QueuedRequest`）

```mermaid
stateDiagram-v2
    [*] --> PENDING : AOP Token 不足或批次入隊寫入佇列
    PENDING --> PROCESSING : claimQueuedRequests 認領並扣 Token
    PROCESSING --> PENDING : 消費節點當機超時\n(maintainBucket 自動回收)
    PROCESSING --> DONE : markRequestDone (處理成功，保留 processing_started_at)
    PROCESSING --> ERROR : markRequestFailed\n(retryCount < maxRetries，清空 processing_started_at)
    ERROR --> PROCESSING : 下一輪重新認領重試
    PROCESSING --> DEAD : markRequestFailed\n(retryCount >= maxRetries，保留 processing_started_at)
    DONE --> [*]
    DEAD --> [*] : 死信隔離，不再自動消費或扣 Token
```

---

### 6. 執行期例外與 Token 回補策略對照

當系統已經**消耗 Token 並進入目標業務／外部 API 執行階段**卻拋出例外時，三條接入路徑採用不同的預設策略以兼顧資料一致性與下游保護：

| 執行路徑 | 發生例外時是否回補 Token | 請求後續處理 | 實作位置 |
| --- | :---: | --- | --- |
| **1. 宣告式單筆 AOP**<br>（`@FlowControl`） | **預設自動回補 1 枚**<br>（`refundOnException = true`，受 `capacity` 上限保護且不改 `last_refill_time`） | **原樣重新拋出例外**（絕不吞錯），交由呼叫端或統一例外處理器回應 | `FlowControlAspect.handle`<br>→ `TokenBucketManagerAdapter.restoreTokens`<br>→ `TokenBucketRepository.restoreTokensAtomically` |
| **2. Pull 消費排程**<br>（`claimQueuedRequests`） | **預設不自動回補** | 呼叫 `markRequestFailed(uuid, errorMessage)` 累計 `retryCount`；未達上限轉 `ERROR` 待下輪重試，達 `maxRetries` 轉 `DEAD` 死信隔離。若節點中途當機則由 `ProcessFlowJob` 超時回收回 `PENDING` | `PullConsumerJob` 實作<br>→ `TokenBucketCommandService.markRequestFailed`<br>→ `QueuedRequest.markError` |
| **3. 程式化批次分流**<br>（`acquireAndEnqueueBatch`） | **由呼叫端顯式決定** | 呼叫端依實際失敗性質，可主動呼叫 `restoreBucketTokens(bucketName, failedCount)` 退還配額，或改呼 `enqueueRequestsBatch` 寫入佇列重試 | `TokenBucketCommandService.restoreBucketTokens` |

#### 設計考量說明
1. **為什麼 AOP 預設自動回補？**：即時呼叫發生本地檢核錯誤、短暫連線拒絕或參數異常時，未完成服務即可退還 1 枚配額，避免無效錯誤浪費額度；若該外呼其實已打到外部系統並消耗對方配額，可在該方法將 `@FlowControl(refundOnException = false)` 關閉回補。
2. **為什麼 Pull 消費失敗預設不回補？**：Pull 消費端主要用於呼叫外部系統；若下游發生超時或 `5xx` 故障時還將 Token 退回桶內，會導致失敗請求在下游脆弱時不斷回補額度反覆重打（打爆下游）。改以「不退 Token + `ERROR` 重試計數 + `DEAD` 死信隔離」，既可自然降速又能防止毒藥請求無限耗損配額。若特定業務確認連外呼都尚未送出（例如本地組裝失敗），消費端仍可主動呼叫 `tokenBucketCommandService.restoreBucketTokens(bucketName, 1)`。
3. **原子回補安全保證**：所有回補皆透過 `TokenBucketRepository.restoreTokensAtomically` 單條 SQL 執行（`CASE WHEN token_count + :amount > capacity THEN capacity ELSE token_count + :amount END`），保證不超過 `capacity` 上限且**絕不異動 `last_refill_time`**，不會干擾定時補水週期。

---

## 三、分散式併發與安全保證機制

| 風險場景 | 防護機制 | 實作位置 |
| --- | --- | --- |
| **高併發即時搶 Token 超扣** | 資料庫原子條件更新 `WHERE token_count >= :amount` | `TokenBucketRepository.decrementTokensAtomically` |
| **多節點排程同時補發 Token** | 資料庫分散式鎖（兩階段 `REQUIRES_NEW`：先搶過期鎖再 `INSERT`） | `DistributeLockManagerAdapter.acquireLock` |
| **多消費者同時 Pull 撈到重複請求** | MSSQL 行級鎖 `WITH (UPDLOCK, READPAST, ROWLOCK)` + 同交易內轉 `PROCESSING` | `RequestQueueRepository.fetchNextBatchForProcess`、`TokenBucketCommandService.claimQueuedRequests` |
| **排程補發同時被即時流量搶走 Token** | 嚴格比對 `acquireTokens` 實際扣得筆數裁切認領清單，絕不超額放行 | `TokenBucketCommandService.claimQueuedRequests` |
| **消費節點處理到一半當機** | `processing_started_at` 超過 `processingTimeoutSeconds` 自動回收為 `PENDING` | `RequestQueueRepository.recoverTimedOutProcessingRequests` |
| **有毒請求（Poison Pill）無限失敗餓死佇列** | 累計 `retry_count`，達 `max_retries` 轉為 `DEAD` 隔離 | `QueuedRequest.markError` |
| **多節點時鐘偏移與排程抖動漏補／暫停暴衝** | 全面統一 UTC `Clock` + `refill-tolerance-seconds` 誤差容許 + 達標單次固定補 1 份 `refillAmount`（防停機或慢 Cron 暴衝） | `TokenBucketManagerAdapter.fillTokensByInterval` |
| **多節點同時啟動建出重複桶** | `token_bucket.bucket_name` 設 `UNIQUE` 約束 + 擷取唯一鍵衝突 | `TokenBucket`、`TokenBucketManagerAdapter.generateTokenBucket` |

---

## 四、微服務移植與整合範例

> **分工提醒**：即時請求有 Token 時由 AOP 當場扣減放行；超限採 `REJECT` 策略時無需消費排程；超限採 `QUEUE` 策略（或純入隊 Queue-First 模式）時，微服務須配置一支 Pull 消費排程（步驟 3）定期呼叫 `claimQueuedRequests`，排隊資料才會被拉出扣 Token 並重送。若目標方法會呼叫耗時的外部 API，切勿在外層包覆 `@Transactional` 以免耗盡 DB 連線池。

### 1. 環境設定（`application.yml`）與資料庫註冊令牌桶

令牌桶本身由資料庫 `token_bucket` 表管理（不再透過 `application.yml` 靜態配置），`application.yml` 僅保留模組運作與排程協調參數：

```yaml
flow-control:
  enabled: true
  database:
    dialect-mode: mssql
  monitor:
    enabled: true
    base-path: /flow-control
  admin:
    enabled: true # 預設啟用（權限控管屬宿主微服務／API Gateway 職責，不需要時可設為 false）
    base-path: /flow-control
    max-capacity-limit: 100000
  schedule:
    enabled: true
    sync-cron: "0/30 * * * * ?"
    clean-locks-cron: "0 15 * * * ?"
    lock-ttl-seconds: 30
    processing-timeout-seconds: 300
    default-claim-batch-size: 50
```

透過 SQL／Flyway 或管理 API 註冊令牌桶與對應動態排程（`POST /flow-control/schedules` 建立後即於 `afterCommit` 同步至本節點 Quartz，其他節點由 `ScheduleSyncJob` 自動對齊）：

```http
POST /flow-control/buckets
Content-Type: application/json

{
  "bucketName": "external-payment-api",
  "system": "PaymentGateway",
  "initialTokens": 10,
  "capacity": 100,
  "refillIntervalMinutes": 1,
  "refillAmount": 10
}
```

```http
POST /flow-control/schedules
Content-Type: application/json

{
  "jobName": "process-flow-external-payment-api",
  "bucketName": "external-payment-api",
  "jobType": "BUCKET_MAINTAIN",
  "cronExpression": "0 0/1 * * * ?",
  "enabled": true,
  "description": "每分鐘補水與超時請求回收"
}
```

### 2. 在目標方法掛上 `@FlowControl`

```java
@FlowControl(
    bucket = "external-payment-api",
    system = "PaymentGateway",
    type = "send-request",
    refundOnException = true,
    maxRetries = 3
)
public void charge(PaymentRequest request) {
    paymentGatewayClient.send(request);
}
```

### 3. 子專案主動 Pull 拉取消化

```java
List<QueuedRequestGottenResult> claimed =
        tokenBucketCommandService.claimQueuedRequests("external-payment-api", 20);

for (QueuedRequestGottenResult item : claimed) {
    try {
        PaymentRequest payload = payloadSerializerPort.deserialize(
                item.content(), item.classType(), PaymentRequest.class);
        paymentGatewayClient.send(payload);
        tokenBucketCommandService.markRequestDone(item.uuid());
    } catch (Exception ex) {
        tokenBucketCommandService.markRequestFailed(item.uuid(), ex.getMessage());
    }
}
```

# 排程超時重疊與併發執行風險分析

> **適用範圍**：`token-bucket-module`（Quartz 排程 + 分散式鎖 + Pull 拉取消費架構）  
> **核心問題**：當排程設為「每 1 分鐘觸發一次」，若單次執行時間超過 1 分鐘，下一輪是否會觸發？在單節點與多節點環境下各自會產生什麼影響與風險？  
> **建立日期**：2026-12-10

---

## 一、快速結論總表

| 維度 | 排程類型 | 超過 1 分鐘時，下一輪會執行嗎？ | 資料是否安全？ | 主要風險 |
| --- | --- | --- | --- | --- |
| **單節點（同 Bucket）** | `ProcessFlowJob` / `SampleFlowConsumeJob` | **不會同時重疊**（受 `@DisallowConcurrentExecution` 保護），且已套用 `DoNothing` Misfire 策略，**錯過的觸發點直接略過，等下一個正常 Cron 週期** | 安全 | 若消費邏輯無 Timeout 仍可能長期佔用 Quartz 執行緒池 |
| **多節點（跨實例）** | `ProcessFlowJob`（維護排程） | 若超過 `lock-ttl-seconds`（預設 30 秒），**其他節點第 1 分鐘會搶佔過期鎖並進入執行** | **安全**（釋放鎖驗 `ownerId` + 補水採 DB CAS 原子比對，不重複補 Token） | 代表 DB 已有嚴重鎖表或慢查詢，多節點進場會加重 DB 負載 |
| **多節點（跨實例）** | 子專案 Pull 消費排程（如 `SampleFlowConsumeJob`） | **其他節點第 1 分鐘會照常執行**，透過行級鎖拉走其他 `PENDING` 請求（正常情況屬水平擴展） | **超時門檻內安全；超過 `processing-timeout-seconds` 會重複執行** | 若單輪耗時大於 `processing-timeout-seconds`（預設 300 秒），未處理完的 `PROCESSING` 請求會被回收回 `PENDING` 導致重複呼叫下游 |

---

## 二、單節點行為分析（`@DisallowConcurrentExecution` 與 Misfire）

### 1. 同節點同 JobKey 不會併發重疊
本模組的 [ProcessFlowJob.java](../../src/main/java/com/example/demo/presentation/scheduler/ProcessFlowJob.java) 與 [SampleFlowConsumeJob.java](../../src/main/java/com/example/demo/presentation/scheduler/SampleFlowConsumeJob.java) 皆標註 `@DisallowConcurrentExecution`：
- Quartz 針對**同一個 `JobKey`**（例如 `process-flow-flow-control`）會確保單一 JVM 內同一時間最多只有一個執行實例。
- 由於維護排程採 Per-Bucket 隔離，**不同 Bucket 之間（不同 `JobKey`）仍完全並行**，不會因單一桶超時而拖累其他桶。

### 2. Misfire（錯過觸發）策略：`MISFIRE_INSTRUCTION_DO_NOTHING`（已實作）
原本 Quartz 預設採 `MISFIRE_INSTRUCTION_FIRE_ONCE_NOW`，當排程超時結束後會立刻補觸發一次錯過的執行，導致連環滿載追趕；[JobConfigurationFactory.java](../../src/main/java/com/example/demo/infrastructure/quartz/factory/JobConfigurationFactory.java) 現已於 `CronScheduleBuilder` 統一套用 `.withMisfireHandlingInstructionDoNothing()`：

```mermaid
sequenceDiagram
    participant Q as Quartz Scheduler
    participant J as Job (同節點同 JobKey)
    Note over Q,J: Cron = 每 1 分鐘（00:00, 00:01, 00:02）
    Q->>J: 00:00 觸發第 1 輪
    Note over J: 執行耗時 75 秒（超過 1 分鐘）
    Q--xJ: 00:01 到達，由 @DisallowConcurrentExecution 阻止併發
    J-->>Q: 00:01:15 第 1 輪結束
    Note over Q,J: DoNothing 策略略過 00:01 錯過的觸發，保留緩衝空檔
    Q->>J: 00:02:00 正常觸發下一輪
```

---

## 三、多節點分散式環境分析

在多節點採用 `RAMJobStore`（未建置 Quartz JDBC Cluster）時，`@DisallowConcurrentExecution` 僅限單機生效，因此各節點的 Quartz 仍會依各自時間準時觸發。

### 情境 A：`ProcessFlowJob`（維護排程：回收超時 + 補發 Token）
- **跨節點互斥**：透過 `DistributeLockManagerPort` 取得資料庫分散式鎖，預設 `flow-control.schedule.lock-ttl-seconds=30`。
- **若節點 A 執行超過 30 秒**：
  1. 分散式鎖過期，節點 B 於第 1 分鐘透過 `updateIfExpiredOrOwned` 搶佔該鎖並覆寫新的 `owner_id`。
  2. **為什麼不會重複補 Token？**
     - **防誤刪鎖**：節點 A 在 `finally` 釋放鎖時條件為 `WHERE lock_key = :key AND owner_id = :ownerId`，不會誤刪節點 B 持有的新鎖。
     - **CAS 防重複補發**：補發 Token 採用 `TokenBucketRepository.refillByIntervalCas`，條件包含 `AND last_refill_time = :expectedLastRefillTime`，同一補發區間最多僅有一台節點能更新成功（受影響筆數為 `1`），另一台更新筆數為 `0` 自動略過。
- **維運警訊**：`ProcessFlowJob` 僅包含純 DB 短交易（正常耗時毫秒級）。若執行超過 30 秒甚至 1 分鐘，通常代表資料庫發生嚴重鎖競爭、慢查詢或連線池打滿，應立即排查資料庫狀態。

### 情境 B：子專案 Pull 消費排程（如 `SampleFlowConsumeJob`）
Pull 消費排程常需呼叫外部 API 或執行耗時業務邏輯，是實務上**最容易超過排程週期**的環節。

#### 1. 正常超時（執行時間介於 1 分鐘 ～ `processing-timeout-seconds` 之間）
- 第 1 分鐘節點 B 觸發並呼叫 `claimQueuedRequests(bucketName)`。
- 由於底層使用行級鎖（MSSQL `WITH (UPDLOCK, READPAST, ROWLOCK)` / 標準 JPA `PESSIMISTIC_WRITE`）並於交易內立即標記 `PROCESSING`，節點 B 只會拉走**尚未被節點 A 認領的其他 `PENDING` 請求**，形成多節點並行消化，**不會發生重複拉取**。

#### 2. 危險超時（執行時間超過 `processing-timeout-seconds`，預設 300 秒）

```mermaid
sequenceDiagram
    participant NA as 節點 A (Pull 消費排程)
    participant DB as queued_request 表
    participant PF as ProcessFlowJob (維護排程)
    participant NB as 節點 B (Pull 消費排程)

    NA->>DB: 00:00 一次認領 100 筆（全數標記 PROCESSING）
    Note over NA: 逐筆呼叫外部 API（每筆 5 秒，共需 500 秒）
    PF->>DB: 05:01 巡檢發現第 61~100 筆停在 PROCESSING 超過 300 秒
    PF->>DB: 誤判節點 A 當機，將第 61~100 筆回收為 PENDING
    NB->>DB: 06:00 認領已被回收的第 61~100 筆並標記 PROCESSING
    Note over NA,NB: ⚠️ 節點 A 與節點 B 同時處理第 61~100 筆 → 重複執行（Duplicate Execution）
```

- **根本原因**：`claimQueuedRequests` 會在認領當下一次把整批紀錄設為 `PROCESSING` 並寫入同一組 `processing_started_at`。若單輪批次過大（例如離峰擴容至 500 Token 時一次拉 500 筆）或下游回應緩慢，排在批次後段的請求在尚未開始處理前，就可能因超過 `processing-timeout-seconds` 被 `ProcessFlowJob` 回收，進而遭到其他節點重複執行。

---

## 四、連帶系統風險整理

1. **重複執行風險（Duplicate Processing）**：Pull 消費單輪總耗時 > `processing-timeout-seconds` 時，會觸發超時回收導致同一筆請求被處理兩次以上。
2. **Misfire 連環滿載**：預設 `FIRE_ONCE_NOW` 會使超時任務在結束當下立刻重跑，完全沒有冷卻與緩衝空檔。
3. **Quartz 執行緒池飢餓（Thread Starvation）**：Quartz 預設工作執行緒數約為 10 條；若多個消費排程長期阻塞（如未設外部 HTTP Timeout），將耗盡執行緒池，連帶造成 `ProcessFlowJob` 無法準時補水。

---

## 五、防禦設計與最佳實踐建議

### 1. 設定安全耗時公式（必守原則）
規劃消費排程的批次量與超時設定時，應確保滿足以下不等式：

$$\text{單輪最大耗時} = \text{單輪認領筆數上限 (maxBatchSize)} \times \text{單筆外部呼叫最大 Timeout} \ll \text{processing-timeout-seconds}$$

- **範例**：若單筆外部 API Read Timeout 設為 `5` 秒、`processing-timeout-seconds` 設為 `300` 秒，則單輪最多拉取 `20` 筆（最壞耗時 `100` 秒），即可保留 `3` 倍安全餘裕，徹底避開誤回收。

### 2. 具體架構／程式改善項目

| 優先度 | 狀態 | 改善項目 | 對應位置與說明 |
| :---: | :---: | --- | --- |
| **高** | ✅ **已實作** | **調整 Quartz Misfire 策略為 `DoNothing`** | 已於 [JobConfigurationFactory.java](../../src/main/java/com/example/demo/infrastructure/quartz/factory/JobConfigurationFactory.java) 加上 `.withMisfireHandlingInstructionDoNothing()`，超時即略過錯過輪次、等待下個正常 Cron 觸發點 |
| **高** | ✅ **已實作** | **支援 `claimQueuedRequests(bucketName, maxBatchSize)`** | 已於 `TokenBucketCommandService` 新增指定單輪批次上限重載方法（供特殊重任務消費者選用），並新增 `flow-control.schedule.default-claim-batch-size`（預設 `50`，設為 `0` 則完全依桶內 Token 數）全域護欄 |
| **高** | 宿主實作 | **強制外部呼叫 Timeout 與業務冪等性** | 所有外部 HTTP／RPC 呼叫必設 Connect/Read Timeout，並對重播操作保留業務冪等鍵（Idempotency Key），確保即使發生極端超時回收也不產生重複入帳或重複建單 |
| **中** | 宿主實作 | **隔離維護與消費執行緒池** | 若宿主子專案有大量耗時消費任務，建議調高 `spring.quartz.properties.org.quartz.threadPool.threadCount`，或讓消費排程使用獨立的非同步 `Executor` 執行，避免影響 `ProcessFlowJob` 準點補水 |
| **低** | 維運建議 | **監控告警** | 監控單次排程耗時與 `queued_request` 狀態轉移次數（`PROCESSING` 回收次數與 `DEAD` 筆數），提早發現下游劣化或批次過大問題 |

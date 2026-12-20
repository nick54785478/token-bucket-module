# Token 扣減與補發分離設計說明

本文件說明本模組在分散式多節點環境下，**Token 扣減策略（單筆 vs 批次）**、**補水與消費嚴格分離架構**，以及**防超扣與防重複補發（Double-Refill）的雙重防護設計**。

---

## 一、Token 扣減策略：單筆原子扣減 vs 批次原子扣減

本模組依請求路徑區分兩種扣減模式，兩者皆直接於資料庫層以**條件原子更新（Atomic Conditional Update）**執行，避免讀改寫（Read-Modify-Write）遺失更新與負數超扣。

| 使用情境 | 扣減模式 | 入口方法 | 底層 SQL 語意 | 併發保護特性 |
| --- | --- | --- | --- | --- |
| **即時請求（AOP 攔截）** | **單筆扣減（每次扣 `1`）** | `FlowControlAspect` → `TokenBucketManagerPort.acquireToken(bucket)` | `UPDATE token_bucket SET token_count = token_count - 1 WHERE bucket_name = ? AND token_count >= 1` | 單條 SQL 原子生效，受影響筆數為 `1` 才放行；執行失敗時依 `refundOnException` 原子回補 `1`（受 `capacity` 上限保護，不異動 `last_refill_time`） |
| **排隊請求（Pull 拉取消費）** | **批次扣減（一次扣 `N`）** | `TokenBucketCommandService.claimQueuedRequests(bucket[, maxBatchSize])` → `acquireTokens(bucket, N)` | `UPDATE token_bucket SET token_count = token_count - :n WHERE bucket_name = ? AND token_count >= :n` | 單輪撈取上限為 `min(tokenCount, maxBatchSize)`（無參數版套用 `default-claim-batch-size`，設 `0` 則完全依 `tokenCount`）；若與即時流量競爭扣減失敗，自動降量重試並嚴格按實際扣得數裁切認領清單 |

### 批次扣減與即時流量競爭時的裁切流程

```mermaid
sequenceDiagram
    participant Pull as Pull 消費排程
    participant Cmd as TokenBucketCommandService
    participant DB as token_bucket / queued_request
    participant Live as 即時請求 (AOP)

    Pull->>Cmd: claimQueuedRequests("flow-control")
    Cmd->>DB: 查詢剩餘 Token = 10
    Cmd->>DB: 撈取最多 10 筆候選佇列（取得 6 筆）
    Note over Live,DB: 同一毫秒內，即時請求搶走 6 個 Token（剩餘 4 個）
    Live->>DB: UPDATE ... SET token_count = token_count - 1 (x6)
    Cmd->>DB: 嘗試原子扣 6 個 (WHERE token_count >= 6) -> 回傳 0
    Cmd->>DB: 重查剩餘 = 4，改嘗試原子扣 4 個 (WHERE token_count >= 4) -> 成功回傳 4
    Cmd->>DB: 僅將前 4 筆候選標記 PROCESSING（後 2 筆留在 PENDING）
    Cmd-->>Pull: 回傳實際認領的 4 筆
```

---

## 二、補 Token 與處理 Request 嚴格分離

為避免消費節點在無分散式鎖保護下順帶觸發補發造成競態，系統將「**維護（補水／超時回收）**」與「**消費（拉取／扣減／記帳）**」徹底拆分為兩條獨立路徑：

| 路徑 | 觸發者 | 呼叫方法 | 職責內容 | 是否持有分散式鎖 |
| --- | --- | --- | --- | :---: |
| **維護路徑（Refill & Recover）** | `ProcessFlowJob`（Per-Bucket 獨立排程） | `TokenBucketCommandService.maintainBucket(bucket)` | 1. 回收超時 `PROCESSING` 請求回 `PENDING`<br>2. 依 `refill_interval_minutes` 與 UTC 時鐘以 **CAS** 補發 Token | **是**（`lock:<bucketName>`） |
| 消費路徑（Pull Claim） | 子專案 Pull 消費排程（如 `SampleFlowConsumeJob`） | `TokenBucketCommandService.claimQueuedRequests(bucket[, maxBatchSize])` | 1. 檢查桶內現有剩餘 Token（**絕不順帶補水**）<br>2. 依 `min(tokenCount, maxBatchSize)` 以行級鎖撈取待處理請求<br>3. 原子批次扣減 Token 並標記 `PROCESSING` | **否**（靠 DB 行級鎖 + 原子扣減保證安全） |

### 嚴格分離的好處
1. **職責單一清晰**：`ProcessFlowJob` 專管配額供給與防卡死，消費排程專管消化積壓，互不耦合。
2. **杜絕隱性重複補發**：消費端高頻輪詢（例如每 5 秒或每 30 秒拉一次）不會在補發邊界時間點觸發寫入 `last_refill_time` 的競爭。
3. **縮短分散式鎖範圍**：分散式鎖僅出現在 Per-Bucket 維護排程的純 DB 短交易內，不影響即時請求與 Pull 消費吞吐量。

---

## 三、防重複補發（Double-Refill）雙重防護

即便在極端情境（例如節點 GC 暫停導致分散式鎖 TTL 提早過期、另一節點搶鎖同時進入 `fillTokensByInterval`），本模組仍透過兩層防護確保同一補發週期**嚴格僅補水一次**：

1. **第一層（節點互斥）：資料庫分散式鎖**
   - `ProcessFlowJob` 執行前必須搶佔 `distributed_lock`（`lock:<bucketName>`），兩階段獨立 `REQUIRES_NEW` 交易確保同一時間僅單一節點執行該桶維護。
2. **第二層（資料庫最終底線）：`last_refill_time` CAS 原子更新**
   - **初次補發**（`TokenBucketRepository.refillFirstTimeCas`）：
     ```sql
     UPDATE token_bucket
     SET token_count = CASE WHEN token_count + :amount > capacity THEN capacity ELSE token_count + :amount END,
         last_refill_time = :refillTime,
         version = COALESCE(version, 0) + 1
     WHERE bucket_name = :bucketName
       AND last_refill_time IS NULL
     ```
   - **週期補發**（`TokenBucketRepository.refillByIntervalCas`）：
     ```sql
     UPDATE token_bucket
     SET token_count = CASE WHEN token_count + :amount > capacity THEN capacity ELSE token_count + :amount END,
         last_refill_time = :refillTime,
         version = COALESCE(version, 0) + 1
     WHERE bucket_name = :bucketName
       AND last_refill_time = :expectedLastRefillTime
     ```
   - 若多執行緒／多節點同時通過時間間隔判斷並執行上述語句，資料庫只會讓**第一條**命中 `WHERE` 條件並推進 `last_refill_time`，其餘更新皆回傳 `0` 筆而安全略過。

---

## 四、自動化測試驗證對應

| 驗證目標 | 測試方法 | 測試位置 |
| --- | --- | --- |
| 30 執行緒高併發單筆原子扣減不超扣 | `shouldStrictlyLimitConcurrentTokenAcquisitionWithoutOverselling` | `FlowControlIntegrationTest` |
| 補發與 Pull 消費嚴格分離（未補水前 Pull 不偷偷補發） | `shouldSupportPullConsumptionWithClassTypeDeserializationAndDeadLetterIsolation` | `FlowControlIntegrationTest` |
| 10 執行緒併發呼叫 `fillTokensByInterval` 僅補發一次（CAS 防護） | `shouldRefillOnlyOnceUnderConcurrentCasCalls` | `FlowControlIntegrationTest` |
| 單輪 Pull 批次上限 `maxBatchSize` 分批認領與非法上限防呆 | `shouldCapClaimedRequestsByMaxBatchSizeAndRejectNonPositiveLimit` | `FlowControlIntegrationTest` |
| 例外自動回補 1 個 Token 且不異動 `last_refill_time` | `shouldCapTokensAtCapacityAndPreserveLastRefillTimeOnRestore`、`shouldRejectWhenConfiguredAndRefundTokenOnException` | `TokenBucketEntityTest`、`FlowControlIntegrationTest` |

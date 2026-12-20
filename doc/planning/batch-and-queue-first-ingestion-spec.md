# 程式化批次入隊、批次分流與高併發連線保護設計規格

> **文件狀態**：✅ 已實作並通過全量測試（對應 Backlog `[BL-04]`）  
> **適用架構**：`token-bucket-module`（無 Domain Layer、Pull 拉取消費模式、MSSQL / H2 雙模式）  
> **建立日期**：2026-12-20

---

## 一、背景與既有 AOP 設計的瓶頸

目前的宣告式攔截（`@FlowControl` + `FlowControlAspect`）適合**單筆、低～中併發、追求零侵入**的呼叫場景；但在「保護外部 API 批次推播」或「高併發湧入」情境下，若僅依賴 AOP 逐筆攔截，會遭遇三個真實的效能與連線池瓶頸：

1. **強迫逐筆操作，失去批次彈性**
   - 當微服務一次產出 500 筆待送外部 API 的資料，透過迴圈呼叫 `@FlowControl` 方法會觸發 **500 次單筆 `UPDATE token_bucket`**；若 Token 耗盡（例如僅有 10 顆），剩餘 490 筆還會觸發 **490 次獨立交易與單筆 `INSERT INTO queued_request`**。
2. **熱點列（Hot Row）鎖競爭與連線池放大效應**
   - 同一 `bucket_name` 在 `token_bucket` 表僅有 1 筆 Row；高併發請求同時搶鎖會迅速佔滿 HikariCP 連線池（預設 10 條）引發 `Connection is not available` 超時。
   - Token 耗盡走 `QUEUE` 時，每筆請求需經歷「1 次 `UPDATE`（失敗）+ 1 次 `INSERT`」，在最需要減壓的時刻反而加倍消耗 DB 連線。
3. **外層 `@Transactional` 長交易佔線陷阱**
   - 若呼叫 `@FlowControl` 的外層服務開了 `@Transactional`，取得 Token 放行並等待外部 HTTP API 回應（3～10 秒）期間，DB 連線將被持續佔用不放，極易拖垮微服務連線池。

---

## 二、三種限流接入模式決策矩陣（微服務移植選型指南）

為保留彈性，本模組將 `@FlowControl` 定位為**單筆便利語法糖**，並補齊**程式化批次入口**，供微服務依業務場景自由混用：

| 接入模式 | 入口方式 | 每次批次 DB 往返 | 是否碰 `token_bucket` 熱點列 | 適用場景 |
| --- | --- | --- | :---: | --- |
| **模式 A：宣告式單筆 AOP** | `@FlowControl`（`FlowControlAspect`） | 每筆 1 次 `UPDATE`（入隊再 +1 次 `INSERT`） | 是 | 單筆即時呼叫、低～中頻率、不想改業務程式碼 |
| **模式 B：程式化批次分流**<br>（Batch Acquire & Enqueue） | `TokenBucketCommandService.acquireAndEnqueueBatch(...)` | **1 次批次預扣 + 1 次 JDBC Batch `INSERT`**（500 筆從 ~1000 次降為 **2 次**） | 僅 1 次 | 一次有多筆待送資料（批次結算／匯入），希望「有配額的立刻送、超額的批次進佇列」 |
| **模式 C：純入隊削峰**<br>（Queue-First / Always-Queue） | `TokenBucketCommandService.enqueueRequestsBatch(...)` | **僅 1 次 JDBC Batch `INSERT`** | **否（完全不搶熱點列）** | **保護外部 API 首選**：不要求同步當場呼叫外部 API，所有資料先批次落盤，全權交由背景 Pull 排程依 `tokenCount` 平穩消化 |

---

## 三、運作流程設計（模式 B vs 模式 C）

### 1. 模式 B：批次分流（Batch Acquire & Enqueue）

```mermaid
sequenceDiagram
    participant Caller as 微服務業務邏輯（500 筆資料）
    participant Cmd as TokenBucketCommandService
    participant Bucket as TokenBucketManagerPort (DB)
    participant Queue as RequestQueueManagerPort (DB)

    Caller->>Cmd: acquireAndEnqueueBatch(bucket, system, type, items[500], maxRetries)
    Cmd->>Bucket: acquireTokens(bucket, 500)<br/>(1 次原子批次預扣，假設實際扣得 10 顆)
    Cmd->>Queue: enqueueRequestsBatch(後 490 筆)<br/>(1 次交易內 JDBC Batch INSERT)
    Cmd-->>Caller: 回傳 BatchFlowControlPartitionResult<br/>(acquiredItems = 前 10 筆, queuedCount = 490)
    Note over Caller: 脫離 DB 交易後，直接呼叫外部 API 處理前 10 筆<br/>（若單筆外部呼叫失敗可選擇退還 Token 或入隊）
```

### 2. 模式 C：純入隊削峰（Queue-First）

```mermaid
flowchart LR
    A["微服務業務邏輯<br/>（單筆或 500 筆批次）"] -->|"enqueueRequestsBatch(...)<br/>完全不搶 token_bucket 熱點列"| B["RequestQueueManagerPort<br/>(JDBC Batch INSERT)"]
    B --> C[("queued_request 表<br/>status = PENDING")]
    D["Pull 消費排程<br/>(依 token_bucket.token_count 拉取)"] -->|定時平穩消化| C
    D -->|受控速率呼叫| E["外部 API"]
```

---

## 四、預計分層元件與介面規劃（遵循 `AGENTS.md`）

### 1. 新增 DTO 與 Port 方法（Application Layer）
- **純應用層 DTO**（`application/shared/dto/bucket/BatchFlowControlPartitionResult.java`）：
  ```java
  public record BatchFlowControlPartitionResult<T>(
      List<T> acquiredItems,
      int queuedCount
  ) {}
  ```
- **Outbound Port 擴充**（`application/port/out/RequestQueueManagerPort.java`）：
  - 新增 `int enqueueRequestsBatch(List<CreateQueuedRequestCommand> commands);`
  - 內部驗證清單非空、過濾無效項目，單一交易內批次寫入並回傳實際入隊筆數。

### 2. 基礎設施層 JDBC Batch 優化（Infrastructure Layer）
- **Adapter 實作**（`infrastructure/adapter/RequestQueueManagerAdapter.java`）：
  - 實作 `enqueueRequestsBatch`：逐筆建立 `QueuedRequest` 實體（統一 UTC `Clock`），按合理分塊（chunk，如每 100 筆）呼叫 `requestQueueRepository.saveAll(entities)` 並 `flush()`。
  - **為何 MSSQL 可真正生效 JDBC Batching**：`QueuedRequest` 主鍵採用 `@GeneratedValue(strategy = GenerationType.UUID)`（由應用端直接生成 UUID，而非資料庫 `IDENTITY` 自增），因此 Hibernate 可完整啟用 JDBC Batch `INSERT` 而不會被迫退回逐筆執行。
- **JPA Batch 設定**（`application.properties`）：
  ```properties
  spring.jpa.properties.hibernate.jdbc.batch_size=50
  spring.jpa.properties.hibernate.order_inserts=true
  ```

### 3. 應用服務程式化批次入口（Application Service）
於 `application/service/TokenBucketCommandService.java` 新增兩支公開方法（依賴既有的 `PayloadSerializerPort` 自動完成每筆序列化與 `classType` 記錄，呼叫端無須自行處理 JSON）：

1. **`enqueueRequestsBatch(String bucketName, String system, String type, List<?> payloads, int maxRetries)`**（模式 C — Queue-First）
   - 不扣減 Token、不碰 `token_bucket` 熱點列。
   - 若 `payloads` 為空直接回傳 `0`；否則序列化每筆負載並以 `requestQueueManagerPort.enqueueRequestsBatch(...)` 一次寫入 `queued_request`。
2. **`acquireAndEnqueueBatch(String bucketName, String system, String type, List<T> payloads, int maxRetries)`**（模式 B — 批次分流）
   - 若 `runtimeSettings.enabled() == false`，直接回傳 `new BatchFlowControlPartitionResult<>(List.copyOf(payloads), 0)`（全數透傳放行）。
   - 否則呼叫 `tokenBucketManagerPort.acquireTokens(bucketName, payloads.size())` 取得實際扣得數量 `acquiredCount`：
     - 前 `acquiredCount` 筆放入 `acquiredItems` 立即回傳給呼叫端執行。
     - 剩餘 `payloads.subList(acquiredCount, payloads.size())` 序列化後呼叫 `enqueueRequestsBatch` 一次寫入佇列。
   - 若呼叫端在外部 API 執行階段失敗並欲退還配額，可直接使用既有的 `tokenBucketManagerPort.restoreTokens(bucketName, failedCount)`（或由 Service 提供 `restoreBucketTokens` 封裝）。

---

## 五、高併發防連線池耗盡實務準則

1. **嚴禁在 `@Transactional` 長交易內發起外部 API 呼叫**：
   - `@FlowControl` 應掛載於**無資料庫交易**的 Outbound Client／Adapter 方法，確保「扣 Token 短交易」立刻提交並歸還 DB 連線後，才執行耗時的外部 HTTP 呼叫。
   - 使用 `acquireAndEnqueueBatch` 時同理：先完成預扣與批次入隊並結束 DB 交易，再於交易外逐筆／並行呼叫外部 API 處理 `acquiredItems`。
2. **大批次優先選用 Queue-First（模式 C）或批次分流（模式 B）**：
   - 避免在 `for` 迴圈中逐筆呼叫 `@FlowControl` 方法造成 $O(N)$ 次交易與鎖爭搶。
3. **超高併發（數千 QPS）演進保留路徑**：
   - 因扣減已透過 `TokenBucketManagerPort` 抽象隔離，未來若單一熱點桶達到關聯式資料庫極限，僅需以 `RedisTokenBucketManagerAdapter`（Redis + Lua 腳本原子扣減）覆寫該 Bean，上層 `@FlowControl`、`TokenBucketCommandService` 與批次 API 皆無須改動。

---

## 六、驗收標準（Acceptance Criteria）

- [x] `enqueueRequestsBatch` 支援一次傳入多筆負載並於單一交易內批次寫入 `queued_request`（狀態皆為 `PENDING`、正確記錄 `classType` 與 JSON `content`），且完全不異動 `token_bucket` 的 `token_count`。
- [x] `acquireAndEnqueueBatch` 在桶內有 `K` 顆 Token、傳入 `N` 筆資料（`N > K`）時，嚴格回傳前 `K` 筆於 `acquiredItems`、剩餘 `N - K` 筆一次批次寫入 `queued_request`，且 `token_count` 歸零不超扣。
- [x] 當桶內 `token_count == 0` 時，`acquireAndEnqueueBatch` 回傳空 `acquiredItems` 並將全數 `N` 筆批次入隊；當 `token_count >= N` 時全數放行且不寫入佇列。
- [x] 當 `flow-control.enabled = false` 時，`acquireAndEnqueueBatch` 直接透傳全數資料且不扣 Token、不入隊。
- [x] 搭配 `Pull` 消費排程（`claimQueuedRequests`）可正確依嚴格 FIFO 順序拉取批次入隊之請求並以 `PayloadSerializerPort` 反序列化還原。
- [x] 補齊對應的單元測試與 H2 整合測試（含 Gherkin BDD 規格註解，`BatchFlowControlIntegrationTest`），並通過 `.\mvnw.cmd test` 與遞迴分層依賴檢查。

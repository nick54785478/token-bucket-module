# 開發者實作指南：註冊新令牌桶與接入限流機制

本指南說明如何在本模組（或已移植本模組的微服務）中，從零開始**註冊一個新的令牌桶、挑選最適合的限流接入模式、撰寫對應的 Pull 消費排程，並完成動態排程註冊與驗證**。

> **範例場景**：假設要為外部合作夥伴的訂單 API 建立專屬限流保護，令牌桶命名為 **`partner-order-api`**（上限 `50` 筆、每 `1` 分鐘補 `10` 筆）。

---

## 一、開始前先選對限流接入模式

不同業務對「同步即時性」與「高併發吞吐」需求不同，請先依下表決定要走哪條實作路徑：

| 場景 | 選用模式 | 需要建桶與維護排程？ | 需要寫 `PullConsumerJob` 嗎？ | 適用時機 |
| --- | --- | :---: | :---: | --- |
| **A. 外對內快速保護** | `@FlowControl(REJECT)` | 是 | **否**（超限直接回傳 `429`） | 同步 HTTP API 保護自身服務，超限直接拒絕重試 |
| **B. 單筆請求超限排隊** | `@FlowControl(QUEUE)` | 是 | **是** | 低～中併發單筆呼叫，有 Token 當場送、無 Token 進佇列由排程重送 |
| **C. 外部 API 純入隊削峰**<br>（**內對外首選**） | `enqueueRequestsBatch(...)`<br>（Queue-First） | 是 | **是** | 不需同步當場打外部 API，整批 JDBC Batch 落盤（完全不搶 `token_bucket` 熱點列），交由排程平穩外呼 |
| **D. 批次優先即時＋超額排隊** | `acquireAndEnqueueBatch(...)`<br>（批次分流） | 是 | **是** | 一次有數百筆資料，希望「有配額的立刻送、超額的一次批次入隊」 |

```mermaid
flowchart TD
    Start["要保護某個內部或外部呼叫"] --> Q1{"超限時需要排隊重送嗎？"}
    Q1 -->|"不需要（直接回 429）"| ModeA["模式 A：@FlowControl(REJECT)<br/>只需步驟 1 → 2 → 3A"]
    Q1 -->|"需要排隊消化"| Q2{"需要同步當場消耗 Token 立即執行嗎？"}
    Q2 -->|"不需要（最穩、防打爆首選）"| ModeC["模式 C：Queue-First (enqueueRequestsBatch)<br/>步驟 1 → 2 → 3B → 4"]
    Q2 -->|"需要"| Q3{"單筆呼叫還是大批次資料？"}
    Q3 -->|"單筆、低～中併發"| ModeB["模式 B：@FlowControl(QUEUE)<br/>步驟 1 → 2 → 3A → 4"]
    Q3 -->|"一次多筆批次"| ModeD["模式 D：批次分流 (acquireAndEnqueueBatch)<br/>步驟 1 → 2 → 3C → 4"]
```

---

## 二、逐步實作流程（共 5 步）

### 步驟 1：註冊令牌桶（寫入 `token_bucket` 表）

令牌桶的唯一真相來源為資料庫 `token_bucket` 表，可用 **管理 API** 或 **SQL／Flyway 腳本**二選一建立：

#### 方式 1：呼叫管理 API（免重啟立即生效）
```http
POST /flow-control/buckets
Content-Type: application/json

{
  "bucketName": "partner-order-api",
  "system": "PartnerOrderService",
  "initialTokens": 10,
  "capacity": 50,
  "refillIntervalMinutes": 1,
  "refillAmount": 10
}
```
> 成功回傳 `201 Created`；若同名桶已存在會回傳 `409 Conflict`。

#### 方式 2：正式環境部署 SQL / Flyway（MSSQL 冪等範本）
```sql
IF NOT EXISTS (SELECT 1 FROM dbo.token_bucket WHERE bucket_name = N'partner-order-api')
BEGIN
    INSERT INTO dbo.token_bucket
        (UUID, bucket_name, system, token_count, capacity, refill_interval_minutes, refill_amount, last_refill_time, version)
    VALUES
        (CONVERT(VARCHAR(36), NEWID()), N'partner-order-api', N'PartnerOrderService', 10, 50, 1, 10, NULL, 0);
END;
```

---

### 步驟 2：註冊單桶維護排程（`BUCKET_MAINTAIN`）

建桶後必須為該桶註冊一支維護排程（綁定 `ProcessFlowJob`），負責**定時補發 Token** 與**回收卡死超時的 `PROCESSING` 請求**。

```http
POST /flow-control/schedules
Content-Type: application/json

{
  "jobName": "process-flow-partner-order-api",
  "bucketName": "partner-order-api",
  "jobType": "BUCKET_MAINTAIN",
  "cronExpression": "0 0/1 * * * ?",
  "enabled": true,
  "description": "partner-order-api 每分鐘補水與超時請求回收"
}
```

- **同步機制**：呼叫 API 的節點會於交易 `afterCommit` 立即註冊至本地 Quartz 受管群組（`flow-control-managed`）；叢集內其他節點由 `ScheduleSyncJob`（預設每 30 秒）自動 Diff-Only 對齊，**無須重啟任何節點**。
- **節奏建議**：維護排程的 `cronExpression` 間隔建議 **小於或等於** `refillIntervalMinutes`（例如統一 `0 0/1 * * * ?`），之後若透過 `PATCH /flow-control/buckets/{bucketName}/config` 動態把補發間隔調成 3 分鐘或 5 分鐘，無須修改 Cron 即自動生效。

---

### 步驟 3：在業務程式碼接入限流入口（三選一）

先定義純資料 Payload DTO（建議使用 Java `record`，確保 Jackson 可雙向序列化）：

```java
public record PartnerOrderRequest(String orderNo, String targetUrl, String payload) {
}
```

#### 選項 3A：宣告式單筆 AOP（模式 A `REJECT` / 模式 B `QUEUE`）
直接在服務方法或 Outbound Client 方法掛上 `@FlowControl`（**注意：勿在外層包 `@Transactional`**）：

```java
@Service
@RequiredArgsConstructor
public class PartnerOrderService {

    private final PartnerApiClient partnerApiClient;

    // 模式 A（快速拒絕）：Token 不足直接拋出 FlowControlRejectedException（HTTP 429）
    @FlowControl(
            bucket = "partner-order-api",
            system = "PartnerOrderService",
            type = "create-order",
            overflowStrategy = OverflowStrategy.REJECT,
            refundOnException = true
    )
    public void createOrderStrict(PartnerOrderRequest request) {
        partnerApiClient.postOrder(request);
    }

    // 模式 B（超限入隊）：有 Token 立即送；無 Token 序列化寫入 queued_request（中止原方法回傳 null）
    @FlowControl(
            bucket = "partner-order-api",
            system = "PartnerOrderService",
            type = "create-order",
            overflowStrategy = OverflowStrategy.QUEUE,
            refundOnException = true,
            maxRetries = 3
    )
    public String createOrderQueued(PartnerOrderRequest request) {
        partnerApiClient.postOrder(request);
        return "SENT:" + request.orderNo();
    }
}
```

#### 選項 3B：純入隊削峰 Queue-First（模式 C — 保護外部 API 首選）
完全不觸碰 `token_bucket` 熱點列，透過 JDBC Batch 一次將整批請求寫入 `queued_request`：

```java
@Service
@RequiredArgsConstructor
public class PartnerOrderBatchService {

    public static final String BUCKET = "partner-order-api";

    private final TokenBucketCommandService tokenBucketCommandService;

    public int enqueueOrders(List<PartnerOrderRequest> orders) {
        return tokenBucketCommandService.enqueueRequestsBatch(
                BUCKET,
                "PartnerOrderService",
                "partner-order-dispatch",
                orders,
                3
        );
    }
}
```
> 內建完整參考實作可見 [SampleExternalApiApplicationService.java](../../src/main/java/com/example/demo/application/service/SampleExternalApiApplicationService.java)。

#### 選項 3C：程式化批次分流（模式 D — 有配額先送、超額批次入隊）
1 次原子預扣 Token + 1 次 JDBC Batch 入隊剩餘筆數，脫離 DB 交易後再呼叫外部 API：

```java
public void dispatchOrdersWithPartition(List<PartnerOrderRequest> orders) {
    BatchFlowControlPartitionResult<PartnerOrderRequest> partition =
            tokenBucketCommandService.acquireAndEnqueueBatch(
                    "partner-order-api",
                    "PartnerOrderService",
                    "partner-order-dispatch",
                    orders,
                    3
            );

    int failedCount = 0;
    for (PartnerOrderRequest order : partition.acquiredItems()) {
        try {
            partnerApiClient.postOrder(order);
        } catch (Exception ex) {
            failedCount++;
            // 可視需求退還配額，或改呼 enqueueRequestsBatch 寫回佇列重試
        }
    }
    if (failedCount > 0) {
        tokenBucketCommandService.restoreBucketTokens("partner-order-api", failedCount);
    }
}
```

---

### 步驟 4：實作並註冊 Pull 消費排程（模式 B / C / D 必填）

> 若僅使用 **模式 A（`OverflowStrategy.REJECT`）**，因無排隊資料，可**直接略過本步驟**前往步驟 5。

#### 4-1. 實作 `PullConsumerJob` 白名單元件
新增一支實作 [PullConsumerJob.java](../../src/main/java/com/example/demo/presentation/scheduler/PullConsumerJob.java) 的排程類別；Spring 啟動後會自動將其登錄至 `FlowScheduleSynchronizer` 的白名單清單（不需修改任何模組內部程式碼）：

```java
@Slf4j
@Component
@RequiredArgsConstructor
@DisallowConcurrentExecution
public class PartnerOrderConsumeJob implements PullConsumerJob {

    public static final String HANDLER_KEY = "partner-order-consume";

    private final TokenBucketCommandService tokenBucketCommandService;
    private final PayloadSerializerPort payloadSerializerPort;
    private final PartnerApiClient partnerApiClient;

    @Override
    public String getHandlerKey() {
        return HANDLER_KEY;
    }

    @Override
    public void execute(JobExecutionContext context) {
        JobDataMap dataMap = context.getMergedJobDataMap();
        String bucketName = dataMap != null ? dataMap.getString(ProcessFlowJob.JOB_DATA_BUCKET_NAME) : null;
        if (bucketName == null || bucketName.isBlank()) {
            return;
        }

        // 1. 短交易內依桶內現有 Token 與批次上限認領 PENDING 請求（嚴格 FIFO，絕不順帶補水）
        List<QueuedRequestGottenResult> claimed = tokenBucketCommandService.claimQueuedRequests(bucketName);

        // 2. 於 DB 交易外逐筆反序列化並呼叫外部 API，避免佔用連線池
        for (QueuedRequestGottenResult item : claimed) {
            try {
                PartnerOrderRequest request = payloadSerializerPort.deserialize(
                        item.content(), item.classType(), PartnerOrderRequest.class);
                partnerApiClient.postOrder(request);
                tokenBucketCommandService.markRequestDone(item.uuid());
            } catch (Exception ex) {
                log.error("[PartnerOrderConsumeJob] 外呼失敗 uuid={}", item.uuid(), ex);
                tokenBucketCommandService.markRequestFailed(item.uuid(), ex.getMessage());
            }
        }
    }
}
```
> 內建完整參考實作可見 [SampleExternalApiConsumeJob.java](../../src/main/java/com/example/demo/presentation/scheduler/SampleExternalApiConsumeJob.java)。

#### 4-2. 透過 API 註冊該 Pull 消費排程（`PULL_CONSUMER`）
將步驟 4-1 的 `HANDLER_KEY` 填入 `handlerKey` 欄位：

```http
POST /flow-control/schedules
Content-Type: application/json

{
  "jobName": "partner-order-consume",
  "bucketName": "partner-order-api",
  "jobType": "PULL_CONSUMER",
  "handlerKey": "partner-order-consume",
  "cronExpression": "0/15 * * * * ?",
  "enabled": true,
  "description": "每 15 秒依 partner-order-api 剩餘 Token 拉取佇列並呼叫合作夥伴訂單 API"
}
```

---

### 步驟 5：上線驗證與日常維運

1. **檢查桶水位與參數**：
   ```http
   GET /flow-control/monitor?bucket=partner-order-api
   ```
   確認回傳的 `tokenNum`、`capacity`、`refillIntervalMinutes`、`refillTokenNum`、`requestNum` 皆符合預期。
2. **檢查排程是否已同步註冊**：
   ```http
   GET /flow-control/schedules
   ```
   確認 `process-flow-partner-order-api`（`BUCKET_MAINTAIN`）與 `partner-order-consume`（`PULL_CONSUMER`）皆存在且 `enabled = true`。
3. **執行期動態調參（尖峰縮容／離峰擴容）**：
   ```http
   PATCH /flow-control/buckets/partner-order-api/config
   Content-Type: application/json

   {
     "capacity": 20,
     "refillIntervalMinutes": 2,
     "refillAmount": 5,
     "clampCurrentTokens": true,
     "resetRefillWindow": true
   }
   ```
4. **暫停／恢復排程或下線整個桶**：
   - 暫停補水或消費：`PATCH /flow-control/schedules/{jobName}` 帶 `{"enabled": false}`。
   - 下線整個令牌桶：`DELETE /flow-control/buckets/partner-order-api`（會自動連動刪除 `flow_control_schedule` 關聯排程與 Quartz 任務）。

---

## 三、實作防踩坑檢查清單（必讀）

1. **嚴禁在 `@Transactional` 長交易內發起外部 API 呼叫**：
   - 無論使用 `@FlowControl`、`acquireAndEnqueueBatch` 或 `PullConsumerJob`，都必須讓 DB 扣減／認領短交易先行提交歸還連線，再發起耗時的外部 HTTP／RPC 呼叫，避免耗盡 HikariCP 連線池。
2. **`bucketName` 三處必須完全一致**：
   - `token_bucket.bucket_name`、`flow_control_schedule.bucket_name`、業務程式碼中的 `bucket` 參數拼字與大小寫必須完全相符。
3. **Payload DTO 必須可被 JSON 雙向序列化**：
   - 建議使用純資料 Java `record` 或帶無參數建構子的 POJO；勿將 `HttpServletRequest`、`InputStream` 等不可序列化物件傳入 `@FlowControl` 或 `enqueueRequestsBatch`。
4. **Pull 消費排程須遵守安全耗時公式並具業務冪等性**：
   - 確保 $\text{單輪認領上限 (maxBatchSize)} \times \text{單筆外部 API Timeout} \ll \text{processing-timeout-seconds}$（預設 `300` 秒），並對外部呼叫攜帶業務冪等鍵（Idempotency Key），詳見 [schedule-overrun-and-concurrency-analysis.md](../architecture/schedule-overrun-and-concurrency-analysis.md)。
5. **區分「停用排程」與「關閉限流」**：
   - 將 `flow_control_schedule.enabled` 設為 `false` 只會停止補水或停止消化，**不會關閉 `@FlowControl` 攔截**（水位耗盡後新請求會全部排隊或回 429，適合緊急止血）。

---

## 四、延伸閱讀

- 排程分類與協作關係：[schedule-architecture-and-collaboration.md](../architecture/schedule-architecture-and-collaboration.md)
- 外部 API 純入隊削峰實測範例：[external-api-queue-first-test-guide.md](../testing/external-api-queue-first-test-guide.md)
- 動態調參設計與尖峰／離峰策略：[dynamic-bucket-tuning-spec.md](../planning/dynamic-bucket-tuning-spec.md)

# 外部 API 純入隊削峰（Queue-First）測試指南與排程註冊手冊

本文件說明如何使用示範外部 API 應用服務（`SampleExternalApiApplicationService`）與對應 Pull 消費排程（`SampleExternalApiConsumeJob`），完成**「動態建桶 → 動態註冊補水／消費雙排程 → 批次純入隊削峰（不搶佔 `token_bucket`）→ 依水位嚴格 FIFO 模擬外呼」**的完整測試流程。

> **啟用前提**：於 `application.properties`（或環境變數）設定：
> - `flow-control.admin.enabled=true`（啟用 `/flow-control/buckets/**` 與 `/flow-control/schedules/**` 管理 API）
> - `flow-control.sample.enabled=true`（啟用示範外部 API 服務、Pull 消費白名單與 `/sample/flow-control/external-api/**` 測試端點）
>
> **互動文件入口**：啟動後可透過 Swagger UI `http://localhost:8080/swagger-ui.html` 直接測試。

---

## 一、參與元件與資料流

```mermaid
flowchart LR
    Client["呼叫端 / 批次任務"] -->|"1. POST /sample/flow-control/external-api/batch-enqueue"| Ctrl["SampleFlowControlController"]
    Ctrl -->|"2. submitBatchQueueFirst"| AppSvc["SampleExternalApiApplicationService"]
    AppSvc -->|"3. enqueueRequestsBatch (JDBC Batch)"| Queue[("queued_request\n(不碰 token_bucket)")]
    Maintain["ProcessFlowJob\n(BUCKET_MAINTAIN)"] -->|"定時補水 + 超時回收"| Bucket[("token_bucket\nexternal-api-sample")]
    Consumer["SampleExternalApiConsumeJob\n(PULL_CONSUMER)"] -->|"4. claimQueuedRequests\n(依現有 Token 拉取 FIFO)"| Bucket
    Consumer -->|"撈取並鎖定 PENDING"| Queue
    Consumer -->|"5. callMockExternalApi\n(System.out.println)"| MockExt["模擬外部 API\n(Console + 歷程清單)"]
```

| 元件 | 檔案位置 | 角色與職責 |
| --- | --- | --- |
| `SampleExternalApiRequest` | [SampleExternalApiRequest.java](../../src/main/java/com/example/demo/application/shared/dto/sample/SampleExternalApiRequest.java) | 外部 API 測試請求載體（`requestId`、`targetUrl`、`payload`） |
| `SampleExternalApiApplicationService` | [SampleExternalApiApplicationService.java](../../src/main/java/com/example/demo/application/service/SampleExternalApiApplicationService.java) | 呼叫 `enqueueRequestsBatch` 執行純入隊削峰；提供 `callMockExternalApi` 以 `System.out.println` 模擬外呼並記錄歷程 |
| `SampleExternalApiConsumeJob` | [SampleExternalApiConsumeJob.java](../../src/main/java/com/example/demo/presentation/scheduler/SampleExternalApiConsumeJob.java) | 實作 `PullConsumerJob`，白名單鍵值 `handlerKey = sample-external-api-consume`；依 `external-api-sample` 剩餘 Token 拉取並依 FIFO 呼叫外呼方法 |
| `SampleFlowControlController` | [SampleFlowControlController.java](../../src/main/java/com/example/demo/presentation/rest/SampleFlowControlController.java) | 提供批次純入隊、手動觸發消費、查詢與清空模擬外呼歷程端點 |

---

## 二、測試端點一覽

| 方法與路徑 | 用途 | 關鍵回應 |
| --- | --- | --- |
| `POST /flow-control/buckets` | 註冊建立 `external-api-sample` 令牌桶 | `201 Created` / `409 Conflict` |
| `POST /flow-control/schedules` | 註冊 `BUCKET_MAINTAIN` 與 `PULL_CONSUMER` 動態排程並立即同步至 Quartz | `201 Created` / `400` / `404` / `409` |
| `GET /flow-control/schedules` | 檢視目前資料庫中已註冊之動態排程清單 | `200 OK` |
| `POST /sample/flow-control/external-api/batch-enqueue` | 純入隊削峰批次送件（JDBC Batch 入隊，不扣減 `token_bucket`） | `202 Accepted` |
| `POST /sample/flow-control/external-api/consume-now` | 手動立即觸發一輪 `SampleExternalApiConsumeJob` 拉取消化 | `200 OK` |
| `POST /flow-control/buckets/external-api-sample/refill` | 手動補發 Token（加速測試下一輪消費） | `200 OK` |
| `GET /sample/flow-control/external-api/logs` | 檢視模擬外呼（`System.out.println`）的執行紀錄與 FIFO 順序 | `200 OK` |
| `DELETE /sample/flow-control/external-api/logs` | 清空模擬外呼記憶體歷程 | `200 OK` |
| `DELETE /flow-control/buckets/external-api-sample` | 刪除測試用令牌桶，並自動連動清理關聯動態排程與 Quartz Job | `200 OK` |

---

## 三、端對端操作步驟與 API Request / Response

> 以下假設服務啟動於 `http://localhost:8080`。

### 步驟 1：建立外部 API 專用令牌桶

- **API**：`POST /flow-control/buckets`
- **說明**：建立 `external-api-sample` 令牌桶，初始配置 `3` 枚 Token、上限 `50` 枚、每 `1` 分鐘自動補發 `10` 枚。

**Request**
```bash
curl -i -X POST http://localhost:8080/flow-control/buckets \
  -H "Content-Type: application/json" \
  -d '{
    "bucketName": "external-api-sample",
    "system": "ExternalPartnerApi",
    "initialTokens": 3,
    "capacity": 50,
    "refillIntervalMinutes": 1,
    "refillAmount": 10
  }'
```

**Response (`201 Created`)**
```json
{
  "code": "201",
  "message": "建立成功",
  "data": {
    "bucketName": "external-api-sample",
    "system": "ExternalPartnerApi",
    "tokenCount": 3,
    "capacity": 50,
    "refillIntervalMinutes": 1,
    "refillAmount": 10,
    "lastRefillTime": null
  }
}
```

---

### 步驟 2：註冊維護排程（定時補水與超時回收）

- **API**：`POST /flow-control/schedules`
- **說明**：`jobType = BUCKET_MAINTAIN`，綁定 `ProcessFlowJob`，每分鐘對 `external-api-sample` 補水與回收超時 `PROCESSING` 請求。交易提交後（`afterCommit`）即刻同步至本機 Quartz `flow-control-managed` 群組；其他節點由 `ScheduleSyncJob` 每 30 秒自動對齊。

**Request**
```bash
curl -i -X POST http://localhost:8080/flow-control/schedules \
  -H "Content-Type: application/json" \
  -d '{
    "jobName": "process-flow-external-api-sample",
    "bucketName": "external-api-sample",
    "jobType": "BUCKET_MAINTAIN",
    "cronExpression": "0 0/1 * * * ?",
    "enabled": true,
    "description": "外部 API 示範桶每分鐘補水與超時請求回收"
  }'
```

**Response (`201 Created`)**
```json
{
  "code": "201",
  "message": "建立成功",
  "data": {
    "jobName": "process-flow-external-api-sample",
    "bucketName": "external-api-sample",
    "jobType": "BUCKET_MAINTAIN",
    "handlerKey": null,
    "cronExpression": "0 0/1 * * * ?",
    "enabled": true,
    "description": "外部 API 示範桶每分鐘補水與超時請求回收",
    "createdAt": "2026-12-20 04:15:30",
    "updatedAt": "2026-12-20 04:15:30"
  }
}
```

---

### 步驟 3：註冊 Pull 消費排程（依水位平穩呼叫外部 API）

- **API**：`POST /flow-control/schedules`
- **說明**：`jobType = PULL_CONSUMER`，並指定白名單 `handlerKey = "sample-external-api-consume"`（對應 `SampleExternalApiConsumeJob`），每 15 秒依桶內可用 Token 數拉取佇列並模擬呼叫外部 API。

> **Cron 安全護欄提醒**：系統預設 `min-schedule-interval-seconds = 10`，若設定間隔小於 10 秒的 Cron（例如每秒執行）會被拒絕並回傳 `400 Bad Request`。

**Request**
```bash
curl -i -X POST http://localhost:8080/flow-control/schedules \
  -H "Content-Type: application/json" \
  -d '{
    "jobName": "sample-external-api-consume",
    "bucketName": "external-api-sample",
    "jobType": "PULL_CONSUMER",
    "handlerKey": "sample-external-api-consume",
    "cronExpression": "0/15 * * * * ?",
    "enabled": true,
    "description": "每 15 秒依 external-api-sample 剩餘 Token 拉取佇列並模擬呼叫外部 API"
  }'
```

**Response (`201 Created`)**
```json
{
  "code": "201",
  "message": "建立成功",
  "data": {
    "jobName": "sample-external-api-consume",
    "bucketName": "external-api-sample",
    "jobType": "PULL_CONSUMER",
    "handlerKey": "sample-external-api-consume",
    "cronExpression": "0/15 * * * * ?",
    "enabled": true,
    "description": "每 15 秒依 external-api-sample 剩餘 Token 拉取佇列並模擬呼叫外部 API",
    "createdAt": "2026-12-20 04:15:31",
    "updatedAt": "2026-12-20 04:15:31"
  }
}
```

---

### 步驟 4：送出「純入隊削峰（Queue-First）」批次請求

- **API**：`POST /sample/flow-control/external-api/batch-enqueue`
- **驗證重點**：
  1. 一次送入 5 筆請求，應立即回傳 `202 Accepted` 且 `queuedCount = 5`。
  2. **`remainingTokens` 應維持原本的 `3`**，證明 Queue-First 模式僅執行 JDBC Batch 寫入 `queued_request`，完全不碰觸 `token_bucket` 熱點列。

**Request**
```bash
curl -i -X POST http://localhost:8080/sample/flow-control/external-api/batch-enqueue \
  -H "Content-Type: application/json" \
  -d '[
    { "requestId": "EXT-1", "targetUrl": "https://api.partner.example/v1/orders", "payload": "order-1" },
    { "requestId": "EXT-2", "targetUrl": "https://api.partner.example/v1/orders", "payload": "order-2" },
    { "requestId": "EXT-3", "targetUrl": "https://api.partner.example/v1/orders", "payload": "order-3" },
    { "requestId": "EXT-4", "targetUrl": "https://api.partner.example/v1/orders", "payload": "order-4" },
    { "requestId": "EXT-5", "targetUrl": "https://api.partner.example/v1/orders", "payload": "order-5" }
  ]'
```

**Response (`202 Accepted`)**
```json
{
  "status": "BATCH_QUEUED",
  "bucket": "external-api-sample",
  "queuedCount": 5,
  "remainingTokens": 3
}
```

---

### 步驟 5：觸發第 1 輪 Pull 消費（觀察依 Token 水位平穩放行）

可靜待 15 秒由 `sample-external-api-consume` 排程自動觸發，或直接呼叫手動觸發端點即時驗證：

**Request**
```bash
curl -i -X POST http://localhost:8080/sample/flow-control/external-api/consume-now
```

**Response (`200 OK`)**
```json
{
  "status": "CONSUMED",
  "bucket": "external-api-sample",
  "processedCount": 3,
  "remainingTokens": 0
}
```
- 此時應用程式 Console 應同步印出前 3 筆 Mock 外呼輸出：
  ```text
  [MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-1 | payload=order-1
  [MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-2 | payload=order-2
  [MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-3 | payload=order-3
  ```
- 監控查詢 `GET /flow-control/monitor?bucket=external-api-sample` 可見 `tokenNum = 0`、`requestNum = 2`（尚餘 `EXT-4`、`EXT-5` 等待補水）。

---

### 步驟 6：補發 Token 並消化剩餘佇列

可等待 `process-flow-external-api-sample` 整分自動補發 10 枚 Token，或手動補發 5 枚後再觸發第 2 輪消化：

**Request**
```bash
# 手動補發 5 枚 Token
curl -i -X POST http://localhost:8080/flow-control/buckets/external-api-sample/refill \
  -H "Content-Type: application/json" \
  -d '{"amount": 5}'

# 第 2 輪拉取消化
curl -i -X POST http://localhost:8080/sample/flow-control/external-api/consume-now
```

**第 2 輪 `consume-now` Response (`200 OK`)**
```json
{
  "status": "CONSUMED",
  "bucket": "external-api-sample",
  "processedCount": 2,
  "remainingTokens": 3
}
```

---

### 步驟 7：檢視模擬外呼歷程（驗證嚴格 FIFO 順序）

**Request**
```bash
curl -i http://localhost:8080/sample/flow-control/external-api/logs
```

**Response (`200 OK`)**
```json
{
  "count": 5,
  "logs": [
    "[MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-1 | payload=order-1",
    "[MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-2 | payload=order-2",
    "[MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-3 | payload=order-3",
    "[MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-4 | payload=order-4",
    "[MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-5 | payload=order-5"
  ]
}
```

---

### 步驟 8：重置歷程或清理測試環境

```bash
# 清空記憶體模擬外呼紀錄
curl -i -X DELETE http://localhost:8080/sample/flow-control/external-api/logs

# 刪除測試桶（自動連動清理 flow_control_schedule 關聯排程與 Quartz 受管 Job）
curl -i -X DELETE http://localhost:8080/flow-control/buckets/external-api-sample
```

---

## 四、常見錯誤與護欄回應對照

| 情境 | HTTP 狀態 | 原因與處理方式 |
| --- | :---: | --- |
| 尚未建桶即先註冊排程 | `404` | `flow_control_schedule.bucketName` 必須先存在於 `token_bucket` 表，請先完成步驟 1 |
| `PULL_CONSUMER` 未填 `handlerKey` 或填寫非白名單值 | `400` | 請填入已實作 `PullConsumerJob` 之鍵值 `sample-external-api-consume`（並確認 `flow-control.sample.enabled=true`） |
| Cron 語法錯誤或觸發間隔小於 `10` 秒 | `400` | 請調整 Cron 間隔至 `>= min-schedule-interval-seconds` |
| 重複建立相同 `bucketName` 或 `jobName` | `409` | 該名稱已註冊，請改用 `PATCH` 更新設定或先 `DELETE` 後重建 |

---

## 五、對應自動化測試

本手冊完整情境已收錄於 Gherkin BDD 整合測試（無需外掛 MSSQL，直接於 H2 隔離環境驗證）：
- **測試類別**：[SampleFlowControlApiTest.java](../../src/test/java/com/example/demo/SampleFlowControlApiTest.java)
- **測試方法**：`shouldRegisterExternalApiSchedulesBatchEnqueueQueueFirstAndConsumeInFifoOrder`
- **單支執行指令**：
  ```bash
  .\mvnw.cmd test -Dtest=SampleFlowControlApiTest
  ```

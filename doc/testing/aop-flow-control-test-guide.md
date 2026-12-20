# 單筆 `@FlowControl` AOP 限流測試指南（TC-01 ~ TC-06）

本文件針對單一中性示範令牌桶 `flow-control` 與 `@FlowControl` AOP 攔截流程，提供可直接執行的 `curl` 端對端驗證腳本。

> **前置條件**：確認已啟用 `flow-control.sample.enabled=true` 與 `flow-control.admin.enabled=true`，且本機服務啟動於 `http://localhost:8080`（其他預設排程與 API 總覽見 [測試與驗證總入口](README.md)）。

---

## TC-01：註冊令牌桶、正常放行與 Token 耗盡入隊

- **目的**：驗證於 DB 註冊令牌桶後，Token 足夠時立即執行、耗盡時寫入 `queued_request` 且**絕不執行原方法**。
- **前置步驟**（若 DB 尚未建立 `flow-control` 桶，先透過管理 API 註冊；再重置水位為 1 個 Token 並清空歷程）：
  ```bash
  # 步驟 0：註冊 flow-control 令牌桶至 DB（若已存在回傳 409 可略過）
  curl -X POST http://localhost:8080/flow-control/buckets \
    -H "Content-Type: application/json" \
    -d '{"bucketName":"flow-control","system":"FlowControlService","initialTokens":1,"capacity":100,"refillIntervalMinutes":1,"refillAmount":10}'

  curl -X DELETE http://localhost:8080/sample/flow-control/logs
  curl -X POST http://localhost:8080/flow-control/buckets/flow-control/clear
  curl -X POST http://localhost:8080/flow-control/buckets/flow-control/refill -H "Content-Type: application/json" -d '{"amount":1}'
  ```
- **執行步驟**：
  ```bash
  # 第 1 筆：預期 200 EXECUTED，remainingTokens = 0
  curl -i -X POST http://localhost:8080/sample/flow-control/requests \
    -H "Content-Type: application/json" \
    -d '{"requestId":"REQ-001","name":"first","description":"should pass","simulateFailure":false}'

  # 第 2 筆：預期 202 QUEUED，請求寫入佇列不立即執行
  curl -i -X POST http://localhost:8080/sample/flow-control/requests \
    -H "Content-Type: application/json" \
    -d '{"requestId":"REQ-002","name":"second","description":"should queue","simulateFailure":false}'
  ```
- **預期驗證點**：
  - `GET /flow-control/monitor?bucket=flow-control` 回傳 `tokenNum = 0`、`requestNum = 1`，明細含 `REQ-002` 且 `status = PENDING`。
  - `GET /sample/flow-control/logs` 僅有 1 筆 `[DIRECT-OK] ... requestId=REQ-001`（確認 `REQ-002` 未被提前執行）。

---

## TC-02：Pull 消費排程自動／手動拉取並反序列化還原重播

- **目的**：驗證 `SampleFlowConsumeJob` 補發後能依配額認領 `PROCESSING`、透過 `classType` 還原 `SampleFlowPayload` 執行並標記 `DONE`。
- **執行步驟**（接續 TC-01，或靜待 1 分鐘自動補水 + 30 秒自動 Pull）：
  ```bash
  # 手動補發 2 個 Token
  curl -X POST http://localhost:8080/flow-control/buckets/flow-control/refill -H "Content-Type: application/json" -d '{"amount":2}'

  # 立即觸發一次 Pull 消費排程（也可不手動呼叫，靜待每 30 秒自動觸發）
  curl -X POST http://localhost:8080/sample/flow-control/consume-now
  ```
- **預期驗證點**：
  - `consume-now` 回傳 `processedCount = 1`、`remainingTokens = 1`。
  - `GET /flow-control/monitor?bucket=flow-control` 回傳 `requestNum = 0`。
  - `GET /sample/flow-control/logs` 新增 1 筆 `[REPLAY-OK] ... requestId=REQ-002`。

---

## TC-03：放行後執行異常自動回補 Token（`refundOnException = true`）

- **目的**：驗證放行後目標方法拋出例外時，已扣除的 Token 會自動退回桶內，且原始例外正常向外回報。
- **執行步驟**：
  ```bash
  curl -X POST http://localhost:8080/flow-control/buckets/flow-control/clear
  curl -X POST http://localhost:8080/flow-control/buckets/flow-control/refill -H "Content-Type: application/json" -d '{"amount":1}'

  # 送入 simulateFailure=true 觸發例外
  curl -i -X POST http://localhost:8080/sample/flow-control/requests \
    -H "Content-Type: application/json" \
    -d '{"requestId":"REQ-FAIL","name":"broken","description":"trigger refund","simulateFailure":true}'

  # 查詢剩餘 Token
  curl "http://localhost:8080/flow-control/monitor?bucket=flow-control"
  ```
- **預期驗證點**：
  - API 回傳 HTTP `500`（原例外未被吞掉）。
  - 監控回傳 `tokenNum = 1`（確認扣除的 1 個 Token 已自動回補）。

---

## TC-04：有毒請求重試達上限自動隔離為 `DEAD`

- **目的**：驗證排隊請求連續重播失敗達 `maxRetries = 3` 後轉為 `DEAD`，不再消耗 Token。
- **執行步驟**：
  ```bash
  # 1. 清空 Token，讓 simulateFailure=true 的請求直接進入佇列
  curl -X POST http://localhost:8080/flow-control/buckets/flow-control/clear
  curl -X POST http://localhost:8080/sample/flow-control/requests \
    -H "Content-Type: application/json" \
    -d '{"requestId":"REQ-POISON","name":"poison","description":"always fail","simulateFailure":true}'

  # 2. 補發 5 個 Token，連續觸發 4 次 consume-now
  curl -X POST http://localhost:8080/flow-control/buckets/flow-control/refill -H "Content-Type: application/json" -d '{"amount":5}'
  curl -X POST http://localhost:8080/sample/flow-control/consume-now
  curl -X POST http://localhost:8080/sample/flow-control/consume-now
  curl -X POST http://localhost:8080/sample/flow-control/consume-now
  curl -X POST http://localhost:8080/sample/flow-control/consume-now
  ```
- **預期驗證點**：
  - 前 3 次 `consume-now` 皆回傳 `processedCount = 1`（`status` 依序為 `ERROR(1)` → `ERROR(2)` → `DEAD(3)`），消耗 3 個 Token。
  - 第 4 次 `consume-now` 回傳 `processedCount = 0`、`remainingTokens = 2`（確認 `DEAD` 請求已被隔離，不再消耗剩餘 Token）。

---

## TC-05：定時維護排程自動補水驗證

- **目的**：驗證啟動後 `process-flow-flow-control` 每分鐘自動補發 10 個 Token 且不超過 `capacity`。
- **執行步驟**：
  ```bash
  curl -X POST http://localhost:8080/flow-control/buckets/flow-control/clear
  # 等待約 1 分鐘（整點觸發 process-flow-flow-control）後查詢
  curl "http://localhost:8080/flow-control/monitor?bucket=flow-control"
  ```
- **預期驗證點**：
  - `tokenNum` 增加為 `10`，且 `lastAddedTimePoint` / `addingTimepoint` 顯示 24 小時制 UTC 時間。

---

## TC-06：監控 API 邊界與查無桶回應（`404` / `400`）

- **執行步驟**：
  ```bash
  curl -i "http://localhost:8080/flow-control/monitor?bucket=not-exist"
  curl -i "http://localhost:8080/flow-control/monitor?bucket="
  ```
- **預期驗證點**：
  - `not-exist` 回傳 HTTP `404`（`code = "404"`）。
  - 空白 `bucket` 回傳 HTTP `400`（`code = "400"`）。

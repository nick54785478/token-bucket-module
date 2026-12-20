# 流量控制模組 — 測試與驗證總入口

本目錄集中整理本模組的測試環境開關、預設排程總覽、手動驗證手冊與自動化測試清單。

> **啟用狀態**：本模組預設 `application.properties` 已開啟 `flow-control.admin.enabled=true` 與 `flow-control.sample.enabled=true`（啟動即可於 Swagger UI 見到全部 **5 組有序 Tag / 19 支端點**；移植至正式微服務時可將 `sample.enabled` 設為 `false`，並由宿主專案／Gateway 控管管理端點權限）。  
> **互動文件入口**：啟動後可直接開啟 Swagger UI：`http://localhost:8080/swagger-ui.html`（OpenAPI JSON：`http://localhost:8080/v3/api-docs`）。

---

## 一、測試手冊導覽

| 測試文件 | 適用情境 |
| --- | --- |
| [單筆 `@FlowControl` AOP 限流測試指南](aop-flow-control-test-guide.md) | 驗證 `@FlowControl` 放行、入隊（`202`）、Pull 重播、異常自動回補、`DEAD` 死信隔離、定時補水與監控邊界（`TC-01` ~ `TC-06`） |
| [外部 API 純入隊削峰測試指南](external-api-queue-first-test-guide.md) | 驗證動態建桶、註冊 `BUCKET_MAINTAIN` + `PULL_CONSUMER` 雙排程、Queue-First 批次入隊（不碰 `token_bucket`）與 FIFO 模擬外呼 |
| [自動化測試套件說明](automated-test-suite.md) | 免外掛 MSSQL，於 H2 隔離環境執行全套／單檔自動化測試（40 支 Gherkin BDD 測試案例） |

---

## 二、預設排程總覽

令牌桶與排程定義統一由資料庫（`token_bucket` 與 `flow_control_schedule`）管理：
- **本機 H2（`--spring.profiles.active=local`）**：啟動時自動執行 [init-sample-h2.sql](../../src/main/resources/sql/init-sample-h2.sql)，建立 `flow-control` 桶與預設維護／示範 Pull 排程，就緒後由 `ScheduleJobRegistrar` 立即對齊至 Quartz。
- **MSSQL 環境**：執行 `schema-mssql.sql` 後，可視需要匯入 [init-sample-mssql.sql](../../src/main/resources/sql/init-sample-mssql.sql) 或改由管理 API 動態建立。

| 排程 JobKey | 群組 | 預設 Cron | 對應類別 | 職責說明 |
| --- | --- | --- | --- | --- |
| `clean-expired-locks` | `flow-control` | `0 15 * * * ?` | `CleanExpiredLocksJob` | 清理過期超過 2 小時的 `distributed_lock` 殘留紀錄 |
| `schedule-sync` | `flow-control` | `0/30 * * * * ?` | `ScheduleSyncJob` | 無分散式鎖定期讀取 `flow_control_schedule`，對受管群組執行 Diff-Only 同步 |
| `process-flow-flow-control` | `flow-control-managed` | `0 0/1 * * * ?` | `ProcessFlowJob` | 搶鎖 → 回收超時 `PROCESSING` 請求 → 依 DB 設定補發 Token |
| `sample-flow-consume` | `flow-control-managed` | `0/30 * * * * ?` | `SampleFlowConsumeJob` | AOP 單筆示範 Pull 排程（白名單 `handlerKey = sample-flow-consume`） |
| `sample-external-api-consume` | `flow-control-managed` | 透過 API 註冊 | `SampleExternalApiConsumeJob` | 外部 API 純入隊削峰示範 Pull 排程（白名單 `handlerKey = sample-external-api-consume`） |

---

## 三、管理與測試用 REST API 速查

| 分類 | 方法與路徑 | 用途 |
| --- | --- | --- |
| **令牌桶管理** | `GET / POST / DELETE /flow-control/buckets` | 查詢、註冊建立（`201`/`409`）與刪除令牌桶（連動清理排程） |
| **令牌桶管理** | `PATCH /flow-control/buckets/{bucketName}/config` | 動態調整容量、補發間隔與補發量（硬／軟縮容） |
| **令牌桶管理** | `POST /flow-control/buckets/{bucketName}/refill` / `clear` | 手動補發 Token 或清空水位（快速重現排隊情境） |
| **動態排程管理** | `GET / POST / PATCH / DELETE /flow-control/schedules` | 動態排程 CRUD、啟停與 `POST /sync-now` 立即對齊 |
| **即時監控** | `GET /flow-control/monitor?bucket={bucketName}` | 查詢剩餘 Token、容量上限（`capacity`）、補發間隔（`refillIntervalMinutes`）、24h UTC 補發時點與排隊明細 |
| **AOP 單筆示範** | `POST /sample/flow-control/requests` / `consume-now` / `GET,DELETE /logs` | 測試 `@FlowControl` 放行、入隊、異常回補與 Pull 重播 |
| **外部 API 削峰示範** | `POST /sample/flow-control/external-api/batch-enqueue` / `consume-now` / `GET,DELETE /logs` | 測試 Queue-First 批次純入隊與 Mock `System.out.println` 外呼 |

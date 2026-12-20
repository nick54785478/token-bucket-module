# 自動化測試套件說明

本模組全部測試皆採 H2 記憶體隔離環境（`application-test.properties`）與 Gherkin BDD 規格註解撰寫，無需啟動本機 MSSQL 即可於專案根目錄一鍵驗證。

---

## 一、執行指令

```bash
# Linux / macOS：執行全套測試（共 9 類 / 41 支測試）
./mvnw clean test

# Windows PowerShell：執行全套測試
.\mvnw.cmd clean test

# 僅執行單一測試類別（範例）
.\mvnw.cmd test -Dtest=SampleFlowControlApiTest
.\mvnw.cmd test -Dtest=BatchFlowControlIntegrationTest
.\mvnw.cmd test -Dtest=FlowScheduleSyncAndAdminApiTest
```

---

## 二、測試類別覆蓋矩陣（共 41 支）

| 測試類別 | 測試數 | 涵蓋情境 |
| --- | :---: | --- |
| `TokenBucketModuleApplicationTests` | 1 | Spring Boot 自動裝配上下文啟動驗證 |
| `TokenBucketEntityTest` | 4 | 令牌桶參數邊界檢核、容量上限／回補保護、`QueuedRequest` 狀態機／`DEAD` 隔離與 `DONE`/`DEAD` 保留 `processingStartedAt` 驗證 |
| `UtilClassesTest` | 3 | `DateTransformUtil` 24h 格式與解析、`TokenBucketAssembler` 原生組裝、`JacksonPayloadSerializerAdapter`（Java 8 時間、未知欄位容忍、型別安全與不污染宿主 `ObjectMapper`） |
| `FlowControlIntegrationTest` | 12 | AOP 排隊／可選 429 拒絕／例外回補、分散式鎖搶佔／清理、Pull 消費與超時回收、30 執行緒高併發扣減、監控 API、Per-Bucket 獨立排程隔離、Misfire `DoNothing`、Pull `maxBatchSize` 批次上限、單次固定補 1 份平滑補水（防跨區間暴衝） |
| `BatchFlowControlIntegrationTest` | 4 | Queue-First 批次入隊（不碰 `token_bucket` 熱點列與嚴格 FIFO）、批次分流（部分／歸零／充足配額）、配額退還與模組關閉透傳 |
| `SampleFlowControlApiTest` | 3 | `/sample/flow-control/*` 單筆 AOP 示範 API（200 / 202 / 500 異常回補、手動補水／清空、`consume-now`、歷程查詢），以及外部 API 純入隊削峰（建桶 → 雙排程註冊 → 批次純入隊 → 分輪 Pull 依 FIFO 模擬外呼）端對端驗證 |
| `TokenBucketAdminApiTest` | 7 | `/flow-control/buckets/**` DB 建立（201）／防重（409）／刪除（200/404）、動態調參（硬／軟縮容、擴容）、手動補水／清空／清單、安全護欄 400、404 與併發原子性 |
| `FlowScheduleSyncAndAdminApiTest` | 6 | `/flow-control/schedules/**` 動態排程 CRUD、Diff-Only 冪等同步、原地平滑更新 Cron、啟停開關、高頻／非法 Cron 護欄、壞資料隔離、孤兒清理、刪桶連動清理、交易回滾防護（`afterCommit`）與 `init-sample-h2.sql` 冪等載入 |
| `OpenApiIntegrationTest` | 1 | `/v3/api-docs` OpenAPI 3 規格元資訊、5 組有序去重頂層 Tag（`1 → 5`）與全部端點揭露，以及 `/swagger-ui/index.html` 可用性 |

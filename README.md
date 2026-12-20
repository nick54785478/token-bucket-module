# 分散式令牌桶「流量調節器」與削峰填谷模組（Token Bucket Module）

![Java](https://img.shields.io/badge/Java-21-ED8B00)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5.7-6DB33F)
![Scheduler](https://img.shields.io/badge/Scheduler-Quartz-007EC6)
![Database](https://img.shields.io/badge/Database-MSSQL%20%2F%20H2-CC2927)
![Architecture](https://img.shields.io/badge/Architecture-Hexagonal%20%2F%20Pull%20Mode-800080)
![API Docs](https://img.shields.io/badge/API%20Docs-SpringDoc%20OpenAPI%203-007EC6)
![Tests](https://img.shields.io/badge/Tests-41%20%2F%2041%20Passing-4C1)

## Description

`token-bucket-module` 是一個基於 **令牌桶演算法（Token Bucket）** 與 **Pull 拉取消費模式** 打造的分散式流量控制與削峰填谷基礎設施模組（不含特定業務 Domain 邏輯）。本專案既可獨立啟動進行 API 與排程驗證，亦可作為可移植模組無痛嵌入各 Spring Boot 微服務，同時滿足「**外對內保護自身服務**」與「**內對外保護下游外部 API**」兩種情境，並透過資料庫原子操作、分散式鎖與動態排程表，在多節點環境下達成高併發安全、超量不丟單與免重啟彈性調參。

> **一句話介紹**：可無痛移植進微服務的分散式「**流量調節器**」——對內防止瞬間流量壓垮系統、對外控制呼叫外部 API 的速率避免打爆合作廠商，支援**超量排隊不丟單、多節點併發安全、免重啟調速與排程動態管理**。

---

## 一、30 秒看懂這個模組（所有人皆適用）

把它想像成銀行的「**抽號碼牌 + 定時發通行證**」機制：
- **定時補牌（Token Bucket）**：每個受保護的服務都有自己的「令牌桶」（例如上限 50 張、每 1 分鐘補 10 張）。
- **有牌立刻辦，沒牌就婉拒或排隊**：額度夠就立即執行；額度用完可回傳忙碌（`429`）或存進資料庫排隊，等下次補牌後依先來後到（FIFO）自動送出，**絕不漏單**。
- **大批次也能先收單再慢慢送**：一次要打幾百筆外部 API 時，先整批寫入佇列削峰，再由背景排程按對方能承受的速率平穩送出。
- **尖峰縮、離峰放，免重啟即時生效**：維運可直接透過 API 調整容量、補發速度或啟停排程，多台伺服器自動同步。

| 常見情境 | 模組提供的保護 |
| --- | --- |
| **外對內**：活動搶購／突發流量湧入 | 超過速率立即限流（拒絕或排隊），保護自家服務不雪崩 |
| **內對外**：呼叫有 Rate Limit 的外部 API | 批次落盤削峰 + 依水位平穩外呼，不把廠商打爆或遭封鎖 |
| **多機部署**：多台主機同時執行 | 資料庫原子扣減 + 分散式鎖 + 行級鎖，不超發、不重複送 |
| **異常自癒**：節點當機或單筆資料壞掉 | 超時自動回收重做；連錯達上限隔離為 `DEAD`，不卡死佇列 |

---

## 二、一張圖看懂運作全景

```mermaid
flowchart LR
    In["業務入口<br/>@FlowControl AOP / 批次削峰"] --> DB_TB[("token_bucket<br/>水位與參數")]
    In --> DB_Q[("queued_request<br/>FIFO 排隊佇列")]

    Admin["管理 API / DB<br/>flow_control_schedule"] --> Sync["ScheduleSyncJob<br/>(各節點無鎖差異同步)"]
    Sync -.動態管理.-> Maintain["ProcessFlowJob<br/>搶鎖 → 超時回收 → CAS 補水"]
    Sync -.動態管理.-> Pull["PullConsumerJob<br/>行級鎖拉取 → 交易外外呼 → 記帳"]

    Maintain --> DB_TB
    Maintain --> DB_Q
    Pull --> DB_TB
    Pull --> DB_Q
```

> 細節請見：[完整限流流程與異常回補策略](doc/architecture/flow-control-flow.md) · [四大排程分類與協作關係](doc/architecture/schedule-architecture-and-collaboration.md)

---

## 三、工程師技術速覽

### 技術棧與框架

| 類別 | 技術 / 框架 | 版本與用途說明 |
| --- | --- | --- |
| **語言與建置** | Java / Maven | OpenJDK `21`、Maven Wrapper（`mvnw`，同時產出標準可依賴 JAR 與 `exec` 執行 JAR） |
| **應用框架** | Spring Boot | `3.5.7`（Spring Web MVC、Spring AOP、Auto-Configuration 條件退讓） |
| **持久化與 ORM** | Spring Data JPA / Hibernate 6 | JDBC Batching（`batch_size=50`）、原子條件 SQL、樂觀鎖 `@Version`、Unicode `NVARCHAR` |
| **資料庫支援** | MSSQL / H2 | 正式環境採 `mssql-jdbc`（`UPDLOCK, READPAST, ROWLOCK`）；本機開發與自動化測試採 H2 記憶體庫 |
| **排程引擎** | Quartz Scheduler | `RAMJobStore` + 資料庫動態排程表差異同步、`@DisallowConcurrentExecution`、`DoNothing` Misfire 防護 |
| **API 文件** | SpringDoc OpenAPI 3 | `2.8.17`（Swagger UI `/swagger-ui.html`、`/v3/api-docs`，5 組自動去重排序 Tag） |
| **序列化與工具** | Jackson / Commons Lang3 / Lombok | 透過 `PayloadSerializerPort` 隔離宿主 `ObjectMapper`；含 `spring-boot-configuration-processor` |
| **測試驗證** | JUnit 5 / MockMvc / AssertJ | 41 支 Gherkin BDD 單元與整合測試（涵蓋高併發扣減、CAS 平滑補水、批次削峰與動態排程同步） |

### 架構與接入重點

- **架構分層**：採 Hexagonal（Ports & Adapters，無 Domain Layer），嚴格單向依賴 `config → {presentation, infrastructure} → application`。
- **四張核心表**：`token_bucket`（水位參數）、`queued_request`（FIFO 佇列與 `processing_started_at` 軌跡）、`distributed_lock`（單桶鎖）、`flow_control_schedule`（動態排程表），完整 DDL 見 [schema-mssql.sql](src/main/resources/sql/schema-mssql.sql)。
- **四種接入模式**（詳見 [開發者實作指南](doc/guide/register-bucket-and-implement-flow-control.md)）：
  1. `@FlowControl(REJECT)` — 單筆快拒 `429`（無須消費排程）
  2. `@FlowControl(QUEUE)` — 單筆超限入隊，由 Pull 排程重送
  3. `enqueueRequestsBatch(...)` — **Queue-First 純入隊削峰**（JDBC Batch，不碰 `token_bucket` 熱點列，保護外部 API 首選）
  4. `acquireAndEnqueueBatch(...)` — **程式化批次分流**（1 次預扣 + 1 次批次入隊，失敗可呼叫 `restoreBucketTokens`）
- **5 組 OpenAPI 端點**（啟動後開啟 `http://localhost:8080/swagger-ui.html`）：
  - `1. Flow Control Monitor`：`GET /flow-control/monitor`
  - `2. Token Bucket Admin`：`GET/POST/DELETE /flow-control/buckets`、`PATCH /config`、`POST /refill`、`/clear`
  - `3. Flow Schedule Admin`：`GET/POST/PATCH/DELETE /flow-control/schedules`、`POST /sync-now`
  - `4. Sample Flow Control - AOP` & `5. Sample External API - Queue-First`：`/sample/flow-control/**` 測試端點

---

## 四、快速啟動與測試

```bash
# 1. 免安裝資料庫，直接啟動本機 H2 模式體驗 Swagger UI（http://localhost:8080/swagger-ui.html）
.\mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=local

# 2. 執行全部 41 支自動化測試（H2 隔離環境，Linux/macOS 請改用 ./mvnw）
.\mvnw.cmd clean test
```

> **正式 MSSQL 部署**：先執行 [schema-mssql.sql](src/main/resources/sql/schema-mssql.sql)，再透過環境變數注入 `FLOW_CONTROL_DB_URL`、`FLOW_CONTROL_DB_USERNAME`、`FLOW_CONTROL_DB_PASSWORD`，並建議設定 `FLOW_CONTROL_DDL_AUTO=validate` 與 `FLOW_CONTROL_SAMPLE_ENABLED=false`。

---

## 五、文件導覽（依目的快速跳轉）

> 完整清單見 **[文件總索引（doc/README.md）](doc/README.md)**

| 你現在想做什麼？ | 直接閱讀 |
| --- | --- |
| **我要註冊一個新桶並接入限流機制** | [開發者實作指南：註冊新令牌桶與接入限流機制](doc/guide/register-bucket-and-implement-flow-control.md) |
| **了解 4 類排程的分工與協作關係** | [排程架構分類與協作關係說明](doc/architecture/schedule-architecture-and-collaboration.md) |
| **看完整限流時序、狀態機與異常回補策略** | [分散式限流流程說明](doc/architecture/flow-control-flow.md) |
| **看 Token 單筆／批次扣減與 CAS 防重複補發** | [Token 扣減與補發分離設計](doc/architecture/token-refill-and-deduction-design.md) |
| **評估排程超時重疊與多節點併發風險** | [排程超時重疊與併發執行風險分析](doc/architecture/schedule-overrun-and-concurrency-analysis.md) |
| **查全部功能、設定鍵與分層盤點** | [功能盤點清單](doc/architecture/feature-inventory.md) |
| **動手測 API（AOP 單筆 / 外部 API 削峰 / 自動化測試）** | [測試與驗證總入口](doc/testing/README.md) · [外部 API 純入隊削峰測試指南](doc/testing/external-api-queue-first-test-guide.md) |
| **看各設計規格、歷史修復與 Backlog** | [功能演進 Backlog](doc/planning/backlog.md) · [Bug 與風險結案清單](doc/bug/bug-and-risk-checklist.md) |

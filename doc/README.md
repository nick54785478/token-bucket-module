# 文件總索引（Documentation Hub）

本目錄集中管理 `token-bucket-module` 的架構設計、功能盤點、測試情境、問題修復紀錄與後續演進 Backlog。

---

## 目錄總覽

| 分類 | 文件 | 內容說明 |
| --- | --- | --- |
| **開發指南** | [註冊新令牌桶與接入限流機制指南](guide/register-bucket-and-implement-flow-control.md) | 從零開始實作手冊：限流模式選型、建桶（API／SQL）、註冊維護與 Pull 消費排程、三種程式碼接入範例與防踩坑檢查清單 |
| **架構與規格** | [功能盤點清單](architecture/feature-inventory.md) | 盤點全模組 8 大功能域（`F-01` ~ `F-08`）、對外入口、設定鍵對照表與 Pull 模式邊界 |
| **架構與規格** | [分散式限流流程說明](architecture/flow-control-flow.md) | 詳解五大核心流程（啟動、AOP、Per-Bucket 維護排程、Pull 消費、狀態機）與併發安全設計 |
| **架構與規格** | [排程架構分類與協作關係說明](architecture/schedule-architecture-and-collaboration.md) | 說明系統群組 vs 受管群組四大類排程（同步、清鎖、單桶維護、Pull 消費）之分工、協作全景與個別執行行為 |
| **架構與規格** | [Token 扣減與補發分離設計](architecture/token-refill-and-deduction-design.md) | 說明單筆／批次原子扣減、補水與消費嚴格分離，以及分散式鎖 + CAS 防重複補發雙重保護 |
| **架構與規格** | [排程超時重疊與併發執行風險分析](architecture/schedule-overrun-and-concurrency-analysis.md) | 分析 1 分鐘排程執行超時於單節點（Misfire）與多節點（鎖過期、`processing-timeout` 重複執行）之行為與防禦建議 |
| **測試與驗證** | [測試與驗證總入口](testing/README.md) | 測試環境開關、Swagger UI、預設排程總覽、管理／測試 API 速查表與各測試指南導覽 |
| **測試與驗證** | [單筆 `@FlowControl` AOP 測試指南](testing/aop-flow-control-test-guide.md) | `TC-01` ~ `TC-06` 手動 `curl` 驗證腳本（放行、入隊、Pull 重播、異常回補、`DEAD` 隔離與監控邊界） |
| **測試與驗證** | [外部 API 純入隊削峰測試指南](testing/external-api-queue-first-test-guide.md) | 外部 API 純入隊削峰（Queue-First）測試服務、動態排程註冊 API Request/Response 與端對端 FIFO 驗證步驟 |
| **測試與驗證** | [自動化測試套件說明](testing/automated-test-suite.md) | H2 隔離環境 `./mvnw clean test` 執行指令與 9 類 / 41 支自動化測試覆蓋矩陣 |
| **問題追蹤** | [Bug 與潛在風險盤點清單](bug/bug-and-risk-checklist.md) | 原始碼 18 項 Bug、分散式風險與模組化缺口之完整盤點與結案紀錄 |
| **演進規劃** | [功能演進 Backlog](planning/backlog.md) | 記錄後續待排期項目（`BL-01` 多節點排程同步、`BL-02` 動態調參與尖峰／離峰切換、`BL-03` 排程開關、`BL-04` 批次入隊與 Queue-First 削峰） |
| **演進規劃** | [動態調整 TokenBucket 參數設計規格](planning/dynamic-bucket-tuning-spec.md) | 詳解高峰縮容／離峰擴容、動態調整補發間隔、原子更新 SQL 與時段自動切換規則設計 |
| **演進規劃** | [資料庫驅動動態排程表與同步排程設計規格](planning/dynamic-schedule-table-spec.md) | 詳解 `flow_control_schedule` 排程表、`ScheduleSyncJob` 多節點 Diff-Only 同步、與 `@FlowControl` 邊界及管理 API 規劃 |
| **演進規劃** | [程式化批次入隊、批次分流與高併發連線保護設計規格](planning/batch-and-queue-first-ingestion-spec.md) | 詳解 AOP 單筆 vs 批次分流（`acquireAndEnqueueBatch`）vs Queue-First 純入隊（`enqueueRequestsBatch`）選型、JDBC Batch 與防連線池耗盡準則 |

---

## 建議閱讀順序

1. **快速認識模組與整合方式**：先看根目錄 [README.md](../README.md) → [註冊新令牌桶與接入限流機制指南](guide/register-bucket-and-implement-flow-control.md)。
2. **深入了解流程與排程協作**：參考 [分散式限流流程說明](architecture/flow-control-flow.md) 與 [排程架構分類與協作關係說明](architecture/schedule-architecture-and-collaboration.md)。
3. **查詢完整功能與參數設定**：參考 [功能盤點清單](architecture/feature-inventory.md)。
4. **本機手動驗證或跑測試**：依照 [測試與驗證總入口](testing/README.md) 選擇對應測試指南或執行自動化測試。
5. **了解歷史修復與後續規劃**：檢視 [Bug 與潛在風險盤點清單](bug/bug-and-risk-checklist.md) 與 [功能演進 Backlog](planning/backlog.md)。

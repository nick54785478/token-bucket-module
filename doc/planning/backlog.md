# Token Bucket Module — Backlog

> 記錄已評估具價值、待後續排程實作的功能與演進項目。

---

## [BL-01] 動態排程表與多節點差異同步激活（`flow_control_schedule` + `ScheduleSyncJob`）

- **狀態**：`✅ 已實作`（已落地；目前全量測試 41 / 41 通過）
- **優先度**：中（解決多節點免重啟熱新增／調整／啟停排程需求）
- **詳細設計規格**：[dynamic-schedule-table-spec.md](dynamic-schedule-table-spec.md)
- **適用前提**：分散式多節點環境採用 Quartz 記憶體模式（`RAMJobStore`，未建置 `QRTZ_*` 叢集表），且希望免重啟即可跨節點生效。
- **核心重點**：
  - ✅ 獨立建置低頻排程定義表 `flow_control_schedule`（與高頻異動表 `token_bucket` 讀寫隔離，支援一桶多排程與白名單 `FlowScheduleJobType` 擴充）。
  - ✅ 各節點各自運行固定同步排程 `ScheduleSyncJob`（**不加分散式鎖**），對專屬群組 `flow-control-managed` 執行 Diff-Only 冪等對齊（新增 `scheduleJob`、變更 `rescheduleJob`、停用／刪除 `deleteJob`、一致略過、單筆異常隔離）。
  - ✅ 提供 `FlowScheduleAdminController`（`GET/POST/PATCH/DELETE /flow-control/schedules` 與 `POST /flow-control/schedules/sync-now`），含 `bucketName` 存在性、Cron 語法與最低間隔秒數護欄。

---

## [BL-02] 動態調整 TokenBucket 參數與尖峰／離峰時段自動切換

- **狀態**：`階段一已實作`（管理控制 API 已落地並通過測試）／`階段二 Backlog`（時段自動切換待排期）
- **優先度**：高（對應高峰縮容保護、離峰擴容加速消化與動態調整補發間隔需求）
- **詳細設計規格**：[dynamic-bucket-tuning-spec.md](dynamic-bucket-tuning-spec.md)
- **核心重點**：
  - ✅ **階段一（已實作）**：提供單一資料庫原子更新 SQL、`TokenBucketCommandService` 與 `TokenBucketAdminController`（預設啟用，可透過 `flow-control.admin.enabled=false` 關閉；涵蓋 `GET / POST / DELETE /flow-control/buckets`、`PATCH /flow-control/buckets/{bucketName}/config`、`POST /flow-control/buckets/{bucketName}/refill`、`POST /flow-control/buckets/{bucketName}/clear`），支援動態修改 `capacity`、`refillAmount`、`refillIntervalMinutes`、硬／軟縮容裁切、防暴衝重設補發基準、`maxCapacityLimit` 安全護欄與結構化異動稽核日誌。
  - ⬜ **階段二（Backlog）**：擴充 `token_bucket_policy` 時段規則表與 `BucketPolicySwitchJob`，自動切換尖峰／離峰限流規格。

---

## [BL-03] 透過 Quartz 控制單一令牌桶限流／排程啟停開關

- **狀態**：`✅ 排程開關已實作`（已透過 `flow_control_schedule.enabled` + `ScheduleSyncJob` 落地；AOP 單桶直接放行開關視後續需求評估）
- **優先度**：中（搭配既有 Per-Bucket 獨立排程 `process-flow-<bucketName>` 擴充）
- **核心重點**：
  - 排程啟停（停止補水／停止消費）由 `flow_control_schedule.enabled` 搭配 `ScheduleSyncJob` 跨節點自動對齊；若目標微服務切換為 Quartz JDBC Cluster，則可直接透過 `pauseJob` / `resumeJob` 跨節點生效。
  - 若未來需要連同 `@FlowControl` 即時攔截一併依單桶開關（停用時直接透傳放行原方法），需於 `FlowControlAspect` 攔截當下檢查單桶放行開關，與排程開關語意明確區分。

---

## [BL-04] 程式化批次入隊、批次分流與 Queue-First 削峰入口

- **狀態**：`✅ 已實作`（已落地；目前全量測試 41 / 41 通過）
- **優先度**：高（解除 `@FlowControl` AOP 逐筆寫入限制，避免批次與高併發場景耗盡 DB 連線池）
- **詳細設計規格**：[batch-and-queue-first-ingestion-spec.md](batch-and-queue-first-ingestion-spec.md)
- **核心重點**：
  - ✅ 保留 `@FlowControl` AOP 作為單筆零侵入語法糖，同時於 `RequestQueueManagerPort` 與 `TokenBucketCommandService` 實作分塊 JDBC Batch 批次入隊（`enqueueRequestsBatch`，支援 **Queue-First 純入隊削峰**，完全不碰 `token_bucket` 熱點列）與批次分流（`acquireAndEnqueueBatch`，1 次原子預扣 + 1 次批次入隊）及失敗退還配額（`restoreBucketTokens`）。
  - ✅ 啟用 `hibernate.jdbc.batch_size=50` / `order_inserts=true`，並修正 `markProcessing` 嚴格保留 FIFO 順序（避免 `findAllById` 亂序）。

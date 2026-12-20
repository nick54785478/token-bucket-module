# Token Bucket Module — 功能盤點清單

> **模組定位**：可獨立啟動驗證、亦可無痛移植至各微服務使用的分散式流量控制基礎設施模組（無 Domain Layer，支援保護外部 API 與保護內部服務，採 Pull 拉取消費模式）  
> **盤點日期**：2026-12-20  
> **目前測試狀態**：41 / 41 通過（H2 隔離環境，含高併發、多桶排程隔離、Misfire 防護、單次固定補 1 份平滑補水防暴衝、Pull 批次上限、批次入隊與 Queue-First 分流、DB 驅動建刪／動態調參管理 API、動態排程表與 `ScheduleSyncJob` 差異同步／`PULL_CONSUMER` 白名單／init SQL 冪等載入／交易回滾防護、外部 API 純入隊削峰示範、`processing_started_at` 終態保留、OpenAPI 5 組有序 Tag 規格與示範測試 API 端對端測試）

---

## 一、功能總覽矩陣

| 編號 | 功能域 | 核心能力摘要 | 主要入口／介面 | 狀態 |
| --- | --- | --- | --- | :---: |
| **F-01** | 宣告式雙向限流（AOP） | 支援外對內／內對外方法攔截、排隊或 429 拒絕、異常自動回補 Token | `@FlowControl`、`FlowControlAspect` | 已實作 |
| **F-02** | 分散式令牌桶管理 | 多桶冪等初始化、DB 原子扣減／回補／定時單份平滑補發（防停機暴衝）、容量上限保護 | `TokenBucketManagerPort`、`TokenBucketManagerAdapter` | 已實作 |
| **F-03** | 請求佇列、批次入隊與 Pull 消費 | 單筆／JDBC Batch 批次入隊（Queue-First 與批次分流）、嚴格 FIFO 行級鎖配額認領、超時回收與 `DEAD` 隔離 | `TokenBucketCommandService`、`RequestQueueManagerPort` | 已實作 |
| **F-04** | 資料庫分散式鎖 | 兩階段 `REQUIRES_NEW` 搶鎖（優先搶佔過期鎖）、防誤刪釋放、過期鎖定期清理 | `DistributeLockManagerPort`、`DistributeLockManagerAdapter` | 已實作 |
| **F-05** | Per-Bucket 獨立與動態同步排程 | `flow_control_schedule` 排程表 + `ScheduleSyncJob`（無分散式鎖 Diff-Only 同步）、Misfire `DoNothing`、單桶隔離維護 | `ScheduleJobRegistrar`、`FlowScheduleSynchronizer`、`ScheduleSyncJob`、`ProcessFlowJob` | 已實作 |
| **F-06** | 即時監控、維運控制與例外處理 | 監控查詢、DB 建刪桶、動態調參、動態排程 CRUD／啟停／立即同步 API；統一 400 / 404 / 409 / 429 回應 | `TokenBucketController`、`TokenBucketAdminController`、`FlowScheduleAdminController` | 已實作 |
| **F-07** | 自動裝配與可移植設定 | Spring Boot Auto-Configuration 條件退讓、全外部化配置、MSSQL/H2 雙模式（4 張表 DDL） | `FlowControlAutoConfiguration`、`FlowControlProperties`、`schema-mssql.sql` | 已實作 |
| **F-08** | 序列化適配、OpenAPI、示範與測試 | `PayloadSerializerPort` 隔離序列化、SpringDoc OpenAPI 3（5 組有序 Tag）/ Swagger UI、init SQL 與外部 API Queue-First 示範、41 支 Gherkin BDD 測試 | `PayloadSerializerPort`、`OpenApiConfig`、`src/test/**` | 已實作 |
| **BL-01** | 動態排程表 + 多節點差異同步 | `flow_control_schedule` 表 + `ScheduleSyncJob` 跨節點 Diff-Only 對齊（見 [dynamic-schedule-table-spec.md](../planning/dynamic-schedule-table-spec.md)） | `FlowScheduleAdminController`、`ScheduleSyncJob` | 已實作 |
| **BL-02** | 時段自動調參規則（階段二） | 依 `token_bucket_policy` 自動切換尖峰／離峰規格（見 [dynamic-bucket-tuning-spec.md](../planning/dynamic-bucket-tuning-spec.md)） | 階段一已完成／階段二規劃中 | 進行中 |
| **BL-03** | 單桶排程啟停開關 | 透過 `flow_control_schedule.enabled` 搭配 `ScheduleSyncJob` 跨節點啟停單桶排程 | `PATCH /flow-control/schedules/{jobName}` | 已實作 |
| **BL-04** | 程式化批次入隊與 Queue-First 削峰 | JDBC Batch 純入隊削峰（`enqueueRequestsBatch`）與批次分流（`acquireAndEnqueueBatch`） | `TokenBucketCommandService`、`BatchFlowControlPartitionResult` | 已實作 |

---

## 二、各功能域詳細盤點

### F-01：宣告式雙向流量攔截（Spring AOP）
- **核心檔案**：
  - `application/annotation/FlowControl.java`
  - `presentation/aspect/FlowControlAspect.java`
  - `application/shared/exception/FlowControlRejectedException.java`
- **提供能力**：
  1. **對內／對外零侵入套用**：對內限流只需掛載於 Controller／Service，對外限流只需掛載於 Outbound Service／Adapter，無需額外配置方向參數。
  2. **超限策略切換**：
     - `OverflowStrategy.QUEUE`（預設）：將方法參數序列化為 JSON 並記錄 `classType` 寫入 `queued_request`（狀態 `PENDING`），中止原方法執行。
     - `OverflowStrategy.REJECT`：立即拋出 `FlowControlRejectedException`（REST 層統一映射為 HTTP `429 Too Many Requests`）。
  3. **異常自動回補 Token**：`refundOnException = true`（預設）時，若放行後原方法拋出例外，自動原子回補 1 個 Token 並重新拋出原始例外。
  4. **單請求重試上限配置**：可透過 `maxRetries`（預設 `3`）指定該方法入隊後的重試上限。
  5. **總開關控制**：當 `flow-control.enabled=false` 時直接透傳放行原方法。

---

### F-02：分散式令牌桶管理（Token Bucket）
- **核心檔案**：
  - `application/port/out/TokenBucketManagerPort.java`
  - `infrastructure/adapter/TokenBucketManagerAdapter.java`
  - `infrastructure/persistence/bucket/entity/TokenBucket.java`
  - `infrastructure/persistence/bucket/repository/TokenBucketRepository.java`
- **提供能力**：
  1. **多節點啟動冪等建桶**：`token_bucket.bucket_name` 具唯一約束（`uk_token_bucket_name`），擷取併發建立衝突自動略過。
  2. **領域參數邊界檢核**：建立時嚴格檢查 `capacity > 0`、`refillIntervalMinutes > 0`、`refillAmount >= 0`、`0 <= tokenCount <= capacity`。
  3. **高併發原子扣減**：
     - 單筆扣減 `acquireToken(bucketName)`：單一 DB 原子更新 `WHERE token_count >= 1`，杜絕超扣與負數。
     - 批次扣減 `acquireTokens(bucketName, count)`：依剩餘數動態重試原子扣減，回傳實際扣得數量。
  4. **定時平滑補發與誤差容許**：`fillTokensByInterval(bucketName)` 統一採用 UTC `Clock`，處理初次 `lastRefillTime == null`、支援 `refill-tolerance-seconds` 防止排程抖動跳輪漏補；達補發門檻時**固定單次僅補 1 份 `refillAmount`**（取消跨區間倍數暴衝，避免慢 Cron 或暫停恢復後瞬間灌滿桶），且不超過 `capacity`。
  5. **直接補發／異常回補／清空／查詢**：提供 `fillTokens`、`restoreTokens`（不改 `lastRefillTime`）、`clearTokens`、`getAvailableTokenCount`、`findByBucketName`、`findAllBucketNames`。

---

### F-03：持久化請求佇列與 Pull 拉取消費管理
- **核心檔案**：
  - `application/service/TokenBucketCommandService.java`
  - `application/port/out/RequestQueueManagerPort.java`
  - `infrastructure/adapter/RequestQueueManagerAdapter.java`
  - `infrastructure/persistence/queue/entity/QueuedRequest.java`
  - `infrastructure/persistence/queue/vo/RequestStatus.java`
  - `infrastructure/persistence/queue/repository/RequestQueueRepository.java`
- **提供能力**：
  1. **Pull 消費生命週期 API（`TokenBucketCommandService`）**：
     - `maintainBucket(bucketName)`：回收超時 `PROCESSING` 請求並定時補發 Token（純維護，與 Pull 消費分離）。
     - `claimQueuedRequests(bucketName)` / `claimQueuedRequests(bucketName, maxBatchSize)`：不觸發補水，依 `min(可用 Token 數, 單輪批次上限)` 撈取佇列 → 原子扣減 Token → 依實際扣得數裁切 → 標記 `PROCESSING`，回傳純 DTO `List<QueuedRequestGottenResult>`（內含 `classType` 與 `content`）。
     - `markRequestDone(requestId)`：標記為 `DONE`、清除錯誤訊息並**保留 `processingStartedAt`**（維持入隊／開始處理／完成三點時間軌跡）。
     - `markRequestFailed(requestId, errorMessage)`：累計 `retryCount`，未達 `maxRetries` 轉 `ERROR` 並清空 `processingStartedAt` 等待重試；達上限自動轉 `DEAD` 死信隔離並保留最後一次 `processingStartedAt`。
  2. **雙資料庫鎖方言相容**：
     - `MSSQL` 模式（正式環境）：原生 `SELECT TOP (:amount) * FROM queued_request WITH (UPDLOCK, READPAST, ROWLOCK)` 跳過已鎖定列並過濾 `retry_count < max_retries`。
     - `STANDARD` 模式（H2 測試／他種資料庫）：標準 JPA `@Lock(LockModeType.PESSIMISTIC_WRITE)` 分頁查詢。
  3. **節點當機自癒**：透過 `processing_started_at` 與 `processing-timeout-seconds` 自動回收卡死於 `PROCESSING` 的請求回 `PENDING`。
  4. **效能索引**：內建複合索引 `idx_queued_request_poll(bucket_name, status, created_date)` 與 `idx_queued_request_processing(status, processing_started_at)`。

---

### F-04：資料庫分散式鎖管理（Distributed Lock）
- **核心檔案**：
  - `application/port/out/DistributeLockManagerPort.java`
  - `infrastructure/adapter/DistributeLockManagerAdapter.java`
  - `infrastructure/persistence/distribute/entity/DistributedLock.java`
  - `infrastructure/persistence/distribute/repository/DistributedLockRepository.java`
- **提供能力**：
  1. **兩階段獨立 `REQUIRES_NEW` 搶鎖**：先原子執行 `updateIfExpiredOrOwned` 搶佔過期鎖（或同持有者續約），無可搶佔時再於獨立新交易執行 `INSERT`，主鍵衝突僅回滾當次插入並安全回傳 `false`，徹底避免過期鎖死鎖與外層交易汙染。
  2. **防誤刪釋放**：`releaseLock(task, ownerId)` 僅刪除 `lock_key` 與 `owner_id` 同時相符之紀錄。
  3. **統一 UTC 時間基準**：`created_at`、`expires_at` 與過期比對皆使用注入之 UTC `Clock`。
  4. **過期鎖清理**：`clearAllExpiredLocks()` 依 `expired-lock-retention-hours`（預設 2 小時）批次清理，搭配 `idx_distributed_lock_expires_at` 索引加速。

---

### F-05：Per-Bucket 獨立 Quartz 排程與基礎設施
- **核心檔案**：
  - `config/registration/ScheduleJobRegistrar.java`
  - `presentation/scheduler/ProcessFlowJob.java`
  - `presentation/scheduler/CleanExpiredLocksJob.java`
  - `infrastructure/quartz/factory/JobConfigurationFactory.java`
  - `infrastructure/quartz/factory/SpringJobFactory.java`
  - `infrastructure/quartz/listener/GlobalScheduleJobListener.java`
- **提供能力**：
  1. **Per-Bucket 獨立排程隔離（由 `flow_control_schedule` 表驅動）**：由 `FlowScheduleSynchronizer` 與 `ScheduleSyncJob` 定期將資料庫排程定義以 Diff-Only 冪等方式對齊至受管群組 `flow-control-managed`（透過 `JobDataMap` 綁定 `bucketName`）；搭配 `@DisallowConcurrentExecution` 與 `MISFIRE_INSTRUCTION_DO_NOTHING` 達成「同桶不重疊、不同桶完全並行」。
  2. **精簡啟動註冊器（`ScheduleJobRegistrar`）**：開機僅註冊 `GlobalScheduleJobListener`、`CleanExpiredLocksJob` 與 `ScheduleSyncJob`（並於啟動當下立即執行一次初始對齊），不再與動態排程表雙軌重複。
  3. **多節點免鎖差異同步**：`ScheduleSyncJob` 刻意不加分散式鎖，確保每台 `RAMJobStore` 節點各自同步本地 Quartz；單筆壞資料採 `try-catch` 隔離，絕不誤刪系統排程。
  4. **叢集安全註冊與 Misfire 防護**：預設 `overwrite-existing-jobs=false`，不覆蓋既有 Job，避免多節點滾動重啟打斷排程；所有 CronTrigger 統一套用 `MISFIRE_INSTRUCTION_DO_NOTHING`，超時時直接略過錯過觸發點防止連環追趕。
  5. **全域監聽與 DI 整合**：啟動自動掛載 `GlobalScheduleJobListener`，並透過 `SpringJobFactory` 支援 Quartz Job 建構子與欄位注入。
  6. **全域過期鎖清理任務**：`CleanExpiredLocksJob` 定期清除過期鎖紀錄（交易收斂於 Adapter 層）。

---

### F-06：即時監控、維運控制 API 與統一例外處理
- **核心檔案**：
  - `presentation/rest/TokenBucketController.java`
  - `presentation/rest/TokenBucketAdminController.java`
  - `presentation/rest/FlowControlExceptionHandler.java`
  - `presentation/assembler/TokenBucketResourceAssembler.java`
  - `presentation/resource/in/CreateTokenBucketResource.java`、`UpdateTokenBucketConfigResource.java`、`RefillTokenBucketResource.java`
  - `presentation/resource/out/TokenBucketQueriedResource.java`、`TokenBucketCreatedResource.java`、`TokenBucketUpdatedResource.java`、`TokenBucketDeletedResource.java`、`TokenBucketListedResource.java`
  - `application/port/out/FlowScheduleManagerPort.java`、`ScheduleSynchronizerPort.java`
  - `application/service/TokenBucketQueryService.java`、`TokenBucketCommandService.java`、`FlowScheduleCommandService.java`
  - `application/assembler/TokenBucketAssembler.java`
  - `application/shared/dto/bucket/TokenBucketQueriedData.java`
- **提供能力**：
  1. **監控 API**：`GET <base-path>/monitor?bucket={bucketName}`（預設 `/flow-control/monitor`，支援開關 `flow-control.monitor.enabled` 與自訂路徑前綴防路由衝突）。
  2. **準確監控指標**：回傳剩餘 Token 數（`tokenNum`）、最大容量上限（`capacity`）、定時補發間隔分鐘數（`refillIntervalMinutes`）、每次補發量（`refillTokenNum`）、24 小時制 UTC 上次／下次補發時間、**`PENDING` 排隊總筆數（`getTotalElements()`）**與依建立時間排序之前 10 筆明細。
  3. **維運與動態調參控制 API（預設啟用，權限控管屬宿主微服務職責；可透過 `flow-control.admin.enabled=false` 關閉）**：
     - `GET <admin-base-path>/buckets`：查詢所有已註冊令牌桶名稱清單。
     - `POST <admin-base-path>/buckets`：於資料庫 `token_bucket` 表註冊建立新令牌桶（HTTP `201`，重複回傳 `409`）。
     - `DELETE <admin-base-path>/buckets/{bucketName}`：從資料庫刪除指定令牌桶（查無回傳 `404`），並連動刪除 `flow_control_schedule` 關聯排程與本地 Quartz 任務。
     - `PATCH <admin-base-path>/buckets/{bucketName}/config`：單一資料庫原子更新 `capacity`、`refillIntervalMinutes`、`refillAmount`，支援 `clampCurrentTokens`（硬／軟縮容）、`resetRefillWindow`（防暴衝）、`maxCapacityLimit` 安全護欄與結構化異動稽核日誌。
     - `POST <admin-base-path>/buckets/{bucketName}/refill`：手動補充指定數量 Token（受容量上限保護）。
     - `POST <admin-base-path>/buckets/{bucketName}/clear`：手動原子清空所有可用 Token（緊急熔斷）。
     - `GET / POST / PATCH / DELETE <admin-base-path>/schedules` 與 `POST /sync-now`：動態排程表 CRUD、啟停開關與交易 `afterCommit` 立即對齊同步。
  4. **模組隔離例外處理**：`@RestControllerAdvice(assignableTypes = { TokenBucketController.class, TokenBucketAdminController.class, FlowScheduleAdminController.class })` 不干擾宿主專案，統一將 `IllegalArgumentException` / `HttpMessageNotReadableException` → `400`、`TokenBucketNotFoundException` / `FlowScheduleNotFoundException` → `404`、`TokenBucketAlreadyExistsException` / `FlowScheduleAlreadyExistsException` → `409`、`FlowControlRejectedException` → `429`。

---

### F-07：可嵌入模組自動裝配、設定屬性與建表腳本
- **核心檔案**：
  - `config/autoconfigure/FlowControlAutoConfiguration.java`
  - `src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`
  - `config/properties/FlowControlProperties.java`
  - `config/openapi/OpenApiConfig.java`
  - `config/registration/ScheduleJobRegistrar.java`、`FlowScheduleSynchronizer.java`
  - `src/main/resources/sql/schema-mssql.sql`
  - `pom.xml`
- **提供能力**：
  1. **零衝突自動裝配**：透過 `AutoConfiguration.imports` 自動載入，`Clock`、`PayloadSerializerPort`、`FlowControlRuntimeSettings`、`OpenAPI` 皆標註 `@ConditionalOnMissingBean`，宿主專案可隨時覆寫。
  2. **嚴格單向依賴**：透過 `FlowControlRuntimeSettings` 隔離內層，達成 `config → {presentation, infrastructure} → application`（`application` 零依賴外層）。
  3. **正式部署安全**：`application.properties` 移除明碼帳密改以環境變數注入，預設 `ddl-auto=validate`，並提供含完整約束與索引的 `sql/schema-mssql.sql`。
  4. **可被依賴打包**：`pom.xml` 設定 `spring-boot-maven-plugin` `classifier=exec`，同時產出可供子專案 Maven 依賴的標準 JAR 與可獨立執行的 `exec` JAR。

#### 主要外部化設定鍵一覽

| 設定鍵 | 預設值 | 說明 |
| --- | --- | --- |
| `flow-control.enabled` | `true` | 模組總開關 |
| `flow-control.monitor.enabled` | `true` | 監控查詢端點開關 |
| `flow-control.monitor.base-path` | `/flow-control` | 監控 API 路徑前綴 |
| `flow-control.admin.enabled` | `true` | 維運控制、動態調參與排程管理 API 開關（權限控管由宿主專案／Gateway 負責，不需要時可設為 `false`） |
| `flow-control.admin.base-path` | `/flow-control` | 維運控制 API 路徑前綴（掛載於 `<base-path>/buckets`） |
| `flow-control.admin.max-capacity-limit` | `100000` | 動態調參允許的最大容量護欄上限 |
| `flow-control.database.dialect-mode` | `mssql` | 資料庫查詢方言（`mssql` / `standard`） |
| `flow-control.schedule.enabled` | `true` | Quartz 排程自動註冊開關 |
| `flow-control.schedule.clean-locks-cron` | `0 15 * * * ?` | 過期分散式鎖清理排程 Cron |
| `flow-control.schedule.overwrite-existing-jobs` | `false` | 啟動時是否覆蓋既有 Job |
| `flow-control.schedule.lock-ttl-seconds` | `30` | 分散式鎖 TTL（秒） |
| `flow-control.schedule.expired-lock-retention-hours` | `2` | 過期鎖清理保留時數（小時） |
| `flow-control.schedule.refill-tolerance-seconds` | `5` | 定時補發容許誤差（秒） |
| `flow-control.schedule.processing-timeout-seconds` | `300` | `PROCESSING` 超時回收門檻（秒） |
| `flow-control.schedule.default-claim-batch-size` | `50` | Pull 拉取單輪預設認領筆數上限（`<= 0` 表示不限制） |
| `flow-control.schedule.sync-enabled` | `true` | 是否啟用 `ScheduleSyncJob` 資料庫動態排程差異同步 |
| `flow-control.schedule.sync-cron` | `0/30 * * * * ?` | 固定差異同步排程執行 Cron（每 30 秒對齊一次） |
| `flow-control.schedule.min-schedule-interval-seconds` | `10` | 動態排程表允許的最低 Cron 觸發間隔秒數護欄 |

> **註**：令牌桶本身之註冊與容量／補發參數已統一由資料庫 `token_bucket` 表管理（不再透過 `flow-control.buckets[*]` 靜態配置），可透過 SQL／Flyway 或 `POST /flow-control/buckets` 進行建立與維護。

---

### F-08：序列化 Port/Adapter、工具類、示範測試與自動化測試覆蓋
- **負載序列化 Port + Adapter（可由宿主子專案覆寫替換）**：
  - `application/port/out/PayloadSerializerPort.java`：技術無關序列化合約，提供 `serialize`、`deserialize(payload, Class)`、`deserialize(payload, classType, expectedType)` 與 `deserializeList`。
  - `infrastructure/adapter/JacksonPayloadSerializerAdapter.java`：基於 Jackson 實作，透過 `objectMapper.copy()` 隔離宿主設定、支援 Java 8 時間型別與未知欄位容忍（`FAIL_ON_UNKNOWN_PROPERTIES=false`），並於反序列化前驗證 `expectedType.isAssignableFrom` 確保型別安全。
- **純靜態工具類（純 `java.time`，無 ModelMapper 與舊式 `Date`/`Calendar` 依賴）**：
  - `util/DateTransformUtil.java`：全執行緒安全 `DateTimeFormatter`、24 小時制 UTC `Instant`／`LocalDateTime` 格式化與解析。
- **條件式示範排程與測試 API（`flow-control.sample.enabled=true` 時啟用，排程改由 init SQL 或 API 寫入 `flow_control_schedule` 註冊，詳見 [測試與驗證總入口](../testing/README.md)）**：
  - 單筆 AOP 示範：`application/shared/dto/sample/SampleFlowPayload.java`、`application/service/SampleFlowService.java`、`presentation/scheduler/SampleFlowConsumeJob.java`
  - 外部 API 純入隊削峰（Queue-First）示範：`application/shared/dto/sample/SampleExternalApiRequest.java`、`application/service/SampleExternalApiApplicationService.java`、`presentation/scheduler/SampleExternalApiConsumeJob.java`（白名單 `handlerKey = sample-external-api-consume`）
  - 共用介面與端點：`presentation/scheduler/PullConsumerJob.java`、`presentation/rest/SampleFlowControlController.java`
  - 初始化 SQL：`src/main/resources/sql/init-sample-h2.sql`、`src/main/resources/sql/init-sample-mssql.sql`
- **自動化測試（共 41 支，皆含 Gherkin BDD 規格註解，使用 H2 `application-test.properties` 隔離執行）**：
  - `TokenBucketModuleApplicationTests`（1 支）：Spring Context 自動裝配啟動驗證。
  - `TokenBucketEntityTest`（4 支）：建桶參數邊界檢核、容量上限與回補保護、`QueuedRequest` 狀態機／`DEAD` 隔離與 `DONE`/`DEAD` 保留 `processingStartedAt` 驗證。
  - `UtilClassesTest`（3 支）：日期解析與 24h 格式、`TokenBucketAssembler` 原生組裝、`JacksonPayloadSerializerAdapter` Java 8 時間往返／未知欄位容忍／型別安全檢查／不污染宿主 `ObjectMapper`。
  - `FlowControlIntegrationTest`（12 支）：AOP 排隊不放行、AOP 拒絕與例外回補、初次補發與空桶防呆、分散式鎖互斥與過期搶佔清理、Pull 拉取與 `classType` 反序列化及死信隔離、維護與拉取分離驗證、30 執行緒高併發原子扣減、`/flow-control/monitor` 總數與 404 驗證、Per-Bucket 獨立 Quartz Job 註冊與執行隔離、Quartz CronTrigger `MISFIRE_INSTRUCTION_DO_NOTHING` 驗證、Pull `maxBatchSize` 批次上限與非法上限拒絕驗證、定時單份平滑補水（多區間經過不暴衝）驗證。
  - `BatchFlowControlIntegrationTest`（4 支）：Queue-First 純入隊不觸碰 `token_bucket` 且嚴格 FIFO 還原、批次分流三種水位邊界（部分／歸零／充足）、`restoreBucketTokens` 上限保護與非法參數檢核、模組總開關關閉時全數透傳不觸碰 DB Port。
  - `SampleFlowControlApiTest`（3 支）：`/sample/flow-control/*` 全套示範測試 API（200 / 202 / 500、手動補水、`consume-now`、歷程查詢），以及外部 API 純入隊削峰（`external-api-sample` 建桶 → `BUCKET_MAINTAIN` / `PULL_CONSUMER` 雙排程註冊 → 批次純入隊不動用 Token → 分輪 Pull 依 FIFO 呼叫 Mock 外呼）端對端驗證。
  - `TokenBucketAdminApiTest`（7 支）：DB 註冊建立（201）／防重（409）／刪除（200/404）、高峰硬縮容與時間窗口重設、高峰軟縮容保留餘量、離峰擴容／手動補水上限保護／清空熔斷／清單查詢、安全護欄 `400` 驗證、查無桶 `404` 驗證、多執行緒併發扣減與動態調參原子性驗證。
  - `FlowScheduleSyncAndAdminApiTest`（6 支）：`flow_control_schedule` 建立／Diff-Only 冪等同步／原地平滑更新 Cron／停用復用與刪除、缺桶 404／非法與高頻 Cron 400／重複名 409 護欄、`ScheduleSyncJob` 單筆壞資料隔離與系統群組保護及孤兒清理、刪除令牌桶連動清理關聯動態排程、交易回滾不提前同步 Quartz（`afterCommit` 防護）、`init-sample-h2.sql` 冪等載入與 `PULL_CONSUMER` 白名單同步驗證。
  - `OpenApiIntegrationTest`（1 支）：驗證 `/v3/api-docs` OpenAPI 3 規格元資訊、5 組有序去重頂層 Tag（`1 → 5`）與全數端點揭露，以及 `/swagger-ui/index.html` 可用性。

---

## 三、能力邊界摘要（Pull 模式分工）

| 職責歸屬 | 負責項目 |
| --- | --- |
| **本模組負責** | 建桶與參數保護、AOP 雙向攔截／入隊／拒絕／例外回補、程式化批次分流與 Queue-First 純入隊削峰、分散式鎖、動態排程表與 `ScheduleSyncJob` 差異同步、Per-Bucket 定時補發與超時回收、配額原子認領（`claimQueuedRequests`）、狀態記帳（`DONE`/`ERROR`/`DEAD`）、即時監控查詢與 OpenAPI 規格 |
| **宿主子專案負責** | 決定哪些方法掛上 `@FlowControl` 或呼叫批次入口、針對各業務 Bucket 撰寫實作 `PullConsumerJob` 的消費排程呼叫 `claimQueuedRequests`、依 `classType` 與 `content` 反序列化並呼叫實際業務邏輯、回報 `markRequestDone` / `markRequestFailed`，以及保護管理端點存取權限 |
| **後續演進項目** | `BL-02` 階段二：尖峰／離峰時段自動調參規則（`BL-01`、`BL-02` 階段一、`BL-03`、`BL-04` 均已實作，詳見 [backlog.md](../planning/backlog.md)） |

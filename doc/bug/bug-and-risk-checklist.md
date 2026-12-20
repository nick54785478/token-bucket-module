# Token Bucket Module — Bug 與潛在風險清單

> **模組定位**：可嵌入子專案使用的**分散式流量控制附加模組**（支援「外對內」保護自身 API 與「內對外」保護下游外部 API，不以業務 Domain 專案角度評估）  
> **盤點範圍**：`token-bucket-module` 完整原始碼、設定檔與測試  
> **更新日期**：2026-12-20  
> **複查結案狀態**：**17 / 18 項已完全修復並由 41 支 BDD 自動化測試驗證通過**；僅 `OPS-01` 保留本機 MSSQL 開發用環境變數預設值（索引與雙資料庫相容均已修復）

---

## 一、總覽清單

| 編號 | 嚴重度 | 分類 | 問題摘要 | 相關檔案 | 狀態 |
| --- | :---: | --- | --- | --- | :---: |
| **BUG-01** | P0 | 核心限流 | AOP 未取得 Token 排隊後仍放行原方法，限流失效且重複執行 | `FlowControlAspect.java` | ✅ 已修復 |
| **BUG-02** | P0 | 核心限流 | 初次補充 Token 時 `lastRefillTime == null` 必發 `NullPointerException` | `TokenBucketManagerAdapter.java` | ✅ 已修復 |
| **BUG-03** | P0 | 分散式鎖 | `INSERT` 主鍵衝突直接回滾，`updateIfExpired` 永遠無法搶佔過期鎖 | `DistributeLockManagerAdapter.java`、`DistributedLock.java` | ✅ 已修復 |
| **BUG-04** | P0 | 分散式佇列 | 排程未還原實際請求內容，且缺乏 `PROCESSING` 狀態與失敗重試上限 | `ProcessFlowJob.java`、`RequestStatus.java`、`RequestQueueRepository.java` | ✅ 已修復 |
| **BUG-05** | P1 | 邊界防呆 | `dequeueRequests` 缺少 `bucket == null` 與 `tokenCount <= 0` 防呆 | `RequestQueueManagerAdapter.java` | ✅ 已修復 |
| **BUG-06** | P1 | 監控查詢 | 查無 Bucket 會 NPE、`requestNum` 誤取單頁筆數、時間誤用 12 小時制 | `TokenBucketQueryService.java`、`TokenBucketAssembler.java` | ✅ 已修復 |
| **BUG-07** | P1 | 工具類 | `DateTransformUtil.transformStringToLocalDateTime` 參數傳錯必拋例外 | `DateTransformUtil.java` | ✅ 已修復 |
| **BUG-08** | P1 | 執行緒安全 | `BaseDataTransformer` 共用非執行緒安全的靜態 `SimpleDateFormat`（已移除 `ModelMapper` 與此類，改採原生 Java Assembler） | `TokenBucketAssembler.java`、`DateTransformUtil.java` | ✅ 已移除改寫 |
| **BUG-09** | P1 | 序列化 | `JsonParseUtil` 無法注入 Spring `ObjectMapper` 且吞掉序列化例外（已升級為 `PayloadSerializerPort` + `JacksonPayloadSerializerAdapter`） | `PayloadSerializerPort.java`、`JacksonPayloadSerializerAdapter.java` | ✅ 已升級替換 |
| **DIST-01** | P0 | 分散式併發 | Token 扣減吞掉樂觀鎖衝突造成超額放行；鎖 TTL 僅 5 秒易過期重入 | `TokenBucketCommandService.java`、`TokenBucketManagerAdapter.java`、`ProcessFlowJob.java` | ✅ 已修復 |
| **DIST-02** | P1 | 分散式時鐘／排程 | Cron 每分鐘觸發搭配 `now.isAfter(nextRefillTime)` 易漏補；混用 JVM 本地時間與 DB UTC 時間 | `TokenBucketManagerAdapter.java`、`DistributeLockManagerAdapter.java`、`DistributedLockRepository.java` | ✅ 已修復 |
| **DIST-03** | P1 | 分散式初始化 | `token_bucket.bucket_name` 缺唯一約束，多節點同時啟動會建立重複桶 | `TokenBucket.java`、`TokenBucketManagerAdapter.java` | ✅ 已修復 |
| **DIST-04** | P2 | 分散式排程 | Quartz 啟動強制刪建 Job 在 JDBC JobStore 下具競態風險；工廠與監聽器未生效 | `JobConfigurationFactory.java`、`SpringJobFactory.java`、`GlobalScheduleJobListener.java`、`ScheduleJobRegistrar.java` | ✅ 已修復 |
| **MOD-01** | P1 | 模組可嵌入性 | 引入子專案會發生 Bean / 路由 / 設定衝突（已移除 `CustomAuditorAware`、補上 AutoConfiguration、`/flow-control/*` 前綴與雙 JAR 打包） | `FlowControlAutoConfiguration.java`、`TokenBucketController.java`、`pom.xml` | ✅ 已修復 |
| **MOD-02** | P1 | 雙向限流擴充 | 切入點、桶名、請求型別與排程重送皆硬編碼，無法支援多桶與外對內／內對外雙向掛載 | `FlowControlAspect.java`、`ProcessFlowJob.java`、`FlowScheduleSynchronizer.java`、`PullConsumerJob.java` | ✅ 已修復 |
| **OPS-01** | P2 | 安全性／DB 效能 | 設定檔含明碼帳密與 `ddl-auto=update`；高度綁定 MSSQL 原生語法且缺關鍵索引 | `application.properties`、`schema-mssql.sql`、`QueuedRequest.java`、`RequestQueueRepository.java` | ⚠️ 核心已修（本機預設值保留） |
| **OPS-02** | P2 | 健壯性／觀測性 | 缺少參數邊界驗證與統一例外處理、多處混用 `System.out.println` | `TokenBucket.java`、`FlowControlExceptionHandler.java` | ✅ 已修復 |
| **TEST-01** | P2 | 測試品質 | 缺乏任何單元／整合測試與併發驗證，且無隔離測試環境設定 | `src/test/**`（41 支 Gherkin BDD 測試） | ✅ 已修復 |

---

## 二、嚴重功能性 Bug（P0 / P1）

### ✅ BUG-01：`FlowControlAspect` 未取得 Token 排隊後仍繼續執行原方法
- **修復結果**：已改寫 `FlowControlAspect.handle`，未取得 Token 時依策略拋出 `FlowControlRejectedException`（429）或寫入佇列後直接返回 `null` 中止原方法；放行後拋錯依 `refundOnException=true` 原子回補 1 枚並原樣重拋。
- **位置**：`src/main/java/com/example/demo/presentation/aspect/FlowControlAspect.java`（L46–L88）
- **現象與成因**：
  1. `checkAndProcessRequestData(command)` 回傳 `void`，即使 `acquired == false` 並將請求寫入 `queued_request`，`handle()` 依然無條件執行 `joinPoint.proceed()`。
  2. `catch (Exception e)` 註解寫「執行後續流程發生例外，回補 Token」，但未實作回補邏輯，且直接 `return null` 吞掉例外，使呼叫端（`TestController`）仍回傳 `200 OK`。
  3. L53 直接強制轉型 `(SendRequestCommand) args[0]`，沒有檢查參數陣列長度與型別。
- **影響**：限流完全失效，且超額請求會被**立即執行一次 + 排程再處理一次**（雙重執行）。
- **建議修正**：
  - 讓檢核方法回傳是否放行；未取得 Token 時寫入佇列後**中斷原方法執行**（依策略回傳已排隊結果或拋出限流例外，不再呼叫 `joinPoint.proceed()`）。
  - 執行原方法發生例外時，決定是否回補 Token，並將原例外重新拋出而非吞掉回傳 `null`。

---

### ✅ BUG-02：`TokenBucketManagerAdapter.fillTokensByInterval` 初次補充 Token 必拋 `NullPointerException`
- **修復結果**：已改為優先判斷 `lastRefillTime == null` 並以 `refillFirstTimeCas` 原子完成初次補發，徹底消除 NPE。
- **位置**：`src/main/java/com/example/demo/infrastructure/adapter/TokenBucketManagerAdapter.java`（L172–L190）
- **現象與成因**：
  - `TokenBucket.create()` 未初始化 `lastRefillTime`，新建立的桶該欄位為 `null`。
  - `fillTokensByInterval()` 在 L182 先呼叫 `lastRefillTime.plusMinutes(bucket.getRefillIntervalMinutes())`，直到 L185 才檢查 `lastRefillTime == null`。
- **影響**：新桶建立後（且初始 `tokenCount = 0`），每次排程呼叫補發都會 NPE 失敗，令牌桶永遠補不到第一個 Token。
- **建議修正**：先判斷 `lastRefillTime == null`，為 `null` 時直接認定 `needRefill = true`，不要對 `null` 呼叫 `plusMinutes()`。

---

### ✅ BUG-03：`DistributeLockManagerAdapter.acquireLock` 無法搶佔過期鎖且存在交易回滾與主鍵約束問題
- **修復結果**：已改為兩階段獨立 `REQUIRES_NEW` 交易（先執行 `updateIfExpiredOrOwned` 搶佔過期鎖，無可搶佔時再新交易 `insert` 並擷取主鍵衝突回傳 `false`）；並移除 `DistributedLock` 上多餘的 `@UniqueConstraint`。
- **位置**：
  - `src/main/java/com/example/demo/infrastructure/adapter/DistributeLockManagerAdapter.java`（L30–L52）
  - `src/main/java/com/example/demo/infrastructure/persistence/distribute/entity/DistributedLock.java`（L21）
  - `src/main/java/com/example/demo/infrastructure/persistence/distribute/repository/DistributedLockRepository.java`（L20–L45）
- **現象與成因**：
  1. `ProcessFlowJob` 每次執行都產生全新的隨機 `ownerId`（`UUID.randomUUID()`），導致 L38 的 `findByLockKeyAndOwnerId(lockKey, ownerId)` 永遠查不到其他節點持有的鎖而回傳 `null`，必定進入 L40 執行 `INSERT`。
  2. 若 `lock_key` 已存在（無論是否過期），`INSERT` 會觸發主鍵衝突例外並使整個 `@Transactional` 回滾，**L45 的 `updateIfExpired` 永遠執行不到**。
  3. 即使 `INSERT` 成功，程式也沒有提早 `return true`，仍會多執行一次 `updateIfExpired`。
  4. `DistributedLock` L21 的 `@UniqueConstraint(columnNames = { "lockKey" })` 誤寫 Java 屬性名 `lockKey`（實際欄位名為 `lock_key`），且 `lock_key` 已是 `@Id` 主鍵，該設定多餘且在部分 JPA 實作建表時會報錯。
- **影響**：分散式環境下若任一節點異常當機未釋放鎖，其他節點無法透過 `updateIfExpired` 搶佔，整個流量排程會死鎖長達 2 小時，直到 `CleanExpiredLocksJob` 清除。
- **建議修正**：
  - 改為先嘗試 `updateIfExpired` 搶佔過期鎖；若更新筆數為 `0`，再用獨立交易或 MSSQL 原子 `MERGE` 嘗試插入新鎖，擷取主鍵衝突後安全回傳 `false`。
  - 移除 `DistributedLock` 上錯誤且多餘的 `@UniqueConstraint`。

---

### ✅ BUG-04：`ProcessFlowJob` 未還原排隊請求內容，且缺乏 `PROCESSING` 狀態與失敗重試上限
- **修復結果**：已轉型為 Pull 模式並補齊 `PROCESSING` / `DEAD` 狀態、`retryCount` / `maxRetries`、`processing_started_at` 超時回收與終態保留，以及透過 `PayloadSerializerPort` 依 `classType` 安全反序列化還原。
- **位置**：
  - `src/main/java/com/example/demo/presentation/schedule/ProcessFlowJob.java`（L103–L125）
  - `src/main/java/com/example/demo/infrastructure/persistence/queue/vo/RequestStatus.java`（L3–L5）
  - `src/main/java/com/example/demo/infrastructure/persistence/queue/repository/RequestQueueRepository.java`（L20–L27）
- **現象與成因**：
  1. 取出 `QueuedRequest` 清單後只呼叫無參數的 `applicationService.process()`，未反序列化 `request.getContent()` 與 `request.getClassType()` 還原原本請求。
  2. `fetchNextBatchForProcess` 的 `UPDLOCK, READPAST, ROWLOCK` 僅在 `tokenBucketCommandService.processAndReturnQueuedRequests()` 的 `@Transactional` 期間有效；交易提交後行鎖即釋放，但實際業務執行與 `markDone()` / `saveAll()` 皆在交易外進行，且取出當下沒有把狀態改為 `PROCESSING`（`RequestStatus` enum 甚至未定義 `PROCESSING`）。
  3. `dequeueRequests` 同時撈取 `PENDING` 與 `ERROR`，沒有 `retryCount`（重試上限）與退避機制（backoff）。
- **影響**：
  - 排隊資料未被真正重送。
  - 若該批次處理耗時超過分散式鎖 TTL（5 秒），另一節點啟動排程時會撈出同一批仍為 `PENDING` 的請求造成**跨節點重複執行**。
  - 持續失敗的請求（Poison Pill）會反覆被撈出消耗 Token，導致正常請求被餓死。
- **建議修正**：
  - 新增 `RequestStatus.PROCESSING`（及終態 `DEAD` / `FAILED`），在取得批次的同一交易內將狀態更新為 `PROCESSING` 再提交；另增加卡死超時回收機制。
  - 增加 `retryCount` / `maxRetries` / `nextRetryAt` 防止有毒請求無限重試。
  - 設計請求重播介面（Handler / Dispatcher），依 `bucketName` + `type` / `classType` 反序列化並執行對應邏輯。

---

### ✅ BUG-05：`RequestQueueManagerAdapter.dequeueRequests` 缺少空值與零值防呆
- **修復結果**：已於 `RequestQueueManagerAdapter.dequeueRequests` 補上 `bucket == null || tokenCount <= 0` 與 `maxCount <= 0` 早退防呆。
- **位置**：`src/main/java/com/example/demo/infrastructure/adapter/RequestQueueManagerAdapter.java`（L84–L89）
- **現象與成因**：
  - 未檢查 `bucket == null`，查無桶時 `bucket.getTokenCount()` 直接拋出 `NullPointerException`。
  - 未檢查 `bucket.getTokenCount() == null || bucket.getTokenCount() <= 0`，無 Token 時仍執行無意義的 `SELECT TOP (0)` 查詢。
- **建議修正**：補上 `if (bucket == null || bucket.getTokenCount() == null || bucket.getTokenCount() <= 0) return Collections.emptyList();`。

---

### ✅ BUG-06：監控查詢 `/monitor` 查無 Bucket 會 NPE、排隊總數錯誤與時間格式錯誤
- **修復結果**：查無桶統一拋出 `TokenBucketNotFoundException`（HTTP 404）、`requestNum` 改取 `totalElements`、時間格式改為 24 小時制 `yyyy-MM-dd HH:mm:ss`（UTC），並補齊 `capacity` 與 `refillIntervalMinutes`。
- **位置**：
  - `src/main/java/com/example/demo/application/service/TokenBucketQueryService.java`（原 `TokenBucketService` 已合併）
  - `src/main/java/com/example/demo/application/assembler/TokenBucketAssembler.java`（L31–L52）
- **現象與成因**：
  1. 傳入不存在的 `bucket` 名稱時，`bucket` 為 `null`，進入 `TokenBucketAssembler` 呼叫 `bucket.getBucketName()` 直接 NPE。
  2. L48 `tokenBucketQueriedData.setRequestNum(pagedData.getNumberOfElements())` 回傳的是「本頁筆數（上限 10）」，而非實際排隊總筆數 `pagedData.getTotalElements()`。
  3. L39、L45 使用 12 小時制 `"yyyy-MM-dd hh:mm:ss"`（小寫 `hh` 且無 AM/PM），下午時間顯示錯誤。
- **建議修正**：補上查無 Bucket 的明確錯誤回應、改用 `pagedData.getTotalElements()`、時間格式改為 `"yyyy-MM-dd HH:mm:ss"`。

---

### ✅ BUG-07：`DateTransformUtil.transformStringToLocalDateTime` 參數傳錯必拋例外
- **修復結果**：已修正為 `LocalDateTime.parse(date, formatter)`，並精簡移除未使用的舊式 `Date`/`Calendar` 死碼。
- **位置**：`src/main/java/com/example/demo/util/DateTransformUtil.java`（L87–L90）
- **現象與成因**：
  - `return LocalDateTime.parse(pattern, formatter);` 誤把 `pattern` 當作待解析字串，應為 `date`。
  - `getFirstDayThisQuarter()` / `getFirstDayThisMonth()` / `getFirstDayThisYear()`（L119–L158）未將時分秒毫秒歸零。
- **建議修正**：修正為 `LocalDateTime.parse(date, formatter)` 並補上空值檢查；若模組內未用到其餘日期工具建議精簡移除，減少維護面。

---

### ✅ BUG-08：`BaseDataTransformer` 共用非執行緒安全的靜態 `SimpleDateFormat`
- **修復結果**：已徹底移除 `ModelMapper`、`BaseDataTransformer` 與 `SimpleDateFormat`，改為原生 Java `TokenBucketAssembler` 與執行緒安全 `DateTimeFormatter`。
- **位置**：`src/main/java/com/example/demo/util/BaseDataTransformer.java`（L36, L60, L68, L76–L100）
- **現象與成因**：
  1. `static` 區塊內建立單一 `SimpleDateFormat` 並跨執行緒共用；高併發下會發生解析錯亂或拋出例外。
  2. 同樣誤用 12 小時制 `"yyyy-MM-dd hh:mm:ss"`。
  3. L76–L81 與 L95–L100 重複註冊兩次 `Long -> String` Converter。
  4. 標註 `@Component` 卻使用 `PRIVATE` 建構子與全靜態方法，設計矛盾。
- **建議修正**：改用 `DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")`，移除重複 Converter 與多餘的 `@Component`。

---

### ✅ BUG-09：`JsonParseUtil` 無法注入 Spring `ObjectMapper` 且吞掉序列化錯誤
- **修復結果**：已移除 `JsonParseUtil`，升級為 `PayloadSerializerPort` + `JacksonPayloadSerializerAdapter`（以 `objectMapper.copy()` 隔離宿主設定、支援 Java 8 時間型別、反序列化前型別檢查，失敗明確拋錯）。
- **位置**：`src/main/java/com/example/demo/util/JsonParseUtil.java`（L24–L40）
- **現象與成因**：
  1. `@Autowired protected static final ObjectMapper mapper = new ObjectMapper();` — Spring 不會對 `static final` 欄位進行注入，實際使用的是未註冊 `JavaTimeModule` 的原生 `ObjectMapper`，遇到子專案 DTO 常見的 `LocalDateTime` / `Instant` / `LocalDate` 會序列化失敗。
  2. 序列化失敗時只印 log 並回傳空字串 `""`，導致損毀資料被寫入 `queued_request.content`。
- **建議修正**：改由 Spring Bean 注入宿主專案的 `ObjectMapper`（或明確註冊 `JavaTimeModule`），並在序列化／反序列化失敗時拋出例外。

---

## 三、分散式環境核心風險（P0 / P1 / P2）

### ✅ DIST-01：Token 扣減吞掉樂觀鎖衝突造成超額放行；分散式鎖 TTL 過短易重入
- **修復結果**：扣減改採資料庫原子條件更新 `WHERE token_count >= :n`、`claimQueuedRequests` 嚴格依實際扣得數裁切認領清單、`ProcessFlowJob` 移除 `Thread.sleep(1000)` 並將鎖範圍收斂至純 DB 短交易（TTL 預設 30 秒）。
- **位置**：
  - `src/main/java/com/example/demo/application/service/TokenBucketCommandService.java`（L19–L32）
  - `src/main/java/com/example/demo/infrastructure/adapter/TokenBucketManagerAdapter.java`（L67–L112）
  - `src/main/java/com/example/demo/presentation/schedule/ProcessFlowJob.java`（L43–L68）
- **問題說明**：
  1. `TokenBucketCommandService.processAndReturnQueuedRequests()` 中，若排程在 `acquireTokens()` 時與即時請求（`FlowControlAspect.acquireToken()`）同時修改同一筆 `TokenBucket`，`acquireTokens()` 會吞掉 `ObjectOptimisticLockingFailureException` 並回傳 `0`，但 `processAndReturnQueuedRequests()` **沒有檢查回傳值**，仍把全部 `dequeueRequests` 交給排程執行，造成**未扣到 Token 卻超額放行**。
  2. `acquireToken()` 缺少 `@Transactional` 與樂觀鎖重試機制（或 DB 原子條件更新），高併發多節點同時打進來時，即使桶內還有大量 Token，仍會因版本衝突大量失敗而誤排進 Queue。
  3. `ProcessFlowJob` 分散式鎖 TTL 固定僅 **5 秒**（L45），但 `finally` 又固定 `Thread.sleep(1000)`（L59）。分散式環境中若呼叫外部 API 的批次處理耗時超過 5 秒（如網路慢、批次量多），鎖會提早過期被其他節點搶走造成重疊執行；若釋放鎖時原本的鎖已被他節點搶佔，則依賴 `ownerId` 避免誤刪（這點設計正確，但執行期間仍已重疊）。
- **建議**：
  - Token 扣減改用資料庫原子條件更新（`UPDATE token_bucket SET token_count = token_count - :n WHERE bucket_name = :name AND token_count >= :n`），或在明確重試機制下確認實際扣得數量後才放行對應筆數。
  - 鎖的範圍應縮短至「補 Token + 鎖定/標記 `PROCESSING`」這個純 DB 短交易內（數十毫秒內完成），**不要持著分散式鎖去呼叫慢速外部 API**，同時移除 `Thread.sleep(1000)`。

---

### ✅ DIST-02：排程週期漂移漏補 Token 與跨節點時鐘基準不一致
- **修復結果**：全模組統一注入 UTC `Clock`，導入 `refill-tolerance-seconds`（預設 5 秒）誤差容許、單次固定補 1 份平滑補水（防停機暴衝）與 `last_refill_time` CAS 防重複補發。
- **位置**：
  - `src/main/java/com/example/demo/config/registration/ScheduleJobRegistrar.java`（L54–L55）
  - `src/main/java/com/example/demo/infrastructure/adapter/TokenBucketManagerAdapter.java`（L179–L190）
  - `src/main/java/com/example/demo/infrastructure/adapter/DistributeLockManagerAdapter.java`（L33–L45）
  - `src/main/java/com/example/demo/infrastructure/persistence/distribute/repository/DistributedLockRepository.java`（L26）
- **問題說明**：
  1. **排程漏補**：Cron 每分鐘觸發（`0 0/1 * * * ?`），`refillIntervalMinutes = 1`。若第 1 輪於 `12:01:00.150` 寫入 `lastRefillTime`，第 2 輪於 `12:02:00.050` 觸發檢查 `now.isAfter(nextRefillTime)` 會得到 `false` 而跳過補發，導致實際補發間隔變成 **2 分鐘一次（速率減半）**。
  2. **跨節點時間基準混用**：專案同時混用了三種時間來源——`TokenBucket` 用各節點 JVM 本地時區 `LocalDateTime.now()`、`DistributeLockManagerAdapter` 用各節點 JVM UTC `Instant.now()`、`DistributedLockRepository.insert` 用資料庫 `GETUTCDATE()`。分散式多節點若存在時鐘偏移（Clock Skew）或容器時區設定不一致，會導致鎖提早過期、無法搶佔或 Token 重複／延遲補充。
- **建議**：
  - 統一使用**資料庫時間**（如 `SYSUTCDATETIME()`）作為分散式鎖與補發判定的單一時間基準，或全體統一 UTC `Instant` 並改用「經過區間數」計算補發量（同時對齊時間槽或容許些微排程誤差）。

---

### ✅ DIST-03：`token_bucket.bucket_name` 缺少唯一約束，多節點啟動會建立重複桶
- **修復結果**：`TokenBucket` 已加上 `uk_token_bucket_name` 唯一約束，並於 `TokenBucketManagerAdapter.generateTokenBucket` 擷取併發建立衝突安全略過。
- **位置**：
  - `src/main/java/com/example/demo/infrastructure/persistence/bucket/entity/TokenBucket.java`（L37–L38）
  - `src/main/java/com/example/demo/infrastructure/adapter/TokenBucketManagerAdapter.java`（L38–L54）
- **問題說明**：
  - `bucket_name` 欄位沒有 `unique = true`。
  - 多節點同時啟動時，`TokenBucketRegistrar` 的「先查再存」會產生競態而插入多筆同名 `flow-control` 資料，導致後續所有 `findByBucketName(...)` 拋出 `IncorrectResultSizeDataAccessException` 使整個模組癱瘓。
- **建議**：在 `token_bucket.bucket_name` 加上 `UNIQUE` 約束，並於啟動註冊時擷取唯一鍵衝突（視為已由其他節點建立完成）。

---

### ✅ DIST-04：Quartz 多節點排程覆蓋風險與未生效元件
- **修復結果**：`overwrite-existing-jobs` 預設改為 `false`、統一套用 `MISFIRE_INSTRUCTION_DO_NOTHING`、`SpringJobFactory` 與 `GlobalScheduleJobListener` 皆已掛載生效、`CleanExpiredLocksJob` 交易已收斂於 Adapter 層。
- **位置**：
  - `src/main/java/com/example/demo/infrastructure/quartz/factory/JobConfigurationFactory.java`（L51–L52, L77–L81）
  - `src/main/java/com/example/demo/infrastructure/quartz/factory/SpringJobFactory.java`
  - `src/main/java/com/example/demo/infrastructure/quartz/listener/GlobalScheduleJobListener.java`
  - `src/main/java/com/example/demo/config/registration/ScheduleJobRegistrar.java`（L44–L46）
  - `src/main/java/com/example/demo/presentation/schedule/CleanExpiredLocksJob.java`（L23–L27）
- **問題說明**：
  1. `JobConfigurationFactory.registerSchedule` 每次啟動都會 `if (checkExists) deleteJob` 再重建；若子專案使用 Quartz **JDBC Cluster JobStore**，多節點滾動重啟時會互相刪除並中斷正在執行的排程。
  2. `SpringJobFactory` 未掛載到 `SchedulerFactoryBean`；`GlobalScheduleJobListener` 已實作但 `registerJobListeners()` 為空，從未生效。
  3. `buildCronTrigger` 在無 cron 分支重複呼叫了兩次 `.startNow()`。
  4. `CleanExpiredLocksJob` 直接在 Quartz Job 方法標註 `@Transactional`（應收斂在 Adapter / Service 層）。

---

## 四、作為可複用「附加模組」的設計與整合風險（P1）

### ✅ MOD-01：嵌入子專案時會引發的 Bean、設定、路由與打包衝突
- **修復結果**：已移除 `CustomAuditorAware` 與 `@EnableJpaAuditing`、新增 `FlowControlAutoConfiguration` + `@ConditionalOnMissingBean`、統一掛載 `/flow-control/*` 可設定路由前綴、示範碼以 `flow-control.sample.enabled` 條件隔離，並於 `pom.xml` 加上 `exec` classifier 同時產出標準可依賴 JAR。
- **位置**：
  - `src/main/java/com/example/demo/config/auditing/CustomAuditorAware.java`
  - `src/main/java/com/example/demo/presentation/rest/TokenBucketController.java`
  - `src/main/java/com/example/demo/TokenBucketModuleApplication.java`、`TestController.java`、`ApplicationService.java`
  - `pom.xml`、`src/main/resources/application.properties`
- **問題說明**：
  1. **JPA Auditing 衝突**：`CustomAuditorAware` 直接標了 `@Configuration` + `@EnableJpaAuditing` 且實作 `AuditorAware<String>` 回傳 `"SYSTEM"`。子專案若已有自己的審計設定或 `AuditorAware` Bean，引入本模組會直接啟動失敗或覆蓋子專案的使用者審計資訊。
  2. **缺少 Spring Boot Auto-Configuration 與條件裝配**：沒有使用 `@AutoConfiguration`、`@ConditionalOnMissingBean`、`@ConditionalOnProperty` 與 `@ConfigurationProperties`（例如讓子專案可透過 `application.yml` 切換開關、設定各 Bucket 參數與 Cron）。
  3. **路由衝突**：`TokenBucketController` 的 `/monitor` 沒有模組前綴（如 `/flow-control/monitor`）也沒有開關，極易與子專案既有的監控路由衝突。
  4. **套件與打包不適合作為相依模組**：目前 package 為 `com.example.demo`，且 `TokenBucketModuleApplication`、`TestController`、`ApplicationService` 與核心模組混在同一個 `src/main`；`pom.xml` 使用 `spring-boot-maven-plugin` 預設會打出不可被依賴的 executable fat jar（且包含 `application.properties` 與固定 DB 設定，會干擾子專案）。

---

### ✅ MOD-02：雙向限流（外對內／內對外）的攔截與重送機制高度硬編碼
- **修復結果**：已實作通用 `@FlowControl`（支援多桶與 `QUEUE`/`REJECT`）、批次分流與 Queue-First 程式化入口、`flow_control_schedule` 動態排程表 + `FlowScheduleSynchronizer`（Diff-Only 同步）與 `PullConsumerJob` 白名單機制。
- **位置**：
  - `src/main/java/com/example/demo/presentation/aspect/FlowControlAspect.java`（L42, L53, L77, L82）
  - `src/main/java/com/example/demo/presentation/schedule/ProcessFlowJob.java`（L47, L105, L113）
  - `src/main/java/com/example/demo/config/registration/TokenBucketRegistrar.java`（L29）
- **問題說明**：
  1. `@Pointcut` 寫死在 `ApplicationService.sendRequest(..)`、`bucketName` 寫死 `"flow-control"`、參數寫死轉型為 `SendRequestCommand`，子專案無法掛載到自己的 Controller（外對內）或外部 API Client / Service（內對外）。
  2. **外對內 vs 內對外的策略差異未區分**：
     - **外對內（同步 HTTP API）**：若超限通常是快速拒絕（`429 Too Many Requests`）或回傳非同步受理單號（`202 Accepted` + 排隊）。
     - **內對外（呼叫外部 API）**：常見需依目標外部系統分桶（多 Bucket）、超限時入隊由排程限速補打，且每個 Bucket 對應不同的請求 payload 與重送處理器。
  3. 目前 `ProcessFlowJob` 只跑單一硬編碼桶 `"flow-control"`，無法自動巡檢所有已註冊的 Bucket 或為每個 Bucket 獨立鎖定與執行各自的重送 Handler。
- **建議**：
  - 提供自訂註解（如 `@FlowControl(bucket = "...", mode = REJECT | QUEUE)`）作為 AOP 切入點，支援 SpEL 或設定檔動態指定多組 Bucket。
  - 定義可擴充的 SPI 介面（例如 `QueuedRequestHandler`），由子專案實作各 `bucket` / `type` 對應的重送邏輯，讓排程依註冊表分派執行。

---

## 五、維運、資料庫與測試缺口（P2）

### ⚠️ OPS-01：資料庫明碼帳密、MSSQL 強耦合與缺乏關鍵索引
- **修復結果**：已補齊 3 組關鍵索引與 `schema-mssql.sql`（含 Unicode `NVARCHAR`）、提供 `MSSQL`/`STANDARD` 雙資料庫方言相容並以環境變數注入連線參數；**惟 [application.properties](../../src/main/resources/application.properties) 為便於本機 MSSQL 測試，目前仍保留 `Root@123456`、`trustServerCertificate:true` 與 `ddl-auto:create` 作為 fallback 預設值（正式環境請務必透過環境變數覆寫或清空預設密碼並改為 `validate`）**。
- **位置**：
  - `src/main/resources/application.properties`（L4–L13）
  - `src/main/java/com/example/demo/infrastructure/persistence/queue/entity/QueuedRequest.java`（L53, L56）
  - `src/main/java/com/example/demo/infrastructure/persistence/queue/repository/RequestQueueRepository.java`（L20–L27）
  - `src/main/java/com/example/demo/infrastructure/persistence/distribute/repository/DistributedLockRepository.java`（L24–L28）
- **問題說明**：
  1. `application.properties` 含明碼 `sa` / `Root@123456`、`ddl-auto=update` 與 `trustServerCertificate=true`（作為模組不應自帶預設帳密與強制 DDL 策略，應由子專案提供 DataSource 並提供標準建表 SQL / Flyway migration script）。
  2. `nvarchar(max)`、`TOP (:amount)`、`WITH (UPDLOCK, READPAST, ROWLOCK)`、`GETUTCDATE()` 全為 MSSQL 專屬語法，若子專案使用 PostgreSQL / MySQL / Oracle，或於本機用 H2 跑測試，皆無法直接使用。
  3. 核心資料表缺少必要索引，高流量下排程輪詢將退化為全表掃描：
     - `token_bucket(bucket_name)`（UNIQUE）
     - `queued_request(bucket_name, status, created_date)`
     - `distributed_lock(expires_at)`

---

### ✅ OPS-02：缺少領域不變條件驗證、統一錯誤處理與不當標準輸出
- **修復結果**：`TokenBucket` 與各 CommandService 已補齊完整邊界驗證，新增模組隔離 `FlowControlExceptionHandler`（400/404/409/429），核心類別全面改用 SLF4J（僅測試用模擬外呼示範類 `SampleExternalApiApplicationService` 依需求保留 `System.out.println`）。
- **位置**：
  - `src/main/java/com/example/demo/infrastructure/persistence/bucket/entity/TokenBucket.java`（L95–L118）
  - `src/main/java/com/example/demo/application/service/TokenBucketCommandService.java`（L21）
  - `src/main/java/com/example/demo/application/service/ApplicationService.java`（L17–L25）
- **問題說明**：
  - `TokenBucket` 未檢核 `capacity > 0`、`refillAmount >= 0`、`refillIntervalMinutes > 0`、`tokenCount >= 0` 等合法邊界。
  - 多處使用 `System.out.println` 取代 SLF4J Logger。

---

### ✅ TEST-01：缺乏單元測試、整合測試與多執行緒併發驗證
- **修復結果**：已建立 H2 隔離測試環境（`application-test.properties`）與 9 類共 **41 支 Gherkin BDD 測試**（涵蓋 30 執行緒高併發扣減、CAS 併發補水、平滑補水防暴衝、動態調參、動態排程同步、批次削峰、OpenAPI 與示範 API），全數 `BUILD SUCCESS`。
- **位置**：`src/test/java/com/example/demo/TokenBucketModuleApplicationTests.java`
- **問題說明**：
  - 目前僅有預設空的 `contextLoads()`，且無隔離測試設定（如 H2 / Testcontainers），未啟動本機 MSSQL 時連專案測試都無法執行。
  - 缺乏關鍵場景驗證：高併發搶 Token 不超扣、分散式鎖互斥與過期搶佔、AOP 放行／排隊／例外回補、排程補發與佇列狀態流轉、監控查詢邊界條件。

---

## 六、建議修正順序

1. **第一階段（修核心 P0 Bug）**：`BUG-01`、`BUG-02`、`BUG-03`、`BUG-04`、`DIST-01`。
2. **第二階段（補齊分散式一致性與工具類修復）**：`BUG-05` ~ `BUG-09`、`DIST-02`、`DIST-03`、`DIST-04`。
3. **第三階段（可嵌入模組化改造與測試覆蓋）**：`MOD-01`、`MOD-02`、`OPS-01`、`OPS-02`、`TEST-01`。

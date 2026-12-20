# 動態調整 TokenBucket 參數設計規格（高峰／離峰彈性調參）

> **文件狀態**：階段一已實作並通過測試（對應 Backlog `[BL-02]`）；階段二（時段自動切換）規劃中  
> **適用架構**：分散式多節點 Pull 模式令牌桶限流模組  
> **建立日期**：2026-12-10

---

## 一、需求背景與典型情境

在實際營運環境中，系統負載會隨時間劇烈變化，固定寫死在設定檔中的 `capacity`、`refillAmount` 與 `refillIntervalMinutes` 難以同時兼顧「尖峰保護」與「離峰消化效率」。本設計旨在讓令牌桶核心參數具備**免重啟、跨節點即時生效**的動態調整能力。

| 情境 | 調整動作 | 預期效果 |
| --- | --- | --- |
| **1. 系統高峰限縮（Peak Protection）** | 調降 `capacity`、調降 `refillAmount`、拉長 `refillIntervalMinutes`（並可選擇立即裁切超出新上限的現有 `tokenCount`） | 立刻壓低瞬間突發流量上限與單位時間放行速率，將超額請求導向 `queued_request` 保護本地與下游系統 |
| **2. 系統離峰加速（Off-Peak Drain）** | 調高 `capacity`、提高 `refillAmount`、縮短 `refillIntervalMinutes` | 系統負載低時放大配額，讓 Pull 消費排程快速消化白天積壓的排隊請求 |
| **3. 緊急止血／熔斷（Circuit Freeze）** | 將 `refillAmount` 暫時設為 `0` 並清空現有 `tokenCount` | 下游故障時立即停止放行新請求（全數平穩入隊保存不遺失），待下游恢復後再調回正常參數 |
| **4. 週期性時段自動切換（Scheduled Policy）** | 預先配置每日尖峰／離峰時段規則（例如 09:00–18:00 高峰、18:00–09:00 離峰） | 不需人工介入，由背景策略任務依時段自動切換各桶限流規格 |

---

## 二、可動態調整的參數範圍

| 參數 | 對應欄位 | 合法範圍 | 動態調整意義 |
| --- | --- | --- | --- |
| **最大容量** | `capacity` | `> 0` | 控制桶內最多能累積的突發流量（Burst 上限） |
| **每次補發量** | `refill_amount` | `>= 0`（`0` 代表暫停補水） | 控制每個補發週期新增的請求配額 |
| **補發時間間隔** | `refill_interval_minutes` | `>= 1`（分鐘） | 控制每幾分鐘補發一次 Token |
| **縮容裁切模式** | 請求參數 `clampCurrentTokens`（Boolean，預設 `true`） | `true` / `false` | 當新 `capacity < 目前 token_count` 時，是否立即把現有 `token_count` 壓低至新上限 |
| **重設補發基準** | 請求參數 `resetRefillWindow`（Boolean，預設 `true`） | `true` / `false` | 修改 `refill_interval_minutes` 時，是否將 `last_refill_time` 重設為當下 UTC，避免縮短間隔後一次補發過多歷史區間 |

---

## 三、關鍵分散式與邊界設計

### 1. 嚴禁整列 Entity 覆蓋，必須使用資料庫原子 `UPDATE`
若採用「查詢 `TokenBucket` → 修改屬性 → `repository.save()`」，在讀取與寫回之間若有即時請求同時執行 `decrementTokensAtomically`，整列覆蓋會把已扣除的 `token_count` 蓋回舊值造成**超額放行**。

正確做法為單條資料庫原子更新語句：

```sql
UPDATE token_bucket
SET capacity = :newCapacity,
    refill_interval_minutes = :newRefillIntervalMinutes,
    refill_amount = :newRefillAmount,
    token_count = CASE
        WHEN :clampCurrentTokens = 1 AND token_count > :newCapacity THEN :newCapacity
        ELSE token_count
    END,
    last_refill_time = CASE
        WHEN :resetRefillWindow = 1 THEN :now
        ELSE last_refill_time
    END,
    version = COALESCE(version, 0) + 1
WHERE bucket_name = :bucketName
```

- **優點**：在維持高併發即時扣減正確性的同時，單條語句原子完成縮容裁切與參數切換；所有分散式節點下一毫秒即可讀到最新規則。

### 2. 動態調整 `refillIntervalMinutes` 與 `ProcessFlowJob` 的聯動機制
- `ProcessFlowJob` 的維護排程預設每分鐘（`0 0/1 * * * ?`）觸發一次，每次執行 `fillTokensByInterval(bucketName)` 都會直接從資料庫讀取最新的 `refill_interval_minutes` 並與 `last_refill_time` 比較。
- **因此只要 `ProcessFlowJob` 維持每分鐘巡檢**：
  - 將 `refill_interval_minutes` 從 `1` 分鐘調長為 `5` 分鐘，或從 `5` 分鐘縮短為 `2` 分鐘，**完全不需要重新註冊或修改 Quartz Trigger**，全叢集所有節點會自動在下一分鐘依新間隔生效！
- **縮短間隔時的防暴衝保護（`resetRefillWindow = true`）**：
  - 假設原本間隔為 `10` 分鐘、距離上次補發已過 `8` 分鐘，此時突然改為每 `1` 分鐘補 `10` 個；若不重設 `last_refill_time`，下一輪補發會計算 `8 / 1 = 8` 個區間一口氣補 `80` 個 Token。
  - 透過預設 `resetRefillWindow = true` 將 `last_refill_time` 對齊調整當下，即可確保新間隔從調整後平穩起算。

### 3. 縮容時兩種行為模式對比（`newCapacity < currentTokenCount`）
- **`clampCurrentTokens = true`（硬縮容，高峰保護預設）**：假設桶內原本有 `80` 個 Token，高峰降容至 `20` 時，現有 `token_count` 立刻壓低為 `20`，立即生效保護系統。
- **`clampCurrentTokens = false`（軟縮容，平滑過渡）**：保留既有 `80` 個 Token 讓現有流量自然消耗，耗到 `20` 以下後，後續補發上限才會收斂在 `20`。

---

## 四、分階段實作架構設計

```mermaid
flowchart TD
    A["階段一：即時手動／程式調參<br/>REST Admin API 或 Application Service"] --> C["TokenBucketManagerPort.updateBucketConfig(...)"]
    B["階段二：時段自動調參排程<br/>BucketPolicySwitchJob (讀取 token_bucket_policy)"] --> C
    C --> D["TokenBucketRepository 原子 UPDATE<br/>(更新 capacity / refillAmount / refillIntervalMinutes + 可選縮容裁切)"]
    D --> E["寫入異動稽核紀錄<br/>(bucket_name, before, after, operator, updated_at)"]
    D --> F["ProcessFlowJob 每分鐘讀最新 DB 參數<br/>跨節點即時生效（免重啟、免動 Quartz Trigger）"]
```

### 階段一：即時動態調參與維運控制介面（已實作）
依專案命名與分層規範實作：
- **Command**（`application/shared/command/`）：`UpdateTokenBucketConfigCommand`
  - 欄位：`bucketName`、`capacity`、`refillIntervalMinutes`、`refillAmount`、`clampCurrentTokens`、`resetRefillWindow`
- **Outbound Port**（`application/port/out/TokenBucketManagerPort`）：
  - 新增 `Optional<TokenBucketGottenResult> updateBucketConfig(UpdateTokenBucketConfigCommand command)`
- **Outbound Adapter**（`infrastructure/adapter/TokenBucketManagerAdapter`）：
  - 實作原子更新並輸出調整前後結構化 INFO 稽核日誌；`clearTokens` 亦改為單一原子 SQL 更新。
- **Application Service**（`application/service/TokenBucketCommandService`）：
  - 新增 `updateBucketConfig(UpdateTokenBucketConfigCommand)`（含 `maxCapacityLimit` 安全護欄）、`fillBucketTokens(bucketName, amount)`、`clearBucketTokens(bucketName)`、`listBucketNames()`。
- **管理 REST API**（`presentation/rest/TokenBucketAdminController`，預設啟用，可透過 `flow-control.admin.enabled=false` 關閉）：
  - `GET /flow-control/buckets`：查詢所有已註冊令牌桶名稱清單
  - `POST /flow-control/buckets`：於資料庫註冊建立新令牌桶（HTTP `201`，重複回傳 `409`）
  - `DELETE /flow-control/buckets/{bucketName}`：自資料庫移除令牌桶，並連動清理 `flow_control_schedule` 關聯排程與本地 Quartz 任務
  - `PATCH /flow-control/buckets/{bucketName}/config`：動態更新容量上限、補發間隔、每次補發量
  - `POST /flow-control/buckets/{bucketName}/refill`：手動補充指定數量 Token（不超過容量上限）
  - `POST /flow-control/buckets/{bucketName}/clear`：手動清空桶內 Token（緊急限流熔斷）
  - Request Resource（`presentation/resource/in/`）：`CreateTokenBucketResource`、`UpdateTokenBucketConfigResource`、`RefillTokenBucketResource`
  - Response Resource（`presentation/resource/out/`）：`TokenBucketCreatedResource`、`TokenBucketUpdatedResource`、`TokenBucketDeletedResource`、`TokenBucketListedResource`
  - Assembler（`presentation/assembler/`）：`TokenBucketResourceAssembler`

#### REST API 請求／回應範例
```http
PATCH /flow-control/buckets/flow-control/config
Content-Type: application/json

{
  "capacity": 20,
  "refillIntervalMinutes": 3,
  "refillAmount": 5,
  "clampCurrentTokens": true,
  "resetRefillWindow": true
}
```

```json
{
  "code": "200",
  "message": "更新成功",
  "data": {
    "bucketName": "flow-control",
    "system": "FlowControlService",
    "tokenCount": 20,
    "capacity": 20,
    "refillIntervalMinutes": 3,
    "refillAmount": 5,
    "lastRefillTime": "2026-12-10 01:15:00"
  }
}
```

---

### 階段二（進階）：尖峰／離峰時段自動調參規則表
若希望系統依時間自動切換高峰與離峰規格，可擴充一張策略表 `token_bucket_policy`，搭配一支每分鐘巡檢的 `BucketPolicySwitchJob`（具分散式鎖保護）：

| 欄位 | 型別 | 說明 |
| --- | --- | --- |
| `UUID` | `VARCHAR(36)` PK | 策略唯一主鍵 |
| `bucket_name` | `NVARCHAR(100)` | 目標令牌桶名稱 |
| `policy_name` | `NVARCHAR(100)` | 策略名稱（例如 `PEAK_WEEKDAY`、`OFF_PEAK_NIGHT`） |
| `days_of_week` | `VARCHAR(30)` | 生效星期（例如 `MON,TUE,WED,THU,FRI` 或 `ALL`） |
| `start_time` | `VARCHAR(5)` | 起始時間（`HH:mm`，例如 `09:00`） |
| `end_time` | `VARCHAR(5)` | 結束時間（`HH:mm`，例如 `18:00`；支援跨日如 `22:00`–`06:00`） |
| `capacity` | `INT` | 該時段最大容量 |
| `refill_interval_minutes` | `INT` | 該時段補發間隔（分鐘） |
| `refill_amount` | `INT` | 該時段每次補發量 |
| `clamp_current_tokens` | `BIT` | 切換時是否立即裁切超額現有 Token |
| `priority` | `INT` | 多筆規則重疊時的優先權（數字大者優先，如特殊活動規則覆蓋平日規則） |
| `enabled` | `BIT` | 是否啟用本規則 |

- **冪等切換原則**：`BucketPolicySwitchJob` 比對目前命中的最高優先權規則與 `token_bucket` 現行參數，**僅在參數確實不同時才執行原子更新**，避免每分鐘重複寫入與不斷重設 `last_refill_time`。

---

## 五、安全護欄與維運稽核建議

1. **端點權限控管交由宿主負責**：管理 API 預設啟用（權限控管屬宿主微服務 Spring Security / API Gateway 職責，不需要暴露時可透過 `flow-control.admin.enabled=false` 關閉）。
2. **數值上下限護欄**：可在 `FlowControlProperties` 增設 `maxCapacityLimit`、`minRefillIntervalMinutes` 等邊界保護，防止誤填 `capacity = 999999999` 導致限流失效。
3. **變更稽核（Audit Log）**：每次手動或自動切換參數皆應輸出結構化 INFO 日誌（含 `bucketName`、調整前／後參數、觸發來源），必要時寫入獨立稽核表以便事後回溯。

---

## 六、驗收標準（實作階段檢核清單）

- [x] 動態調降 `capacity` 且 `clampCurrentTokens = true` 時，高出上限的 `token_count` 立刻被原子裁切至新上限；為 `false` 時保留現有餘量。
- [x] 高併發即時扣減與動態調參同時發生時，絕不遺失已扣除的 Token 數量。
- [x] 動態調整 `refillIntervalMinutes`（如 `1 → 5` 或 `5 → 1`）後，`ProcessFlowJob` 無需重啟即可於下一輪依新間隔正確補發。
- [x] `resetRefillWindow = true` 時，縮短補發間隔不會觸發歷史多區間瞬間暴衝補發。
- [x] 傳入非法參數（`capacity <= 0`、超過 `maxCapacityLimit`、`refillIntervalMinutes <= 0`、`refillAmount < 0`）回傳 `400`；查無桶回傳 `404`。
- [ ] 階段二時段策略切換具備冪等性，同一時段內重複巡檢不重複異動資料庫。
- [x] 補齊對應單元測試與 H2 多執行緒整合測試（含 Gherkin BDD 註解，`TokenBucketAdminApiTest`）。

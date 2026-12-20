package com.example.demo.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

import lombok.Data;

/**
 * 流量控制模組外部化配置屬性（設定前綴：{@code flow-control}）
 *
 * <p>
 * 屬於 Configuration Layer，供宿主子專案透過 {@code application.yml} 或 {@code application.properties}
 * 自訂模組總開關、監控與管理端點路徑、資料庫方言模式與 Quartz 排程參數；令牌桶本身之註冊與參數統一由資料庫
 * {@code token_bucket} 表管理，作為跨節點唯一真相來源（Single Source of Truth）。
 * </p>
 */
@Data
@ConfigurationProperties(prefix = "flow-control")
public class FlowControlProperties {

	/** 是否啟用流量控制模組（預設 {@code true}；設為 {@code false} 時 AOP 與排程皆直接略過） */
	private boolean enabled = true;

	/** 監控查詢端點配置（對應 {@code flow-control.monitor.*}） */
	private MonitorProperties monitor = new MonitorProperties();

	/** 管理控制端點配置（對應 {@code flow-control.admin.*}，預設關閉） */
	private AdminProperties admin = new AdminProperties();

	/** 資料庫方言相容模式配置（對應 {@code flow-control.database.*}） */
	private DatabaseProperties database = new DatabaseProperties();

	/** Quartz 排程與分散式鎖相關配置（對應 {@code flow-control.schedule.*}） */
	private ScheduleProperties schedule = new ScheduleProperties();

	/**
	 * 資料庫佇列查詢方言模式
	 *
	 * <p>
	 * 用於切換正式 MSSQL 環境的高效原生行級鎖查詢與測試／非 MSSQL 環境的標準 JPA 悲觀鎖查詢。
	 * </p>
	 */
	public enum DatabaseDialectMode {
		/** 使用 MSSQL 原生行級鎖語法（{@code SELECT TOP ... WITH (UPDLOCK, READPAST, ROWLOCK)}） */
		MSSQL,
		/** 使用標準 JPA 悲觀鎖語法（{@code LockModeType.PESSIMISTIC_WRITE}，相容 H2 等關聯式資料庫） */
		STANDARD
	}

	/**
	 * 監控查詢 REST API 配置（前綴：{@code flow-control.monitor}）
	 */
	@Data
	public static class MonitorProperties {

		/** 是否啟用監控查詢 API（預設 {@code true}；設為 {@code false} 時不載入 {@code TokenBucketController}） */
		private boolean enabled = true;

		/** 監控 API 基礎路徑前綴（預設 {@code /flow-control}，實際查詢路徑為 {@code <basePath>/monitor}） */
		private String basePath = "/flow-control";
	}

	/**
	 * 令牌桶與動態排程維運管理 REST API 配置（前綴：{@code flow-control.admin}）
	 *
	 * <p>
	 * 權限控管屬宿主專案或 API Gateway 職責，因此管理端點預設啟用（仍可透過 {@code flow-control.admin.enabled=false} 關閉）。
	 * </p>
	 */
	@Data
	public static class AdminProperties {

		/** 是否啟用令牌桶與動態排程管理 API（預設 {@code true}） */
		private boolean enabled = true;

		/** 管理控制 API 基礎路徑前綴（預設 {@code /flow-control}，實際管理路徑為 {@code <basePath>/buckets/**}） */
		private String basePath = "/flow-control";

		/** 動態調整 {@code capacity} 時允許設定的最大容量護欄上限（預設 {@code 100000}，防止誤設過大數值） */
		private int maxCapacityLimit = 100000;
	}

	/**
	 * 資料庫相容模式配置（前綴：{@code flow-control.database}）
	 */
	@Data
	public static class DatabaseProperties {

		/** 資料庫查詢方言模式（正式 MSSQL 環境預設 {@link DatabaseDialectMode#MSSQL}；H2 測試環境可設為 {@link DatabaseDialectMode#STANDARD}） */
		private DatabaseDialectMode dialectMode = DatabaseDialectMode.MSSQL;
	}

	/**
	 * Quartz 維護排程與分散式鎖配置（前綴：{@code flow-control.schedule}）
	 */
	@Data
	public static class ScheduleProperties {

		/** 是否啟用 Quartz 系統排程自動註冊（預設 {@code true}；單元／整合測試環境可關閉以手動觸發驗證） */
		private boolean enabled = true;

		/** 全域過期分散式鎖清理排程 Cron 表達式（預設每小時第 15 分觸發 {@code 0 15 * * * ?}） */
		private String cleanLocksCron = "0 15 * * * ?";

		/** 啟動時若同名 Job 已存在是否強制刪除重建（預設 {@code false}，多節點 JDBC JobStore 叢集建議維持關閉） */
		private boolean overwriteExistingJobs = false;

		/** 資料庫分散式鎖存活時間 TTL（單位：秒，預設 30 秒） */
		private long lockTtlSeconds = 30;

		/** 過期鎖清理任務的保留門檻（單位：小時，預設清理過期超過 2 小時的鎖紀錄） */
		private long expiredLockRetentionHours = 2;

		/** 定時補發 Token 的時間容許誤差（單位：秒，預設 5 秒；避免 Cron 提早數百毫秒觸發導致間隔跳輪漏補） */
		private long refillToleranceSeconds = 5;

		/** {@code PROCESSING} 狀態超時回收門檻（單位：秒，預設 300 秒；超過時限將自動回收回 {@code PENDING} 防節點當機卡死） */
		private long processingTimeoutSeconds = 300;

		/** Pull 拉取模式單輪預設認領筆數上限（預設 {@code 50}；設為 {@code <= 0} 表示不限制，僅受可用 Token 數約束） */
		private int defaultClaimBatchSize = 50;

		/** 是否啟用資料庫動態排程同步巡檢（預設 {@code true}；若改用 Quartz JDBC Cluster 可關閉） */
		private boolean syncEnabled = true;

		/** 固定差異同步排程（{@code ScheduleSyncJob}）執行 Cron（預設每 30 秒同步一次） */
		private String syncCron = "0/30 * * * * ?";

		/** 動態排程表允許的最低 Cron 觸發間隔秒數護欄（預設 {@code 10} 秒，防止誤設每秒高頻排程壓垮 DB） */
		private int minScheduleIntervalSeconds = 10;
	}
}

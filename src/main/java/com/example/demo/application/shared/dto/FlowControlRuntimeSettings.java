package com.example.demo.application.shared.dto;

/**
 * 流量控制執行期設定載體（由 {@code config} 層組裝注入，隔離內外層對 {@code config} 的依賴）
 *
 * @param enabled                   是否啟用流量控制攔截與排程
 * @param lockTtlSeconds            分散式鎖存活時間（秒）
 * @param processingTimeoutSeconds  PROCESSING 狀態超時回收門檻（秒）
 * @param refillToleranceSeconds    排程補發時間容許誤差（秒）
 * @param expiredLockRetentionHours 過期分散式鎖清理保留時數（小時）
 * @param useMssqlDialect           是否啟用 MSSQL 原生行級鎖方言查詢
 * @param maxCapacityLimit          動態調參允許的最大容量護欄上限
 * @param defaultClaimBatchSize     Pull 拉取單輪預設認領筆數上限（{@code <= 0} 表示僅受可用 Token 數限制）
 * @param minScheduleIntervalSeconds 動態排程表允許的最低 Cron 觸發間隔秒數護欄（防誤設高頻排程壓垮 DB）
 */
public record FlowControlRuntimeSettings(
		boolean enabled,
		long lockTtlSeconds,
		long processingTimeoutSeconds,
		long refillToleranceSeconds,
		long expiredLockRetentionHours,
		boolean useMssqlDialect,
		int maxCapacityLimit,
		int defaultClaimBatchSize,
		int minScheduleIntervalSeconds) {
}

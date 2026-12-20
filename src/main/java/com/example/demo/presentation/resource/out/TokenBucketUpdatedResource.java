package com.example.demo.presentation.resource.out;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 令牌桶維運更新回應載體（Pure Data Carrier）
 *
 * <p>
 * 用於回傳動態調參、手動補水或手動清空後的最新令牌桶狀態快照。
 * </p>
 *
 * @param code    回應狀態代碼（例如 {@code 200}）
 * @param message 回應說明訊息
 * @param data    更新後的令牌桶設定與狀態資料
 */
@Schema(description = "令牌桶維運更新統一回應載體")
public record TokenBucketUpdatedResource(
		@Schema(description = "回應狀態代碼", example = "200") String code,
		@Schema(description = "回應說明訊息", example = "更新成功") String message,
		@Schema(description = "更新後的令牌桶設定與執行狀態") TokenBucketConfigData data) {

	/**
	 * 令牌桶設定與執行狀態明細載體（Pure Data Carrier）
	 *
	 * @param bucketName            令牌桶名稱
	 * @param system                目標系統名稱
	 * @param tokenCount            目前剩餘可用 Token 數量
	 * @param capacity              令牌桶容量上限
	 * @param refillIntervalMinutes 定時補發間隔（分鐘）
	 * @param refillAmount          每次定時補發數量
	 * @param lastRefillTime        上次補發時間（UTC，24 小時制 {@code yyyy-MM-dd HH:mm:ss}；尚未補發時為 {@code null}）
	 */
	@Schema(description = "令牌桶設定與執行狀態明細")
	public record TokenBucketConfigData(
			@Schema(description = "令牌桶名稱", example = "flow-control") String bucketName,
			@Schema(description = "目標系統名稱", example = "FlowControlService") String system,
			@Schema(description = "目前剩餘可用 Token 數", example = "20") Integer tokenCount,
			@Schema(description = "令牌桶容量上限", example = "20") Integer capacity,
			@Schema(description = "定時補發間隔（分鐘）", example = "3") Integer refillIntervalMinutes,
			@Schema(description = "每次定時補發數量", example = "5") Integer refillAmount,
			@Schema(description = "上次補發時間（UTC 24 小時制 yyyy-MM-dd HH:mm:ss）", example = "2026-12-19 10:50:00") String lastRefillTime) {
	}
}

package com.example.demo.application.shared.exception;

/**
 * 流量超限拒絕例外
 *
 * <p>
 * 當 {@code @FlowControl} 採用 {@code REJECT} 策略且目標令牌桶無可用 Token 時拋出，
 * 由表現層統一轉換為 HTTP 429 Too Many Requests。
 * </p>
 */
public class FlowControlRejectedException extends RuntimeException {

	private final String bucketName;

	/**
	 * 建立流量超限拒絕例外。
	 *
	 * @param bucketName 觸發限流的令牌桶名稱
	 * @param message    錯誤訊息
	 */
	public FlowControlRejectedException(String bucketName, String message) {
		super(message);
		this.bucketName = bucketName;
	}

	/**
	 * 取得觸發限流的令牌桶名稱。
	 *
	 * @return 令牌桶名稱
	 */
	public String getBucketName() {
		return bucketName;
	}
}

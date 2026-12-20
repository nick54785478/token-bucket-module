package com.example.demo.application.shared.exception;

/**
 * 查無指定令牌桶例外
 */
public class TokenBucketNotFoundException extends RuntimeException {

	private final String bucketName;

	/**
	 * 建立查無令牌桶例外。
	 *
	 * @param bucketName 查詢的令牌桶名稱
	 */
	public TokenBucketNotFoundException(String bucketName) {
		super("找不到指定的令牌桶: " + bucketName);
		this.bucketName = bucketName;
	}

	/**
	 * 取得找不到的令牌桶名稱。
	 *
	 * @return 令牌桶名稱
	 */
	public String getBucketName() {
		return bucketName;
	}
}

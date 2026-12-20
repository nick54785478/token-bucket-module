package com.example.demo.application.shared.exception;

/**
 * 令牌桶已存在例外（對應 REST HTTP 409 Conflict）
 *
 * <p>
 * 當透過管理介面或服務嘗試註冊重複名稱的令牌桶時拋出。
 * </p>
 */
public class TokenBucketAlreadyExistsException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final String bucketName;

	/**
	 * 建立令牌桶重複註冊例外。
	 *
	 * @param bucketName 已存在的令牌桶名稱
	 */
	public TokenBucketAlreadyExistsException(String bucketName) {
		super("令牌桶已存在，不可重複註冊: " + bucketName);
		this.bucketName = bucketName;
	}

	/**
	 * 取得衝突的令牌桶名稱。
	 *
	 * @return 令牌桶名稱
	 */
	public String getBucketName() {
		return bucketName;
	}
}

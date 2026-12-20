package com.example.demo.application.shared.dto.bucket;

import java.time.Instant;

/**
 * 令牌桶狀態查詢結果載體（純應用層 DTO，不耦合 JPA Entity）
 *
 * @param uuid                  主鍵識別碼
 * @param bucketName            令牌桶名稱
 * @param system                目標系統名稱
 * @param tokenCount            目前剩餘可用 Token 數
 * @param capacity              桶容量上限
 * @param refillIntervalMinutes 補發間隔（分鐘）
 * @param refillAmount          每次補發量
 * @param lastRefillTime        上次補發時間（UTC）
 */
public record TokenBucketGottenResult(
		String uuid,
		String bucketName,
		String system,
		Integer tokenCount,
		Integer capacity,
		Integer refillIntervalMinutes,
		Integer refillAmount,
		Instant lastRefillTime) {
}

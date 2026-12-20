package com.example.demo.application.shared.dto.queue;

import java.time.Instant;

/**
 * 排隊請求查詢與派發載體（純應用層 DTO，不耦合 JPA Entity）
 *
 * @param uuid                主鍵識別碼
 * @param bucketName          所屬令牌桶名稱
 * @param system              目標系統名稱
 * @param type                請求事件類型
 * @param classType           原始請求物件類別名稱
 * @param content             序列化後的請求內容 JSON
 * @param errorMessage        最近一次失敗錯誤訊息
 * @param status              處理狀態名稱（PENDING / PROCESSING / DONE / ERROR / DEAD）
 * @param retryCount          已重試次數
 * @param maxRetries          最大允許重試次數
 * @param processingStartedAt 開始處理時間（UTC）
 * @param createdDate         建立時間（UTC）
 * @param lastUpdatedDate     最後更新時間（UTC）
 */
public record QueuedRequestGottenResult(
		String uuid,
		String bucketName,
		String system,
		String type,
		String classType,
		String content,
		String errorMessage,
		String status,
		Integer retryCount,
		Integer maxRetries,
		Instant processingStartedAt,
		Instant createdDate,
		Instant lastUpdatedDate) {
}

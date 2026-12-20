package com.example.demo.presentation.resource.in;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 註冊建立新令牌桶請求載體（Pure Data Carrier）
 *
 * <p>
 * 僅作為表現層 JSON 請求反序列化載體，不含任何轉換邏輯；轉換作業一律由
 * {@code TokenBucketResourceAssembler} 負責執行。
 * </p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "註冊建立新令牌桶請求載體")
public class CreateTokenBucketResource {

	/** 令牌桶唯一名稱（對應 {@code @FlowControl(bucket = ...)}，必填） */
	@Schema(description = "令牌桶唯一名稱（對應 @FlowControl 的 bucket 屬性）", example = "flow-control", requiredMode = Schema.RequiredMode.REQUIRED)
	private String bucketName;

	/** 所屬目標系統名稱（選填，未傳時預設沿用 {@code bucketName}） */
	@Schema(description = "所屬目標系統名稱（未填時預設沿用 bucketName）", example = "FlowControlService")
	private String system;

	/** 初始 Token 數量（選填，預設 0，須介於 0 與 {@code capacity} 之間） */
	@Schema(description = "建立時的初始 Token 數量（未填預設 0，須介於 0 與 capacity 之間）", example = "10", defaultValue = "0")
	private Integer initialTokens;

	/** 令牌桶最大容量上限（必填，必須大於 0 且不可超過安全護欄上限） */
	@Schema(description = "令牌桶最大容量上限（必須大於 0，且不可超過 maxCapacityLimit）", example = "100", requiredMode = Schema.RequiredMode.REQUIRED)
	private Integer capacity;

	/** 定時補充 Token 的時間間隔（單位：分鐘，必填且必須大於 0） */
	@Schema(description = "定時補充 Token 的時間間隔（單位：分鐘，必須大於 0）", example = "1", requiredMode = Schema.RequiredMode.REQUIRED)
	private Integer refillIntervalMinutes;

	/** 每次定時補充的 Token 數量（必填，不可小於 0；設為 0 代表暫停自動補水） */
	@Schema(description = "每次定時補充的 Token 數量（不可小於 0；0 表示暫停自動補水）", example = "10", requiredMode = Schema.RequiredMode.REQUIRED)
	private Integer refillAmount;
}

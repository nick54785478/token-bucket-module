package com.example.demo.presentation.resource.in;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 動態更新令牌桶參數請求載體（Pure Data Carrier）
 *
 * <p>
 * 僅作為表現層 JSON 請求反序列化載體，不含任何轉換邏輯；轉換作業一律由
 * {@code TokenBucketResourceAssembler} 負責執行。
 * </p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "動態更新令牌桶參數請求載體")
public class UpdateTokenBucketConfigResource {

	/** 新的令牌桶容量上限（必須大於 0，且不可超過安全上限） */
	@Schema(description = "新的令牌桶容量上限（必須大於 0，且不可超過安全護欄上限）", example = "20", requiredMode = Schema.RequiredMode.REQUIRED)
	private Integer capacity;

	/** 新的定時補發時間間隔（單位：分鐘，必須大於 0） */
	@Schema(description = "新的定時補發時間間隔（單位：分鐘，必須大於 0）", example = "3", requiredMode = Schema.RequiredMode.REQUIRED)
	private Integer refillIntervalMinutes;

	/** 新的每次定時補發 Token 數量（不可小於 0；設為 0 表示暫停補水） */
	@Schema(description = "新的每次定時補發 Token 數量（不可小於 0；設為 0 表示暫停補水）", example = "5", requiredMode = Schema.RequiredMode.REQUIRED)
	private Integer refillAmount;

	/** 當新容量小於現有 Token 數時，是否立即將現有 Token 裁切至新上限（未傳時預設 {@code true}） */
	@Schema(description = "縮容時是否立即將超額現有 Token 裁切至新上限（true=硬縮容，false=軟縮容，預設 true）", example = "true", defaultValue = "true")
	private Boolean clampCurrentTokens;

	/** 是否將上次補發時間重設為調整當下（UTC），避免縮短間隔後瞬間補發多個區間（未傳時預設 {@code true}） */
	@Schema(description = "是否將 lastRefillTime 重設為調整當下 UTC 時間，避免縮短間隔後瞬間暴衝補發（預設 true）", example = "true", defaultValue = "true")
	private Boolean resetRefillWindow;
}

package com.example.demo.application.shared.command;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 動態更新令牌桶參數命令物件（Command）
 *
 * <p>
 * 承載高峰／離峰動態調參所需欄位，支援硬／軟縮容裁切（{@link #clampCurrentTokens}）與
 * 重設補發時間基準（{@link #resetRefillWindow}）。
 * </p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UpdateTokenBucketConfigCommand {

	/** 目標令牌桶名稱 */
	private String bucketName;

	/** 新的令牌桶容量上限（必須大於 0） */
	private Integer capacity;

	/** 新的定時補發時間間隔（單位：分鐘，必須大於 0） */
	private Integer refillIntervalMinutes;

	/** 新的每次補發 Token 數量（不可小於 0；設為 0 表示暫停補水） */
	private Integer refillAmount;

	/** 當新容量小於現有 Token 數時，是否立即將現有 Token 裁切至新容量上限（預設 {@code true}） */
	@Builder.Default
	private boolean clampCurrentTokens = true;

	/** 是否將 {@code lastRefillTime} 重設為調整當下（UTC），避免縮短間隔後瞬間補發過多區間（預設 {@code true}） */
	@Builder.Default
	private boolean resetRefillWindow = true;
}

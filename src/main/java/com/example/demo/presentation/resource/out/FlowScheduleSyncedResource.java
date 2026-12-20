package com.example.demo.presentation.resource.out;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 動態排程差異同步執行結果回應載體（Pure Data Carrier）
 *
 * @param code    回應狀態代碼（例如 {@code 200}）
 * @param message 回應說明訊息
 * @param data    本次差異同步統計明細
 */
@Schema(description = "動態排程差異同步執行結果回應載體")
public record FlowScheduleSyncedResource(
		@Schema(description = "回應狀態代碼", example = "200") String code,
		@Schema(description = "回應說明訊息", example = "同步完成") String message,
		@Schema(description = "本次同步統計結果") SyncSummaryData data) {

	/**
	 * 單次排程差異對齊統計明細（Pure Data Carrier）
	 *
	 * @param registeredCount  本次新註冊筆數
	 * @param rescheduledCount 本次原地更新 Cron 筆數
	 * @param removedCount     本次停用／刪除移除筆數
	 * @param skippedCount     本次設定一致略過筆數
	 * @param failedCount      本次單筆失敗隔離筆數
	 */
	@Schema(description = "單次排程差異對齊統計明細")
	public record SyncSummaryData(
			@Schema(description = "本次新註冊筆數", example = "1") int registeredCount,
			@Schema(description = "本次原地更新筆數", example = "0") int rescheduledCount,
			@Schema(description = "本次移除筆數", example = "0") int removedCount,
			@Schema(description = "本次無差異略過筆數", example = "2") int skippedCount,
			@Schema(description = "本次單筆失敗隔離筆數", example = "0") int failedCount) {
	}
}

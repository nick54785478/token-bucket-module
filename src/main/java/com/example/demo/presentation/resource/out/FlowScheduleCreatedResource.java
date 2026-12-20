package com.example.demo.presentation.resource.out;

import com.example.demo.application.shared.dto.FlowScheduleJobType;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 動態排程建立回應載體（Pure Data Carrier）
 *
 * @param code    回應狀態代碼（例如 {@code 201}）
 * @param message 回應說明訊息
 * @param data    排程定義明細資料
 */
@Schema(description = "動態排程建立統一回應載體")
public record FlowScheduleCreatedResource(
		@Schema(description = "回應狀態代碼", example = "201") String code,
		@Schema(description = "回應說明訊息", example = "建立成功") String message,
		@Schema(description = "新建立的排程定義明細") FlowScheduleData data) {

	/**
	 * 動態排程定義明細載體（Pure Data Carrier）
	 *
	 * @param jobName        排程唯一名稱
	 * @param bucketName     綁定的目標令牌桶名稱
	 * @param jobType        任務類型白名單
	 * @param handlerKey     擴充保留欄位
	 * @param cronExpression Quartz Cron 表達式
	 * @param enabled        啟停開關
	 * @param description    維運備註
	 * @param createdAt      建立時間（UTC 24h）
	 * @param updatedAt      最後異動時間（UTC 24h）
	 */
	@Schema(description = "動態排程定義明細")
	public record FlowScheduleData(
			@Schema(description = "排程唯一名稱", example = "process-flow-external-api") String jobName,
			@Schema(description = "綁定令牌桶名稱", example = "flow-control") String bucketName,
			@Schema(description = "任務類型白名單", example = "BUCKET_MAINTAIN") FlowScheduleJobType jobType,
			@Schema(description = "擴充 Handler 鍵值") String handlerKey,
			@Schema(description = "Quartz Cron 表達式", example = "0 0/1 * * * ?") String cronExpression,
			@Schema(description = "啟停開關", example = "true") boolean enabled,
			@Schema(description = "維運備註") String description,
			@Schema(description = "建立時間（UTC 24h）", example = "2026-12-20 02:50:00") String createdAt,
			@Schema(description = "最後異動時間（UTC 24h）", example = "2026-12-20 02:50:00") String updatedAt) {
	}
}

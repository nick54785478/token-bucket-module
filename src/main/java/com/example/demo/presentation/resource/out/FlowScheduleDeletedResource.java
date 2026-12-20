package com.example.demo.presentation.resource.out;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 動態排程刪除回應載體（Pure Data Carrier）
 *
 * @param code    回應狀態代碼（例如 {@code 200}）
 * @param message 回應說明訊息
 * @param jobName 已刪除的排程名稱
 */
@Schema(description = "動態排程刪除統一回應載體")
public record FlowScheduleDeletedResource(
		@Schema(description = "回應狀態代碼", example = "200") String code,
		@Schema(description = "回應說明訊息", example = "刪除成功") String message,
		@Schema(description = "已移除的排程名稱", example = "process-flow-external-api") String jobName) {
}

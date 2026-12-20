package com.example.demo.presentation.resource.out;

import com.example.demo.presentation.resource.out.FlowScheduleCreatedResource.FlowScheduleData;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 動態排程更新回應載體（Pure Data Carrier）
 *
 * @param code    回應狀態代碼（例如 {@code 200}）
 * @param message 回應說明訊息
 * @param data    更新後的排程定義明細
 */
@Schema(description = "動態排程更新統一回應載體")
public record FlowScheduleUpdatedResource(
		@Schema(description = "回應狀態代碼", example = "200") String code,
		@Schema(description = "回應說明訊息", example = "更新成功") String message,
		@Schema(description = "更新後的排程定義明細") FlowScheduleData data) {
}

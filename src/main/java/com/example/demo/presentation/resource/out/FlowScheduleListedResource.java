package com.example.demo.presentation.resource.out;

import java.util.List;

import com.example.demo.presentation.resource.out.FlowScheduleCreatedResource.FlowScheduleData;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 動態排程清單回應載體（Pure Data Carrier）
 *
 * @param code    回應狀態代碼（例如 {@code 200}）
 * @param message 回應說明訊息
 * @param data    資料庫中所有動態排程定義清單
 */
@Schema(description = "動態排程清單統一回應載體")
public record FlowScheduleListedResource(
		@Schema(description = "回應狀態代碼", example = "200") String code,
		@Schema(description = "回應說明訊息", example = "查詢成功") String message,
		@Schema(description = "已定義的動態排程清單") List<FlowScheduleData> data) {
}

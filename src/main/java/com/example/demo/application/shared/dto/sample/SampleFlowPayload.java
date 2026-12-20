package com.example.demo.application.shared.dto.sample;

/**
 * 流量控制測試用中性請求載體
 *
 * @param requestId       請求識別編號
 * @param name            請求名稱
 * @param description     請求說明內容
 * @param simulateFailure 是否模擬執行失敗（供測試異常自動回補 Token 或排程重試／死信隔離）
 */
public record SampleFlowPayload(
		String requestId,
		String name,
		String description,
		boolean simulateFailure) {
}

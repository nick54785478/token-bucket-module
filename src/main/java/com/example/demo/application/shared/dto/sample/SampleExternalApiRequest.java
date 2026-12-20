package com.example.demo.application.shared.dto.sample;

/**
 * 外部 API 純入隊削峰示範請求載體（Pure Data Carrier）
 *
 * @param requestId 請求追蹤識別碼
 * @param targetUrl 模擬目標外部 API 路徑
 * @param payload   模擬送往外部系統的請求內容
 */
public record SampleExternalApiRequest(
		String requestId,
		String targetUrl,
		String payload) {
}

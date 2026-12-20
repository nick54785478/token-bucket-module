package com.example.demo.application.service;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.example.demo.application.annotation.FlowControl;
import com.example.demo.application.shared.dto.sample.SampleFlowPayload;

import lombok.extern.slf4j.Slf4j;

/**
 * 流量控制示範服務（僅在 {@code flow-control.sample.enabled=true} 時啟用）
 *
 * <p>
 * 示範將 {@link FlowControl} 套用於方法上進行令牌桶限流（有 Token 立即放行，無 Token 進入佇列等待排程補發消化）。
 * </p>
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "flow-control.sample", name = "enabled", havingValue = "true")
public class SampleFlowService {

	/** 預設示範令牌桶名稱 */
	public static final String DEFAULT_BUCKET = "flow-control";

	/** 記憶體執行歷程紀錄（供測試 API 觀察即時放行與排程重播結果） */
	private final List<String> executionLogs = new CopyOnWriteArrayList<>();

	/**
	 * 模擬執行受令牌桶保護的請求（預設採排隊模式，異常時自動回補 Token）。
	 *
	 * @param payload 測試請求載體
	 * @return 即時放行執行結果訊息（Token 不足進入佇列時由 AOP 中止並回傳 {@code null}）
	 */
	@FlowControl(
			bucket = DEFAULT_BUCKET,
			system = "FlowControlService",
			type = "sample-request",
			refundOnException = true,
			maxRetries = 3
	)
	public String sendRequest(SampleFlowPayload payload) {
		if (payload.simulateFailure()) {
			String failLog = "[DIRECT-FAIL] " + Instant.now() + " requestId=" + payload.requestId();
			executionLogs.add(failLog);
			log.warn("[SampleFlowService] {}", failLog);
			throw new IllegalStateException("模擬請求執行失敗: " + payload.requestId());
		}

		String record = "[DIRECT-OK] " + Instant.now() + " requestId=" + payload.requestId()
				+ ", name=" + payload.name() + ", description=" + payload.description();
		executionLogs.add(record);
		log.info("[SampleFlowService] {}", record);
		return record;
	}

	/**
	 * 供 {@code SampleFlowConsumeJob} Pull 拉取排隊請求後呼叫的實際重播邏輯。
	 *
	 * @param payload 自佇列反序列化還原後的請求載體
	 */
	public void replayQueuedRequest(SampleFlowPayload payload) {
		if (payload.simulateFailure()) {
			String failLog = "[REPLAY-FAIL] " + Instant.now() + " requestId=" + payload.requestId();
			executionLogs.add(failLog);
			log.warn("[SampleFlowService] {}", failLog);
			throw new IllegalStateException("模擬排程重播失敗: " + payload.requestId());
		}

		String record = "[REPLAY-OK] " + Instant.now() + " requestId=" + payload.requestId()
				+ ", name=" + payload.name() + ", description=" + payload.description();
		executionLogs.add(record);
		log.info("[SampleFlowService] {}", record);
	}

	/**
	 * 取得所有執行歷程快照。
	 *
	 * @return 執行歷程清單
	 */
	public List<String> getExecutionLogs() {
		return List.copyOf(executionLogs);
	}

	/**
	 * 清空執行歷程（供測試前重置用）。
	 */
	public void clearExecutionLogs() {
		executionLogs.clear();
	}
}

package com.example.demo.application.service;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.example.demo.application.shared.dto.sample.SampleExternalApiRequest;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 外部 API 純入隊削峰示範應用服務（僅供測試與參考，需 {@code flow-control.sample.enabled=true}）
 *
 * <p>
 * 示範「模式 C：純入隊削峰（Queue-First）」與 Pull 消費排程的完整配合：
 * </p>
 * <ol>
 * <li>呼叫端批次送入多筆外部 API 請求至 {@link #submitBatchQueueFirst(List)}，完全不觸碰
 * {@code token_bucket} 熱點列，直接以單一交易 JDBC Batch 寫入 {@code queued_request}。</li>
 * <li>背景排程 {@code SampleExternalApiConsumeJob} 依桶內現有 {@code tokenCount} 定量拉取後，
 * 呼叫 {@link #callMockExternalApi(SampleExternalApiRequest)} 以 {@code System.out.println} 模擬實際外呼。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "flow-control.sample", name = "enabled", havingValue = "true")
public class SampleExternalApiApplicationService {

	/** 示範外部 API 專屬令牌桶名稱 */
	public static final String EXTERNAL_API_BUCKET = "external-api-sample";

	/** 示範外部系統名稱 */
	public static final String EXTERNAL_API_SYSTEM = "ExternalPartnerApi";

	/** 示範批次入隊事件類型 */
	public static final String EXTERNAL_API_EVENT_TYPE = "external-api-batch-dispatch";

	private final TokenBucketCommandService tokenBucketCommandService;
	private final List<String> dispatchedLogs = new CopyOnWriteArrayList<>();

	/**
	 * 純入隊削峰入口（Queue-First）：將整批外部 API 請求直接以 JDBC Batch 寫入佇列，完全不搶佔 {@code token_bucket} 行鎖。
	 *
	 * @param requests 欲送往外部 API 的批次請求清單
	 * @return 實際批次入隊的請求筆數
	 */
	public int submitBatchQueueFirst(List<SampleExternalApiRequest> requests) {
		int queuedCount = tokenBucketCommandService.enqueueRequestsBatch(
				EXTERNAL_API_BUCKET,
				EXTERNAL_API_SYSTEM,
				EXTERNAL_API_EVENT_TYPE,
				requests);
		log.info("[SampleExternalApiApplicationService] 純入隊削峰已批次寫入 {} 筆請求至 bucket={}",
				queuedCount, EXTERNAL_API_BUCKET);
		return queuedCount;
	}

	/**
	 * 模擬實際呼叫外部 API（以 {@code System.out.println} 印出外呼紀錄並留存於記憶體供驗證查詢）。
	 *
	 * @param request 還原後的外部 API 請求載體
	 * @return 模擬呼叫結果摘要
	 */
	public String callMockExternalApi(SampleExternalApiRequest request) {
		String record = "[MOCK-EXTERNAL-API] POST " + request.targetUrl()
				+ " | requestId=" + request.requestId()
				+ " | payload=" + request.payload();
		System.out.println(record);
		log.info("{}", record);
		dispatchedLogs.add(record);
		return record;
	}

	/**
	 * 查詢目前所有已模擬送出的外部 API 呼叫歷程。
	 *
	 * @return 不可變歷程清單
	 */
	public List<String> getDispatchedLogs() {
		return List.copyOf(dispatchedLogs);
	}

	/**
	 * 清空模擬外呼歷程（供測試前重置使用）。
	 */
	public void clearDispatchedLogs() {
		dispatchedLogs.clear();
	}
}

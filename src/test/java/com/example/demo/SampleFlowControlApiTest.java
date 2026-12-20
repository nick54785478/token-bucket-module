package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.impl.matchers.GroupMatcher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.application.service.SampleExternalApiApplicationService;
import com.example.demo.application.service.SampleFlowService;
import com.example.demo.infrastructure.persistence.bucket.repository.TokenBucketRepository;
import com.example.demo.infrastructure.persistence.queue.repository.RequestQueueRepository;
import com.example.demo.infrastructure.persistence.queue.vo.RequestStatus;
import com.example.demo.infrastructure.persistence.schedule.repository.FlowControlScheduleRepository;
import com.example.demo.config.registration.FlowScheduleSynchronizer;
import com.example.demo.presentation.scheduler.ProcessFlowJob;
import com.example.demo.presentation.scheduler.SampleExternalApiConsumeJob;

/**
 * 流量控制中性測試用 REST API 與 Pull 消費排程端對端整合測試
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SampleFlowControlApiTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TokenBucketManagerPort tokenBucketManagerPort;

	@Autowired
	private TokenBucketRepository tokenBucketRepository;

	@Autowired
	private RequestQueueRepository requestQueueRepository;

	@Autowired
	private SampleFlowService sampleFlowService;

	@Autowired
	private SampleExternalApiApplicationService sampleExternalApiApplicationService;

	@Autowired
	private FlowControlScheduleRepository flowControlScheduleRepository;

	@Autowired
	private Scheduler scheduler;

	@BeforeEach
	void setUp() throws Exception {
		cleanManagedSchedules();
		flowControlScheduleRepository.deleteAll();
		requestQueueRepository.deleteAll();
		tokenBucketRepository.deleteAll();
		sampleFlowService.clearExecutionLogs();
		sampleExternalApiApplicationService.clearDispatchedLogs();

		tokenBucketManagerPort.generateTokenBucket(
				SampleFlowService.DEFAULT_BUCKET, "FlowControlService", 1, 100, 1, 10);
	}

	@AfterEach
	void tearDown() throws Exception {
		cleanManagedSchedules();
		flowControlScheduleRepository.deleteAll();
		sampleExternalApiApplicationService.clearDispatchedLogs();
	}

	private void cleanManagedSchedules() throws Exception {
		Set<JobKey> jobKeys = scheduler.getJobKeys(
				GroupMatcher.jobGroupEquals(FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP));
		for (JobKey key : jobKeys) {
			scheduler.deleteJob(key);
		}
	}

	/**
	 * <pre>
	 * Feature: 示範 API 排隊、手動補發與 Pull 排程消化完整流程
	 *   Scenario: 透過測試 API 驗證放行 -> 入隊(202) -> 補水 -> consume-now 消化 -> 歷程查詢
	 *     Given flow-control 初始有 1 個 Token
	 *     When 連續呼叫兩次 POST /sample/flow-control/requests，接著補發 2 個 Token 並呼叫 consume-now
	 *     Then 第 1 筆回傳 200 EXECUTED、第 2 筆回傳 202 QUEUED；補水並消化後應處理 1 筆且歷程含 DIRECT-OK 與 REPLAY-OK
	 * </pre>
	 */
	@Test
	void shouldExecuteQueueRefillAndConsumeViaSampleApis() throws Exception {
		// 第 1 筆：有 Token -> 200 EXECUTED
		mockMvc.perform(post("/sample/flow-control/requests")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"requestId\":\"REQ-001\",\"name\":\"first\",\"description\":\"pass\",\"simulateFailure\":false}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("EXECUTED"))
				.andExpect(jsonPath("$.remainingTokens").value(0));

		// 第 2 筆：無 Token -> 202 QUEUED
		mockMvc.perform(post("/sample/flow-control/requests")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"requestId\":\"REQ-002\",\"name\":\"second\",\"description\":\"queued\",\"simulateFailure\":false}"))
				.andExpect(status().isAccepted())
				.andExpect(jsonPath("$.status").value("QUEUED"))
				.andExpect(jsonPath("$.remainingTokens").value(0));

		// 透過監控 API 確認有 1 筆 PENDING
		mockMvc.perform(get("/flow-control/monitor").param("bucket", SampleFlowService.DEFAULT_BUCKET))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.tokenNum").value(0))
				.andExpect(jsonPath("$.data.requestNum").value(1));

		// 透過標準管理 API 手動補發 2 個 Token
		mockMvc.perform(post("/flow-control/buckets/{bucket}/refill", SampleFlowService.DEFAULT_BUCKET)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"amount\": 2}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.tokenCount").value(2));

		// 手動觸發 Pull 消費排程消化
		mockMvc.perform(post("/sample/flow-control/consume-now"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.processedCount").value(1))
				.andExpect(jsonPath("$.remainingTokens").value(1));

		// 檢視歷程與清空歷程
		mockMvc.perform(get("/sample/flow-control/logs"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.count").value(2));

		assertThat(requestQueueRepository.findAll())
				.allMatch(r -> r.getStatus() == RequestStatus.DONE && r.getProcessingStartedAt() != null);

		mockMvc.perform(delete("/sample/flow-control/logs"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("CLEARED"));
	}

	/**
	 * <pre>
	 * Feature: 示範 API 異常回補 Token 與手動清空水位驗證
	 *   Scenario: 放行後目標拋錯時回傳 500 並自動回補 Token；清空水位後請求進入佇列
	 *     Given flow-control 初始有 1 個 Token
	 *     When 送入 simulateFailure=true 觸發例外，再呼叫 buckets/flow-control/clear 清空水位
	 *     Then 失敗請求回傳 500 且 Token 自動回補維持為 1；清空後剩餘 Token 歸零
	 * </pre>
	 */
	@Test
	void shouldRefundTokenOnSimulatedFailureAndClearBucket() throws Exception {
		mockMvc.perform(post("/sample/flow-control/requests")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"requestId\":\"REQ-ERR\",\"name\":\"fail\",\"description\":\"boom\",\"simulateFailure\":true}"))
				.andExpect(status().isInternalServerError())
				.andExpect(jsonPath("$.code").value("500"));

		assertThat(tokenBucketManagerPort.getAvailableTokenCount(SampleFlowService.DEFAULT_BUCKET)).isEqualTo(1);

		mockMvc.perform(post("/flow-control/buckets/{bucket}/clear", SampleFlowService.DEFAULT_BUCKET))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.tokenCount").value(0));
	}

	/**
	 * <pre>
	 * Feature: 外部 API 純入隊削峰（Queue-First）與動態排程註冊端對端流程
	 *   Scenario: 透過管理 API 建立外部 API 令牌桶與兩支動態排程後，批次純入隊 5 筆並依 Token 水位分輪 Pull 模擬外呼
	 *     Given 系統尚未建立 external-api-sample 令牌桶與對應排程
	 *     When 依序呼叫 POST /flow-control/buckets、兩次 POST /flow-control/schedules（BUCKET_MAINTAIN 與 PULL_CONSUMER），
	 *          再送入 5 筆外部 API 批次請求至 POST /sample/flow-control/external-api/batch-enqueue，並分兩輪補水與 consume-now 消化
	 *     Then 兩支排程皆應立即同步註冊至 Quartz 受管群組；純入隊時不消耗任何初始 Token（仍為 3）；
	 *          第 1 輪 consume-now 消化 3 筆、補發 5 個 Token 後第 2 輪消化剩餘 2 筆，且 Mock 外呼歷程嚴格維持 EXT-1 至 EXT-5 FIFO 順序
	 * </pre>
	 */
	@Test
	void shouldRegisterExternalApiSchedulesBatchEnqueueQueueFirstAndConsumeInFifoOrder() throws Exception {
		// 1. 註冊外部 API 專屬令牌桶（初始 3 枚 Token、容量 50、每 1 分鐘補 10 枚）
		mockMvc.perform(post("/flow-control/buckets")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "bucketName": "external-api-sample",
								  "system": "ExternalPartnerApi",
								  "initialTokens": 3,
								  "capacity": 50,
								  "refillIntervalMinutes": 1,
								  "refillAmount": 10
								}
								"""))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.code").value("201"))
				.andExpect(jsonPath("$.data.bucketName").value("external-api-sample"))
				.andExpect(jsonPath("$.data.tokenCount").value(3));

		// 2. 註冊補水與超時回收排程（BUCKET_MAINTAIN；測試採用遠期 Cron 避免撞秒觸發干擾手動斷言）
		mockMvc.perform(post("/flow-control/schedules")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "jobName": "process-flow-external-api-sample",
								  "bucketName": "external-api-sample",
								  "jobType": "BUCKET_MAINTAIN",
								  "cronExpression": "0 0 0 1 1 ? 2099",
								  "enabled": true,
								  "description": "外部 API 示範桶每分鐘補水與超時請求回收"
								}
								"""))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.data.jobName").value("process-flow-external-api-sample"))
				.andExpect(jsonPath("$.data.jobType").value("BUCKET_MAINTAIN"));

		// 3. 註冊純入隊削峰 Pull 消費排程（PULL_CONSUMER + 白名單 handlerKey；測試採用遠期 Cron 確保手動 consume-now 斷言具決定性）
		mockMvc.perform(post("/flow-control/schedules")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "jobName": "sample-external-api-consume",
								  "bucketName": "external-api-sample",
								  "jobType": "PULL_CONSUMER",
								  "handlerKey": "sample-external-api-consume",
								  "cronExpression": "0 0 0 1 1 ? 2099",
								  "enabled": true,
								  "description": "每 15 秒依 external-api-sample 剩餘 Token 拉取佇列並模擬呼叫外部 API"
								}
								"""))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.data.jobName").value("sample-external-api-consume"))
				.andExpect(jsonPath("$.data.jobType").value("PULL_CONSUMER"))
				.andExpect(jsonPath("$.data.handlerKey").value(SampleExternalApiConsumeJob.HANDLER_KEY));

		// 驗證兩支排程皆已透過 afterCommit 同步進入 Quartz 受管群組
		JobKey maintainKey = JobKey.jobKey("process-flow-external-api-sample",
				FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP);
		JobKey consumerKey = JobKey.jobKey("sample-external-api-consume",
				FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP);
		assertThat(scheduler.checkExists(maintainKey)).isTrue();
		assertThat(scheduler.getJobDetail(maintainKey).getJobClass()).isEqualTo(ProcessFlowJob.class);
		assertThat(scheduler.checkExists(consumerKey)).isTrue();
		assertThat(scheduler.getJobDetail(consumerKey).getJobClass()).isEqualTo(SampleExternalApiConsumeJob.class);

		// 4. 透過純入隊削峰端點批次送出 5 筆外部 API 請求（完全不扣減 token_bucket 初始 3 枚 Token）
		mockMvc.perform(post("/sample/flow-control/external-api/batch-enqueue")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								[
								  {"requestId": "EXT-1", "targetUrl": "https://api.partner.example/v1/orders", "payload": "order-1"},
								  {"requestId": "EXT-2", "targetUrl": "https://api.partner.example/v1/orders", "payload": "order-2"},
								  {"requestId": "EXT-3", "targetUrl": "https://api.partner.example/v1/orders", "payload": "order-3"},
								  {"requestId": "EXT-4", "targetUrl": "https://api.partner.example/v1/orders", "payload": "order-4"},
								  {"requestId": "EXT-5", "targetUrl": "https://api.partner.example/v1/orders", "payload": "order-5"}
								]
								"""))
				.andExpect(status().isAccepted())
				.andExpect(jsonPath("$.status").value("BATCH_QUEUED"))
				.andExpect(jsonPath("$.bucket").value(SampleExternalApiApplicationService.EXTERNAL_API_BUCKET))
				.andExpect(jsonPath("$.queuedCount").value(5))
				.andExpect(jsonPath("$.remainingTokens").value(3));

		// 5. 第 1 輪手動觸發 Pull 消費：桶內持有 3 枚 Token -> 恰好消費 3 筆，剩餘 Token 歸零
		mockMvc.perform(post("/sample/flow-control/external-api/consume-now"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("CONSUMED"))
				.andExpect(jsonPath("$.processedCount").value(3))
				.andExpect(jsonPath("$.remainingTokens").value(0));

		// 6. 手動補發 5 枚 Token 後執行第 2 輪 Pull 消費 -> 消化剩餘 2 筆，桶內保留 3 枚
		mockMvc.perform(post("/flow-control/buckets/{bucket}/refill",
						SampleExternalApiApplicationService.EXTERNAL_API_BUCKET)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"amount\": 5}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.tokenCount").value(5));

		mockMvc.perform(post("/sample/flow-control/external-api/consume-now"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.processedCount").value(2))
				.andExpect(jsonPath("$.remainingTokens").value(3));

		// 7. 驗證 Mock 外呼歷程嚴格依 EXT-1 ~ EXT-5 FIFO 順序完成，且佇列全數轉為 DONE
		mockMvc.perform(get("/sample/flow-control/external-api/logs"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.count").value(5))
				.andExpect(jsonPath("$.logs[0]").value(
						"[MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-1 | payload=order-1"))
				.andExpect(jsonPath("$.logs[1]").value(
						"[MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-2 | payload=order-2"))
				.andExpect(jsonPath("$.logs[2]").value(
						"[MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-3 | payload=order-3"))
				.andExpect(jsonPath("$.logs[3]").value(
						"[MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-4 | payload=order-4"))
				.andExpect(jsonPath("$.logs[4]").value(
						"[MOCK-EXTERNAL-API] POST https://api.partner.example/v1/orders | requestId=EXT-5 | payload=order-5"));

		assertThat(requestQueueRepository.findAll())
				.allMatch(r -> r.getStatus() == RequestStatus.DONE && r.getProcessingStartedAt() != null);

		mockMvc.perform(delete("/sample/flow-control/external-api/logs"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("CLEARED"));
	}
}

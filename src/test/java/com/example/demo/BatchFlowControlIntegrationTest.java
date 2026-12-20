package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import com.example.demo.application.port.out.FlowScheduleManagerPort;
import com.example.demo.application.port.out.PayloadSerializerPort;
import com.example.demo.application.port.out.RequestQueueManagerPort;
import com.example.demo.application.port.out.ScheduleSynchronizerPort;
import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.application.service.TokenBucketCommandService;
import com.example.demo.application.shared.dto.bucket.BatchFlowControlPartitionResult;
import com.example.demo.application.shared.vo.FlowControlRuntimeSettings;
import com.example.demo.application.shared.dto.queue.QueuedRequestGottenResult;
import com.example.demo.application.shared.dto.sample.SampleFlowPayload;
import com.example.demo.infrastructure.persistence.bucket.repository.TokenBucketRepository;
import com.example.demo.infrastructure.persistence.queue.repository.RequestQueueRepository;
import com.example.demo.infrastructure.persistence.queue.vo.RequestStatus;

/**
 * 程式化批次入隊（Queue-First）與批次分流（Batch Acquire &amp; Enqueue）整合測試
 */
@SpringBootTest
@ActiveProfiles("test")
class BatchFlowControlIntegrationTest {

	@Autowired
	private TokenBucketCommandService tokenBucketCommandService;

	@Autowired
	private TokenBucketManagerPort tokenBucketManagerPort;

	@Autowired
	private PayloadSerializerPort payloadSerializerPort;

	@Autowired
	private TokenBucketRepository tokenBucketRepository;

	@Autowired
	private RequestQueueRepository requestQueueRepository;

	private final List<String> createdBuckets = new ArrayList<>();

	@AfterEach
	void tearDown() {
		requestQueueRepository.deleteAll();
		for (String bucketName : createdBuckets) {
			tokenBucketRepository.findByBucketName(bucketName).ifPresent(tokenBucketRepository::delete);
		}
		createdBuckets.clear();
	}

	private String createBucket(String bucketName, int initialTokens, int capacity) {
		createdBuckets.add(bucketName);
		tokenBucketManagerPort.generateTokenBucket(bucketName, "BatchExternalApi", initialTokens, capacity, 1, 10);
		return bucketName;
	}

	private List<SampleFlowPayload> buildPayloads(int count) {
		List<SampleFlowPayload> list = new ArrayList<>(count);
		for (int i = 1; i <= count; i++) {
			list.add(new SampleFlowPayload("BATCH-" + i, "item-" + i, "desc-" + i, false));
		}
		return list;
	}

	/**
	 * <pre>
	 * Feature: Queue-First 純入隊削峰與嚴格 FIFO 還原
	 *   Scenario: 一次批次寫入 5 筆請求至佇列，不觸碰令牌桶熱點列，後續由 Pull 依序消費還原
	 *     Given 令牌桶 batch-queue-first 持有 10 顆 Token
	 *     When 呼叫 enqueueRequestsBatch 批次入隊 5 筆 SampleFlowPayload
	 *     Then 令牌桶剩餘 Token 嚴格維持 10 顆不變，DB 寫入 5 筆 PENDING 請求，且 Pull 拉取時嚴格依 BATCH-1..5 順序反序列化還原
	 * </pre>
	 */
	@Test
	void shouldEnqueueBatchWithoutTouchingTokenBucketAndPreserveFifoOnPull() {
		String bucketName = createBucket("batch-queue-first", 10, 100);
		List<SampleFlowPayload> payloads = buildPayloads(5);

		int queued = tokenBucketCommandService.enqueueRequestsBatch(
				bucketName, "BatchExternalApi", "notify-batch", payloads);

		assertThat(queued).isEqualTo(5);
		assertThat(tokenBucketManagerPort.getAvailableTokenCount(bucketName)).isEqualTo(10);
		assertThat(requestQueueRepository.findAll()).hasSize(5)
				.allMatch(req -> req.getStatus() == RequestStatus.PENDING);

		List<QueuedRequestGottenResult> claimed = tokenBucketCommandService.claimQueuedRequests(bucketName);
		assertThat(claimed).hasSize(5);
		assertThat(tokenBucketManagerPort.getAvailableTokenCount(bucketName)).isEqualTo(5);

		List<String> restoredIds = claimed.stream()
				.map(item -> payloadSerializerPort.deserialize(item.content(), item.classType(), SampleFlowPayload.class))
				.map(SampleFlowPayload::requestId)
				.toList();
		assertThat(restoredIds).containsExactly("BATCH-1", "BATCH-2", "BATCH-3", "BATCH-4", "BATCH-5");
	}

	/**
	 * <pre>
	 * Feature: 程式化批次分流（Batch Acquire &amp; Enqueue）三種配額邊界
	 *   Scenario: 驗證部分充足、完全耗盡與完全充足三種水位下的批次預扣與批次入隊行為
	 *     Given 三組測試情境分別為：桶有 3 顆送 8 筆、桶有 0 顆送 4 筆、桶有 10 顆送 4 筆
	 *     When 呼叫 tokenBucketCommandService.acquireAndEnqueueBatch(...)
	 *     Then 部分充足時前 3 筆放行且後 5 筆按順序入隊；耗盡時 0 放行且 4 筆全入隊；充足時 4 筆全放行且 0 筆入隊
	 * </pre>
	 */
	@Test
	void shouldPartitionBatchAcrossPartialEmptyAndSufficientTokenQuotas() {
		// 1. 部分充足：3 顆 Token、8 筆請求 -> 前 3 筆放行，後 5 筆批次入隊
		String partialBucket = createBucket("batch-partial", 3, 100);
		BatchFlowControlPartitionResult<SampleFlowPayload> partialResult = tokenBucketCommandService
				.acquireAndEnqueueBatch(partialBucket, "BatchExternalApi", "push", buildPayloads(8));

		assertThat(partialResult.acquiredItems())
				.extracting(SampleFlowPayload::requestId)
				.containsExactly("BATCH-1", "BATCH-2", "BATCH-3");
		assertThat(partialResult.queuedCount()).isEqualTo(5);
		assertThat(tokenBucketManagerPort.getAvailableTokenCount(partialBucket)).isZero();

		tokenBucketManagerPort.fillTokens(partialBucket, 10);
		List<String> overflowIds = tokenBucketCommandService.claimQueuedRequests(partialBucket).stream()
				.map(item -> payloadSerializerPort.deserialize(item.content(), item.classType(), SampleFlowPayload.class))
				.map(SampleFlowPayload::requestId)
				.toList();
		assertThat(overflowIds).containsExactly("BATCH-4", "BATCH-5", "BATCH-6", "BATCH-7", "BATCH-8");

		// 2. 完全耗盡：0 顆 Token、4 筆請求 -> 0 筆放行，4 筆全入隊
		String emptyBucket = createBucket("batch-empty", 0, 100);
		BatchFlowControlPartitionResult<SampleFlowPayload> emptyResult = tokenBucketCommandService
				.acquireAndEnqueueBatch(emptyBucket, "BatchExternalApi", "push", buildPayloads(4));

		assertThat(emptyResult.acquiredItems()).isEmpty();
		assertThat(emptyResult.queuedCount()).isEqualTo(4);

		// 3. 完全充足：10 顆 Token、4 筆請求 -> 4 筆全放行，0 筆入隊，剩餘 6 顆
		String sufficientBucket = createBucket("batch-sufficient", 10, 100);
		BatchFlowControlPartitionResult<SampleFlowPayload> sufficientResult = tokenBucketCommandService
				.acquireAndEnqueueBatch(sufficientBucket, "BatchExternalApi", "push", buildPayloads(4));

		assertThat(sufficientResult.acquiredItems()).hasSize(4);
		assertThat(sufficientResult.queuedCount()).isZero();
		assertThat(tokenBucketManagerPort.getAvailableTokenCount(sufficientBucket)).isEqualTo(6);
	}

	/**
	 * <pre>
	 * Feature: 程式化批次執行失敗後退還 Token 與參數檢核
	 *   Scenario: 外部 API 呼叫失敗時呼叫 restoreBucketTokens 退還配額，並驗證上限保護與非法參數檢核
	 *     Given 容量為 5、剩餘 4 顆 Token 的令牌桶
	 *     When 呼叫 restoreBucketTokens 退還 3 顆，並測試傳入 0 或空白桶名
	 *     Then 退還後 Token 上限受控於容量 5，且非法參數拋出 IllegalArgumentException
	 * </pre>
	 */
	@Test
	void shouldRestoreTokensRespectingCapacityAndValidateArguments() {
		String bucketName = createBucket("batch-restore", 4, 5);

		tokenBucketCommandService.restoreBucketTokens(bucketName, 3);
		assertThat(tokenBucketManagerPort.getAvailableTokenCount(bucketName)).isEqualTo(5);

		assertThatThrownBy(() -> tokenBucketCommandService.restoreBucketTokens(bucketName, 0))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> tokenBucketCommandService.enqueueRequestsBatch("  ", "sys", "type", buildPayloads(1)))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> tokenBucketCommandService.acquireAndEnqueueBatch("", "sys", "type", buildPayloads(1)))
				.isInstanceOf(IllegalArgumentException.class);
	}

	/**
	 * <pre>
	 * Feature: 模組總開關關閉時之批次透傳行為
	 *   Scenario: 當 flow-control.enabled=false 時呼叫 acquireAndEnqueueBatch
	 *     Given FlowControlRuntimeSettings 設定 enabled=false
	 *     When 呼叫 acquireAndEnqueueBatch 傳入 3 筆負載
	 *     Then 應直接全數放行於 acquiredItems（queuedCount=0），且完全不呼叫任何資料庫 Port
	 * </pre>
	 */
	@Test
	@SuppressWarnings("unchecked")
	void shouldPassThroughAllItemsWithoutTouchingPortsWhenModuleDisabled() {
		TokenBucketManagerPort mockBucketPort = mock(TokenBucketManagerPort.class);
		RequestQueueManagerPort mockQueuePort = mock(RequestQueueManagerPort.class);
		FlowScheduleManagerPort mockSchedulePort = mock(FlowScheduleManagerPort.class);
		PayloadSerializerPort mockSerializerPort = mock(PayloadSerializerPort.class);
		ObjectProvider<ScheduleSynchronizerPort> mockSyncProvider = mock(ObjectProvider.class);

		FlowControlRuntimeSettings disabledSettings = new FlowControlRuntimeSettings(
				false, 30, 300, 5, 2, false, 100000, 50, 10);
		TokenBucketCommandService disabledService = new TokenBucketCommandService(
				mockBucketPort, mockQueuePort, mockSchedulePort, mockSerializerPort, disabledSettings, mockSyncProvider);

		List<SampleFlowPayload> payloads = buildPayloads(3);
		BatchFlowControlPartitionResult<SampleFlowPayload> result = disabledService
				.acquireAndEnqueueBatch("any-bucket", "sys", "type", payloads);

		assertThat(result.acquiredItems()).hasSize(3);
		assertThat(result.queuedCount()).isZero();
		verifyNoInteractions(mockBucketPort, mockQueuePort, mockSerializerPort);
	}
}

package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.quartz.CronTrigger;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.Trigger;
import org.quartz.TriggerKey;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.demo.application.annotation.FlowControl;
import com.example.demo.application.annotation.FlowControl.OverflowStrategy;
import com.example.demo.application.port.out.DistributeLockManagerPort;
import com.example.demo.application.port.out.PayloadSerializerPort;
import com.example.demo.application.port.out.RequestQueueManagerPort;
import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.application.service.TokenBucketCommandService;
import com.example.demo.application.shared.command.CreateQueuedRequestCommand;
import com.example.demo.application.shared.dto.queue.QueuedRequestGottenResult;
import com.example.demo.application.shared.exception.FlowControlRejectedException;
import com.example.demo.config.registration.ScheduleJobRegistrar;
import com.example.demo.infrastructure.persistence.bucket.entity.TokenBucket;
import com.example.demo.infrastructure.persistence.bucket.repository.TokenBucketRepository;
import com.example.demo.infrastructure.persistence.distribute.entity.DistributedLock;
import com.example.demo.infrastructure.persistence.distribute.repository.DistributedLockRepository;
import com.example.demo.infrastructure.persistence.queue.entity.QueuedRequest;
import com.example.demo.infrastructure.persistence.queue.repository.RequestQueueRepository;
import com.example.demo.infrastructure.persistence.queue.vo.RequestStatus;
import com.example.demo.infrastructure.quartz.factory.JobConfigurationFactory;
import com.example.demo.presentation.scheduler.ProcessFlowJob;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 流量控制模組端對端整合測試（涵蓋 AOP、分散式鎖、Pull 拉取消費、排程維護、併發扣減與監控 API）
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(FlowControlIntegrationTest.TestFlowConfig.class)
class FlowControlIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TestFlowClient testFlowClient;

	@Autowired
	private TokenBucketManagerPort tokenBucketManagerPort;

	@Autowired
	private RequestQueueManagerPort requestQueueManagerPort;

	@Autowired
	private DistributeLockManagerPort distributeLockManagerPort;

	@Autowired
	private TokenBucketCommandService tokenBucketCommandService;

	@Autowired
	private ProcessFlowJob processFlowJob;

	@Autowired
	private JobConfigurationFactory jobConfigurationFactory;

	@Autowired
	private Scheduler scheduler;

	@Autowired
	private PayloadSerializerPort payloadSerializerPort;

	@Autowired
	private TokenBucketRepository tokenBucketRepository;

	@Autowired
	private RequestQueueRepository requestQueueRepository;

	@Autowired
	private DistributedLockRepository distributedLockRepository;

	@Autowired
	private Clock clock;

	@Autowired
	private TransactionTemplate transactionTemplate;

	@BeforeEach
	void setUp() {
		requestQueueRepository.deleteAll();
		distributedLockRepository.deleteAll();
		tokenBucketRepository.deleteAll();
		testFlowClient.reset();

		tokenBucketManagerPort.generateTokenBucket("flow-control", "FlowControlService", 0, 100, 1, 10);
		tokenBucketManagerPort.generateTokenBucket("reject-bucket", "ExternalApi", 0, 10, 1, 5);
		tokenBucketManagerPort.generateTokenBucket("refund-bucket", "RefundApi", 1, 10, 1, 5);
		tokenBucketManagerPort.generateTokenBucket("poison-bucket", "PoisonApi", 10, 10, 1, 5);
	}

	/**
	 * <pre>
	 * Feature: AOP 排隊策略限流正確性（BUG-01）
	 *   Scenario: Token 足夠時放行原方法，不足時入隊並中止原方法執行
	 *     Given flow-control 令牌桶僅有 1 個可用 Token
	 *     When 連續呼叫兩次標註 @FlowControl(QUEUE) 的目標方法
	 *     Then 第 1 次應立即執行且消耗 Token；第 2 次不可執行原方法，應寫入 1 筆 PENDING 請求至佇列
	 * </pre>
	 */
	@Test
	void shouldProceedWhenTokenAvailableAndQueueWithoutExecutingWhenExhausted() {
		tokenBucketManagerPort.fillTokens("flow-control", 1);

		testFlowClient.sendRequest(new TestPayload("id-1", "first", "should pass"));
		testFlowClient.sendRequest(new TestPayload("id-2", "second", "should queue"));

		assertThat(testFlowClient.getDirectExecutionCount()).isEqualTo(1);
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("flow-control")).isZero();

		List<QueuedRequest> queued = requestQueueRepository.findAll();
		assertThat(queued).hasSize(1);
		assertThat(queued.get(0).getStatus()).isEqualTo(RequestStatus.PENDING);
		assertThat(queued.get(0).getContent()).contains("id-2");
	}

	/**
	 * <pre>
	 * Feature: AOP 快速拒絕策略與例外回補 Token（BUG-01 / MOD-02）
	 *   Scenario: REJECT 策略無 Token 時拋出 FlowControlRejectedException；目標拋錯時回補 Token
	 *     Given reject-bucket 有 0 個 Token，refund-bucket 有 1 個 Token
	 *     When 分別呼叫 REJECT 策略方法與會拋出例外的目標方法
	 *     Then REJECT 應拋出 FlowControlRejectedException 且不寫入佇列；例外方法應重新拋出原例外並將 Token 回補為 1
	 * </pre>
	 */
	@Test
	void shouldRejectWhenConfiguredAndRefundTokenOnException() {
		assertThatThrownBy(() -> testFlowClient.callExternalRejectMode("payload"))
				.isInstanceOf(FlowControlRejectedException.class)
				.hasMessageContaining("reject-bucket");
		assertThat(requestQueueRepository.findAll()).isEmpty();

		assertThatThrownBy(() -> testFlowClient.callAndFail("boom"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessage("downstream failure");
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("refund-bucket")).isEqualTo(1);
	}

	/**
	 * <pre>
	 * Feature: 排程維護初次補發 Token 與空桶安全防呆（BUG-02 / BUG-05）
	 *   Scenario: lastRefillTime 為 null 時執行排程維護補發，以及對不存在或 0 Token 桶執行 dequeueRequests
	 *     Given flow-control 剛建立（lastRefillTime=null、tokenCount=0、refillAmount=10）
	 *     When 呼叫 ProcessFlowJob.maintainBucket 與 dequeueRequests
	 *     Then 初次補發不應拋出 NPE 並補入 10 個 Token；不存在桶回傳空清單而不 NPE
	 * </pre>
	 */
	@Test
	void shouldRefillFirstTimeWithoutNpeAndHandleMissingBucketSafely() {
		assertThat(requestQueueManagerPort.dequeueRequests("non-existent-bucket")).isEmpty();
		assertThat(requestQueueManagerPort.dequeueRequests("flow-control")).isEmpty();

		assertThat(processFlowJob.maintainBucket("flow-control")).isTrue();

		TokenBucket updated = tokenBucketRepository.findByBucketName("flow-control").orElseThrow();
		assertThat(updated.getTokenCount()).isEqualTo(10);
		assertThat(updated.getLastRefillTime()).isNotNull();
	}

	/**
	 * <pre>
	 * Feature: 分散式鎖互斥與過期鎖搶佔（BUG-03 / DIST-02）
	 *   Scenario: 鎖有效期間拒絕他節點，鎖過期後可立即被新節點搶佔，且不可誤刪他人鎖
	 *     Given 節點 A 取得 flow-control 鎖（TTL=30 秒）
	 *     When 節點 B 嘗試搶鎖、之後寫入一筆已過期的鎖並由節點 B 再次搶佔
	 *     Then 有效期間節點 B 搶鎖回傳 false；過期後節點 B 成功搶佔且節點 A 呼叫 releaseLock 不得刪掉節點 B 的鎖
	 * </pre>
	 */
	@Test
	void shouldEnforceMutualExclusionAndStealExpiredLock() {
		boolean acquiredA = distributeLockManagerPort.acquireLock("flow-control", "node-A", Duration.ofSeconds(30));
		boolean acquiredBWhileAlive = distributeLockManagerPort.acquireLock("flow-control", "node-B", Duration.ofSeconds(30));
		assertThat(acquiredA).isTrue();
		assertThat(acquiredBWhileAlive).isFalse();

		distributedLockRepository.deleteAll();
		Instant past = Instant.now(clock).minusSeconds(5);
		distributedLockRepository.saveAndFlush(
				new DistributedLock("lock:flow-control", "crashed-node", past, past.minusSeconds(30)));

		boolean stolenByB = distributeLockManagerPort.acquireLock("flow-control", "node-B", Duration.ofSeconds(30));
		assertThat(stolenByB).isTrue();

		distributeLockManagerPort.releaseLock("flow-control", "crashed-node");
		assertThat(distributedLockRepository.findById("lock:flow-control"))
				.isPresent()
				.get()
				.extracting(DistributedLock::getOwnerId)
				.isEqualTo("node-B");

		Instant ancient = Instant.now(clock).minus(Duration.ofHours(3));
		distributedLockRepository.saveAndFlush(
				new DistributedLock("lock:ancient-task", "old-node", ancient, ancient.minusSeconds(30)));
		int cleared = distributeLockManagerPort.clearAllExpiredLocks();
		assertThat(cleared).isEqualTo(1);
		assertThat(distributedLockRepository.findById("lock:ancient-task")).isEmpty();
	}

	/**
	 * <pre>
	 * Feature: Pull 拉取消費、classType 反序列化、超時回收與死信隔離（BUG-04 / DIST-01）
	 *   Scenario: 子專案主動呼叫 claimQueuedRequests 拉取請求並依 classType 反序列化處理與回報狀態
	 *     Given flow-control 有 1 筆 PENDING 與 1 筆超時 PROCESSING 請求；poison-bucket 有 1 筆 maxRetries=2 的請求
	 *     When 子專案呼叫 claimQueuedRequests 並分別回報 markRequestDone 與 markRequestFailed
	 *     Then flow-control 兩筆皆被認領為 PROCESSING、成功反序列化並標記 DONE；poison-bucket 失敗兩次轉 DEAD 後不再被撈出
	 * </pre>
	 */
	@Test
	void shouldSupportPullConsumptionWithClassTypeDeserializationAndDeadLetterIsolation() throws Exception {
		// 1. 排入一筆真實 TestPayload（flow-control 初始 0 Token -> 入隊）
		testFlowClient.sendRequest(new TestPayload("queued-1", "pull-test", "desc"));

		// 2. 插入一筆超時卡死的 PROCESSING 請求（超過 60 秒超時門檻）
		QueuedRequest stuck = new QueuedRequest();
		stuck.create(CreateQueuedRequestCommand.builder()
				.bucketName("flow-control")
				.system("FlowControlService")
				.type("send-request")
				.classType(TestPayload.class.getName())
				.content("{\"uuid\":\"stuck-1\",\"name\":\"recovered\",\"description\":\"from timeout\"}")
				.build(), Instant.now(clock).minusSeconds(180));
		stuck.markProcessing(Instant.now(clock).minusSeconds(120));
		requestQueueRepository.saveAndFlush(stuck);

		// 嚴格分離驗證：尚未由 ProcessFlowJob 補水前，直接 Pull 不可順帶補發
		assertThat(tokenBucketCommandService.claimQueuedRequests("flow-control")).isEmpty();
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("flow-control")).isZero();

		// 維護排程執行：初次補發 10 Token + 回收超時卡死的 stuck 請求回 PENDING
		assertThat(processFlowJob.maintainBucket("flow-control")).isTrue();
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("flow-control")).isEqualTo(10);

		// 子專案主動 Pull：依剩餘 Token 認領 2 筆並標記 PROCESSING -> 原子批次扣 2 Token 剩 8
		List<QueuedRequestGottenResult> claimed = tokenBucketCommandService.claimQueuedRequests("flow-control");
		assertThat(claimed).hasSize(2);
		assertThat(claimed).allMatch(r -> RequestStatus.PROCESSING.name().equals(r.status()));
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("flow-control")).isEqualTo(8);

		// 子專案依 classType 透過 PayloadSerializerPort 安全反序列化並回報 DONE
		for (QueuedRequestGottenResult item : claimed) {
			TestPayload restored = payloadSerializerPort.deserialize(
					item.content(), item.classType(), TestPayload.class);
			testFlowClient.replay(restored);
			tokenBucketCommandService.markRequestDone(item.uuid());
		}

		assertThat(testFlowClient.getQueuedReplayCount()).isEqualTo(2);
		assertThat(requestQueueRepository.findAll()).allMatch(r -> r.getStatus() == RequestStatus.DONE);

		// 3. 驗證有毒請求（maxRetries=2）兩次失敗後轉為 DEAD，第三次拉取不再撈出也不扣 Token
		QueuedRequest poison = new QueuedRequest();
		poison.create(CreateQueuedRequestCommand.builder()
				.bucketName("poison-bucket")
				.system("PoisonApi")
				.type("always-fail")
				.classType(String.class.getName())
				.content("\"bad\"")
				.maxRetries(2)
				.build(), Instant.now(clock));
		requestQueueRepository.saveAndFlush(poison);

		List<QueuedRequestGottenResult> firstPull = tokenBucketCommandService.claimQueuedRequests("poison-bucket");
		assertThat(firstPull).hasSize(1);
		tokenBucketCommandService.markRequestFailed(poison.getUuid(), "attempt 1 failed");
		QueuedRequest afterFirstFail = requestQueueRepository.findById(poison.getUuid()).orElseThrow();
		assertThat(afterFirstFail.getStatus()).isEqualTo(RequestStatus.ERROR);
		assertThat(afterFirstFail.getRetryCount()).isEqualTo(1);

		List<QueuedRequestGottenResult> secondPull = tokenBucketCommandService.claimQueuedRequests("poison-bucket");
		assertThat(secondPull).hasSize(1);
		tokenBucketCommandService.markRequestFailed(poison.getUuid(), "attempt 2 failed");
		QueuedRequest afterSecondFail = requestQueueRepository.findById(poison.getUuid()).orElseThrow();
		assertThat(afterSecondFail.getStatus()).isEqualTo(RequestStatus.DEAD);
		assertThat(afterSecondFail.getRetryCount()).isEqualTo(2);

		int tokensBeforeThirdPull = tokenBucketManagerPort.getAvailableTokenCount("poison-bucket");
		List<QueuedRequestGottenResult> thirdPull = tokenBucketCommandService.claimQueuedRequests("poison-bucket");
		assertThat(thirdPull).isEmpty();
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("poison-bucket")).isEqualTo(tokensBeforeThirdPull);
	}

	/**
	 * <pre>
	 * Feature: 高併發原子扣減 Token 一致性（DIST-01）
	 *   Scenario: 30 個併發執行緒同時搶奪僅有 10 個 Token 的令牌桶
	 *     Given flow-control 令牌桶有 10 個 Token
	 *     When 30 個執行緒同時呼叫 acquireToken("flow-control")
	 *     Then 嚴格僅有 10 個執行緒成功取得 Token，其餘 20 個失敗，且剩餘 Token 數嚴格為 0
	 * </pre>
	 */
	@Test
	void shouldStrictlyLimitConcurrentTokenAcquisitionWithoutOverselling() throws Exception {
		tokenBucketManagerPort.fillTokens("flow-control", 10);

		int threadCount = 30;
		ExecutorService pool = Executors.newFixedThreadPool(threadCount);
		CountDownLatch ready = new CountDownLatch(threadCount);
		CountDownLatch start = new CountDownLatch(1);
		AtomicInteger successCount = new AtomicInteger(0);

		try {
			List<Callable<Boolean>> tasks = new ArrayList<>();
			for (int i = 0; i < threadCount; i++) {
				tasks.add(() -> {
					ready.countDown();
					start.await();
					boolean ok = tokenBucketManagerPort.acquireToken("flow-control");
					if (ok) {
						successCount.incrementAndGet();
					}
					return ok;
				});
			}

			List<Future<Boolean>> futures = new ArrayList<>();
			for (Callable<Boolean> task : tasks) {
				futures.add(pool.submit(task));
			}
			ready.await();
			start.countDown();

			for (Future<Boolean> future : futures) {
				future.get();
			}
		} finally {
			pool.shutdownNow();
		}

		assertThat(successCount.get()).isEqualTo(10);
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("flow-control")).isZero();
	}

	/**
	 * <pre>
	 * Feature: 監控查詢 REST API（BUG-06 / MOD-01）
	 *   Scenario: 查詢存在且排隊超過 10 筆的令牌桶，以及查詢不存在的令牌桶
	 *     Given flow-control 桶有 12 筆 PENDING 請求與 5 個剩餘 Token
	 *     When 呼叫 GET /flow-control/monitor?bucket=flow-control 與 ?bucket=missing-bucket
	 *     Then 存在的桶應回傳 200 且 requestNum=12（總數）、content 長度=10；不存在的桶應回傳 404
	 * </pre>
	 */
	@Test
	void shouldReturnAccurateTotalQueueCountAnd404ForUnknownBucket() throws Exception {
		tokenBucketManagerPort.fillTokens("flow-control", 5);
		Instant base = Instant.parse("2026-12-09T15:00:00Z");

		for (int i = 0; i < 12; i++) {
			QueuedRequest req = new QueuedRequest();
			req.create(CreateQueuedRequestCommand.builder()
					.bucketName("flow-control")
					.system("FlowControlService")
					.type("send-request")
					.classType(TestPayload.class.getName())
					.content("{\"uuid\":\"u-" + i + "\"}")
					.build(), base.plusSeconds(i));
			requestQueueRepository.save(req);
		}
		requestQueueRepository.flush();

		mockMvc.perform(get("/flow-control/monitor").param("bucket", "flow-control"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.code").value("200"))
				.andExpect(jsonPath("$.data.bucketName").value("flow-control"))
				.andExpect(jsonPath("$.data.tokenNum").value(5))
				.andExpect(jsonPath("$.data.capacity").value(100))
				.andExpect(jsonPath("$.data.refillIntervalMinutes").value(1))
				.andExpect(jsonPath("$.data.refillTokenNum").value(10))
				.andExpect(jsonPath("$.data.requestNum").value(12))
				.andExpect(jsonPath("$.data.requestQueueContent.length()").value(10));

		mockMvc.perform(get("/flow-control/monitor").param("bucket", "missing-bucket"))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("404"));
	}

	/**
	 * <pre>
	 * Feature: Per-Bucket 獨立排程與桶間隔離
	 *   Scenario: 為不同令牌桶註冊各自獨立的 Quartz Job，觸發 A 桶排程時不得影響 B 桶
	 *     Given bucket-a 與 bucket-b 兩個初始皆為 0 Token 的令牌桶，各自透過 JobConfigurationFactory 註冊專屬 JobKey
	 *     When 僅觸發帶 bucket-a JobDataMap 的 ProcessFlowJob.execute()
	 *     Then Quartz 應存在兩支獨立 JobDetail；僅 bucket-a 完成補發（tokenCount=5），bucket-b 仍維持 0 Token 不受影響
	 * </pre>
	 */
	@Test
	void shouldRegisterIndependentJobsPerBucketAndIsolateExecution() throws Exception {
		tokenBucketManagerPort.generateTokenBucket("bucket-a", "SystemA", 0, 20, 1, 5);
		tokenBucketManagerPort.generateTokenBucket("bucket-b", "SystemB", 0, 20, 1, 5);

		String jobNameA = ScheduleJobRegistrar.buildBucketJobName("bucket-a");
		String jobNameB = ScheduleJobRegistrar.buildBucketJobName("bucket-b");
		jobConfigurationFactory.registerSchedule(
				ProcessFlowJob.class, jobNameA, ScheduleJobRegistrar.FLOW_CONTROL_GROUP,
				jobNameA + "-trigger", "0 0 0 1 1 ? 2099", true,
				Map.of(ProcessFlowJob.JOB_DATA_BUCKET_NAME, "bucket-a"));
		jobConfigurationFactory.registerSchedule(
				ProcessFlowJob.class, jobNameB, ScheduleJobRegistrar.FLOW_CONTROL_GROUP,
				jobNameB + "-trigger", "0 0 0 1 1 ? 2099", true,
				Map.of(ProcessFlowJob.JOB_DATA_BUCKET_NAME, "bucket-b"));

		JobKey keyA = JobKey.jobKey(jobNameA, ScheduleJobRegistrar.FLOW_CONTROL_GROUP);
		JobKey keyB = JobKey.jobKey(jobNameB, ScheduleJobRegistrar.FLOW_CONTROL_GROUP);
		assertThat(scheduler.checkExists(keyA)).isTrue();
		assertThat(scheduler.checkExists(keyB)).isTrue();

		JobDetail detailA = scheduler.getJobDetail(keyA);
		assertThat(detailA.getJobDataMap().getString(ProcessFlowJob.JOB_DATA_BUCKET_NAME)).isEqualTo("bucket-a");

		// 模擬僅觸發 bucket-a 的獨立排程
		JobExecutionContext mockContext = Mockito.mock(JobExecutionContext.class);
		Mockito.when(mockContext.getMergedJobDataMap()).thenReturn(new JobDataMap(detailA.getJobDataMap()));
		Mockito.when(mockContext.getJobDetail()).thenReturn(detailA);

		processFlowJob.execute(mockContext);

		assertThat(tokenBucketManagerPort.getAvailableTokenCount("bucket-a")).isEqualTo(5);
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("bucket-b")).isZero();

		scheduler.deleteJob(keyA);
		scheduler.deleteJob(keyB);
	}

	/**
	 * <pre>
	 * Feature: CAS 原子補發防重複補水（Double-Refill 防護）
	 *   Scenario: 10 個併發執行緒同時呼叫 fillTokensByInterval 嘗試對同一新桶補發
	 *     Given flow-control 令牌桶初始 tokenCount=0、refillAmount=10、lastRefillTime=null
	 *     When 10 個執行緒在無外層鎖情況下同時呼叫 fillTokensByInterval("flow-control")
	 *     Then CAS 條件（lastRefillTime IS NULL）應確保僅有 1 個執行緒成功補發，最終 tokenCount 嚴格為 10
	 * </pre>
	 */
	@Test
	void shouldRefillOnlyOnceUnderConcurrentCasCalls() throws Exception {
		int threadCount = 10;
		ExecutorService pool = Executors.newFixedThreadPool(threadCount);
		CountDownLatch ready = new CountDownLatch(threadCount);
		CountDownLatch start = new CountDownLatch(1);

		try {
			List<Callable<Void>> tasks = new ArrayList<>();
			for (int i = 0; i < threadCount; i++) {
				tasks.add(() -> {
					ready.countDown();
					start.await();
					tokenBucketManagerPort.fillTokensByInterval("flow-control");
					return null;
				});
			}

			List<Future<Void>> futures = new ArrayList<>();
			for (Callable<Void> task : tasks) {
				futures.add(pool.submit(task));
			}
			ready.await();
			start.countDown();

			for (Future<Void> future : futures) {
				future.get();
			}
		} finally {
			pool.shutdownNow();
		}

		assertThat(tokenBucketManagerPort.getAvailableTokenCount("flow-control")).isEqualTo(10);
	}

	/**
	 * <pre>
	 * Feature: Quartz CronTrigger Misfire 防連環追趕保護
	 *   Scenario: 透過 JobConfigurationFactory 註冊 Cron 排程
	 *     Given 使用標準 Cron 表達式註冊一個測試排程至 Quartz
	 *     When 查詢該排程對應的 Trigger 設定
	 *     Then 該 Trigger 應為 CronTrigger 且 Misfire 策略為 MISFIRE_INSTRUCTION_DO_NOTHING
	 * </pre>
	 */
	@Test
	void shouldApplyDoNothingMisfireInstructionToRegisteredCronTriggers() throws Exception {
		String jobName = "misfire-policy-check-job";
		String triggerName = "misfire-policy-check-trigger";
		String group = ScheduleJobRegistrar.FLOW_CONTROL_GROUP;

		try {
			jobConfigurationFactory.registerSchedule(
					ProcessFlowJob.class, jobName, group, triggerName,
					"0 0/1 * * * ?", true,
					Map.of(ProcessFlowJob.JOB_DATA_BUCKET_NAME, "flow-control"));

			Trigger trigger = scheduler.getTrigger(TriggerKey.triggerKey(triggerName, group));
			assertThat(trigger).isInstanceOf(CronTrigger.class);
			assertThat(trigger.getMisfireInstruction()).isEqualTo(CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING);
		} finally {
			scheduler.deleteJob(JobKey.jobKey(jobName, group));
		}
	}

	/**
	 * <pre>
	 * Feature: Pull 拉取消費單輪批次上限控制（防止單輪超時觸發重複執行）
	 *   Scenario: 令牌桶內有充足 Token 與多筆排隊請求時，指定 maxBatchSize 分批認領並拒絕非法上限
	 *     Given flow-control 令牌桶有 10 個可用 Token 且佇列有 7 筆 PENDING 請求
	 *     When 連續三次呼叫 claimQueuedRequests("flow-control", 3)，並測試傳入 0 與 -1
	 *     Then 三次依序認領 3、3、1 筆，Token 同步依序扣減至 7、4、3，且非法 maxBatchSize 應拋出 IllegalArgumentException
	 * </pre>
	 */
	@Test
	void shouldCapClaimedRequestsByMaxBatchSizeAndRejectNonPositiveLimit() {
		tokenBucketManagerPort.fillTokens("flow-control", 10);
		Instant base = Instant.parse("2026-12-10T00:00:00Z");

		for (int i = 0; i < 7; i++) {
			QueuedRequest req = new QueuedRequest();
			req.create(CreateQueuedRequestCommand.builder()
					.bucketName("flow-control")
					.system("FlowControlService")
					.type("send-request")
					.classType(TestPayload.class.getName())
					.content("{\"uuid\":\"batch-" + i + "\"}")
					.build(), base.plusSeconds(i));
			requestQueueRepository.save(req);
		}
		requestQueueRepository.flush();

		List<QueuedRequestGottenResult> round1 = tokenBucketCommandService.claimQueuedRequests("flow-control", 3);
		assertThat(round1).hasSize(3);
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("flow-control")).isEqualTo(7);

		List<QueuedRequestGottenResult> round2 = tokenBucketCommandService.claimQueuedRequests("flow-control", 3);
		assertThat(round2).hasSize(3);
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("flow-control")).isEqualTo(4);

		List<QueuedRequestGottenResult> round3 = tokenBucketCommandService.claimQueuedRequests("flow-control", 3);
		assertThat(round3).hasSize(1);
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("flow-control")).isEqualTo(3);

		assertThat(tokenBucketCommandService.claimQueuedRequests("flow-control", 3)).isEmpty();
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("flow-control")).isEqualTo(3);

		assertThatThrownBy(() -> tokenBucketCommandService.claimQueuedRequests("flow-control", 0))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> tokenBucketCommandService.claimQueuedRequests("flow-control", -5))
				.isInstanceOf(IllegalArgumentException.class);
	}

	/**
	 * <pre>
	 * Feature: 定時補水平滑化（取消跨區間倍數暴衝）
	 *   Scenario: 當距離上次補發已超過多個區間（例如慢 Cron 或停機恢復）時，單次補發僅補 1 份 refillAmount
	 *     Given 一個 capacity=50、refillIntervalMinutes=1、refillAmount=2、tokenCount=0 且 lastRefillTime 為 10 分鐘前的令牌桶
	 *     When 呼叫 fillTokensByInterval 補發一次，再立即重複呼叫一次
	 *     Then 第一次僅平穩補發 2 枚（絕不跨區間補 20 枚），第二次因剛更新 lastRefillTime 而維持 2 枚不重複補發
	 * </pre>
	 */
	@Test
	void shouldRefillExactlyOneBatchWithoutCatchUpBurstWhenMultipleIntervalsElapsed() {
		tokenBucketManagerPort.generateTokenBucket("smooth-refill", "ExternalApi", 0, 50, 1, 2);

		// 模擬 10 分鐘前曾補水（例如排程暫停 10 分鐘後恢復，或 Cron 設為每 2 分鐘觸發）
		Instant tenMinutesAgo = Instant.now(clock).minusSeconds(600);
		transactionTemplate.executeWithoutResult(
				status -> tokenBucketRepository.refillFirstTimeCas("smooth-refill", 2, tenMinutesAgo));
		tokenBucketManagerPort.clearTokens("smooth-refill");
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("smooth-refill")).isEqualTo(0);

		// 單次達標應固定僅補 1 份 refillAmount（2 枚），不依經過區間倍數暴衝成 20 枚
		tokenBucketManagerPort.fillTokensByInterval("smooth-refill");
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("smooth-refill")).isEqualTo(2);

		// 立即再次呼叫應因未達下一輪間隔而維持 2 枚
		tokenBucketManagerPort.fillTokensByInterval("smooth-refill");
		assertThat(tokenBucketManagerPort.getAvailableTokenCount("smooth-refill")).isEqualTo(2);
	}

	@TestConfiguration
	static class TestFlowConfig {

		@Bean
		TestFlowClient testFlowClient() {
			return new TestFlowClient();
		}
	}

	static class TestFlowClient {
		private final AtomicInteger directExecutionCount = new AtomicInteger(0);
		private final AtomicInteger queuedReplayCount = new AtomicInteger(0);

		@FlowControl(
				bucket = "flow-control",
				system = "FlowControlService",
				type = "send-request",
				overflowStrategy = OverflowStrategy.QUEUE
		)
		public void sendRequest(TestPayload payload) {
			directExecutionCount.incrementAndGet();
		}

		public void replay(TestPayload payload) {
			queuedReplayCount.incrementAndGet();
		}

		@FlowControl(
				bucket = "reject-bucket",
				overflowStrategy = OverflowStrategy.REJECT
		)
		public String callExternalRejectMode(String payload) {
			return "OK:" + payload;
		}

		@FlowControl(
				bucket = "refund-bucket",
				overflowStrategy = OverflowStrategy.REJECT,
				refundOnException = true
		)
		public void callAndFail(String payload) {
			throw new IllegalStateException("downstream failure");
		}

		public int getDirectExecutionCount() {
			return directExecutionCount.get();
		}

		public int getQueuedReplayCount() {
			return queuedReplayCount.get();
		}

		public void reset() {
			directExecutionCount.set(0);
			queuedReplayCount.set(0);
		}
	}

	@Data
	@NoArgsConstructor
	@AllArgsConstructor
	static class TestPayload {
		private String uuid;
		private String name;
		private String description;
	}
}

package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.application.shared.dto.bucket.TokenBucketGottenResult;
import com.example.demo.infrastructure.persistence.bucket.repository.TokenBucketRepository;
import com.example.demo.util.DateTransformUtil;

/**
 * 令牌桶維運與動態調參控制 API 整合測試
 *
 * <p>
 * 驗證 {@code TokenBucketAdminController} 與 {@code TokenBucketCommandService} 在高峰縮容、
 * 離峰擴容、手動補水／清空、安全護欄驗證、404 處理以及併發扣減與調參原子性下的行為。
 * </p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TokenBucketAdminApiTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TokenBucketManagerPort tokenBucketManagerPort;

	@Autowired
	private TokenBucketRepository tokenBucketRepository;

	@Autowired
	private TransactionTemplate transactionTemplate;

	private final List<String> createdBuckets = new ArrayList<>();

	@AfterEach
	void tearDown() {
		for (String bucketName : createdBuckets) {
			tokenBucketRepository.findByBucketName(bucketName)
					.ifPresent(tokenBucketRepository::delete);
		}
		createdBuckets.clear();
	}

	private String createTestBucket(String bucketName, int tokenCount, int capacity,
			int refillIntervalMinutes, int refillAmount) {
		createdBuckets.add(bucketName);
		tokenBucketManagerPort.generateTokenBucket(
				bucketName, "TestSystem", tokenCount, capacity, refillIntervalMinutes, refillAmount);
		return bucketName;
	}

	/**
	 * <pre>
	 * Feature: 資料庫驅動之令牌桶註冊建立、防重與刪除註銷
	 *   Scenario: 透過管理 API 建立新令牌桶、阻擋重複註冊、驗證非法參數並完成刪除
	 *     Given 資料庫尚未存在名為 admin-lifecycle-bucket 的令牌桶
	 *     When 呼叫 POST /flow-control/buckets 建立，再次重複建立，測試超限參數，最後呼叫 DELETE 移除並重複刪除
	 *     Then 首次建立回傳 201 且落盤 DB、重複建立回傳 409、非法參數回傳 400、刪除回傳 200 且再次刪除回傳 404
	 * </pre>
	 */
	@Test
	void shouldCreateRejectDuplicateValidateAndDeleteBucketViaAdminApi() throws Exception {
		String bucketName = "admin-lifecycle-bucket";
		createdBuckets.add(bucketName);

		String createBody = """
				{
				  "bucketName": "admin-lifecycle-bucket",
				  "system": "LifecycleService",
				  "initialTokens": 15,
				  "capacity": 100,
				  "refillIntervalMinutes": 2,
				  "refillAmount": 10
				}
				""";

		// 1. 首次建立 -> 201 Created
		mockMvc.perform(post("/flow-control/buckets")
						.contentType(MediaType.APPLICATION_JSON)
						.content(createBody))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.code").value("201"))
				.andExpect(jsonPath("$.data.bucketName").value(bucketName))
				.andExpect(jsonPath("$.data.system").value("LifecycleService"))
				.andExpect(jsonPath("$.data.tokenCount").value(15))
				.andExpect(jsonPath("$.data.capacity").value(100))
				.andExpect(jsonPath("$.data.refillIntervalMinutes").value(2))
				.andExpect(jsonPath("$.data.refillAmount").value(10));

		assertThat(tokenBucketManagerPort.findByBucketName(bucketName)).isPresent();

		// 2. 重複建立 -> 409 Conflict
		mockMvc.perform(post("/flow-control/buckets")
						.contentType(MediaType.APPLICATION_JSON)
						.content(createBody))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("409"));

		// 3. 非法參數（initialTokens > capacity）-> 400 Bad Request
		mockMvc.perform(post("/flow-control/buckets")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "bucketName": "admin-invalid-bucket",
								  "initialTokens": 50,
								  "capacity": 20,
								  "refillIntervalMinutes": 1,
								  "refillAmount": 5
								}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));

		// 4. 刪除 -> 200 OK
		mockMvc.perform(delete("/flow-control/buckets/{bucketName}", bucketName))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.code").value("200"))
				.andExpect(jsonPath("$.bucketName").value(bucketName));

		assertThat(tokenBucketManagerPort.findByBucketName(bucketName)).isEmpty();

		// 5. 再次刪除 -> 404 Not Found
		mockMvc.perform(delete("/flow-control/buckets/{bucketName}", bucketName))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("404"));
	}

	/**
	 * <pre>
	 * Feature: 動態調整令牌桶參數（高峰硬縮容）
	 *   Scenario: 預設啟用裁切與重設補發時間窗口進行高峰縮容
	 *     Given 資料庫存在一個容量 100、剩餘 80 個 Token、每 1 分鐘補發 20 個的令牌桶
	 *     When 透過 PATCH /flow-control/buckets/{name}/config 將容量降至 20、間隔改為 3 分鐘、補發量改為 5（未傳布林選項）
	 *     Then API 回傳 HTTP 200，剩餘 Token 立即裁切為 20，新參數生效且 lastRefillTime 已重設為當下 UTC 時間
	 * </pre>
	 */
	@Test
	void shouldHardShrinkBucketAndResetRefillWindowByDefault() throws Exception {
		String bucketName = createTestBucket("admin-hard-shrink-bucket", 80, 100, 1, 20);

		String body = """
				{
				  "capacity": 20,
				  "refillIntervalMinutes": 3,
				  "refillAmount": 5
				}
				""";

		mockMvc.perform(patch("/flow-control/buckets/{bucketName}/config", bucketName)
						.contentType(MediaType.APPLICATION_JSON)
						.content(body))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.code").value("200"))
				.andExpect(jsonPath("$.data.bucketName").value(bucketName))
				.andExpect(jsonPath("$.data.capacity").value(20))
				.andExpect(jsonPath("$.data.tokenCount").value(20))
				.andExpect(jsonPath("$.data.refillIntervalMinutes").value(3))
				.andExpect(jsonPath("$.data.refillAmount").value(5))
				.andExpect(jsonPath("$.data.lastRefillTime", notNullValue()));

		TokenBucketGottenResult updated = tokenBucketManagerPort.findByBucketName(bucketName).orElseThrow();
		assertThat(updated.capacity()).isEqualTo(20);
		assertThat(updated.tokenCount()).isEqualTo(20);
		assertThat(updated.refillIntervalMinutes()).isEqualTo(3);
		assertThat(updated.refillAmount()).isEqualTo(5);
		assertThat(updated.lastRefillTime()).isNotNull();
	}

	/**
	 * <pre>
	 * Feature: 動態調整令牌桶參數（高峰軟縮容）
	 *   Scenario: 關閉裁切與時間窗口重設以保留既有 Token 與補發時間基準
	 *     Given 資料庫存在一個容量 100、剩餘 80 個 Token 且已有固定上次補發時間的令牌桶
	 *     When 透過 PATCH /flow-control/buckets/{name}/config 設定 capacity=20 且 clampCurrentTokens=false、resetRefillWindow=false
	 *     Then API 回傳 HTTP 200，容量上限降為 20，但既有 80 個 Token 與上次補發時間維持不變
	 * </pre>
	 */
	@Test
	void shouldSoftShrinkBucketAndPreserveExistingTokensAndLastRefillTime() throws Exception {
		String bucketName = createTestBucket("admin-soft-shrink-bucket", 80, 100, 1, 20);
		Instant originalLastRefillTime = Instant.now().minus(2, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
		transactionTemplate.executeWithoutResult(
				status -> tokenBucketRepository.refillTokensAtomically(bucketName, 0, originalLastRefillTime));

		String body = """
				{
				  "capacity": 20,
				  "refillIntervalMinutes": 5,
				  "refillAmount": 5,
				  "clampCurrentTokens": false,
				  "resetRefillWindow": false
				}
				""";

		String expectedTimeStr = DateTransformUtil.format(
				DateTransformUtil.DEFAULT_DATE_TIME_PATTERN, originalLastRefillTime);

		mockMvc.perform(patch("/flow-control/buckets/{bucketName}/config", bucketName)
						.contentType(MediaType.APPLICATION_JSON)
						.content(body))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.code").value("200"))
				.andExpect(jsonPath("$.data.capacity").value(20))
				.andExpect(jsonPath("$.data.tokenCount").value(80))
				.andExpect(jsonPath("$.data.refillIntervalMinutes").value(5))
				.andExpect(jsonPath("$.data.refillAmount").value(5))
				.andExpect(jsonPath("$.data.lastRefillTime").value(expectedTimeStr));

		TokenBucketGottenResult updated = tokenBucketManagerPort.findByBucketName(bucketName).orElseThrow();
		assertThat(updated.tokenCount()).isEqualTo(80);
		assertThat(updated.lastRefillTime().truncatedTo(ChronoUnit.SECONDS)).isEqualTo(originalLastRefillTime);
	}

	/**
	 * <pre>
	 * Feature: 離峰擴容、手動補水、緊急清空與清單查詢
	 *   Scenario: 依序執行擴容、超量手動補水（受容量上限保護）、清空熔斷與清單查詢
	 *     Given 資料庫存在一個初始容量 50、剩餘 10 個 Token 的令牌桶
	 *     When 先以 PATCH 擴容至 500，再呼叫 POST /refill 補發 600，接著呼叫 POST /clear，最後呼叫 GET /flow-control/buckets
	 *     Then 補發後 Token 上限受控於 500，清空後 Token 歸零，且清單查詢包含該令牌桶名稱
	 * </pre>
	 */
	@Test
	void shouldScaleUpRefillClearAndListBuckets() throws Exception {
		String bucketName = createTestBucket("admin-ops-bucket", 10, 50, 5, 5);

		// 1. 離峰擴容
		mockMvc.perform(patch("/flow-control/buckets/{bucketName}/config", bucketName)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "capacity": 500,
								  "refillIntervalMinutes": 1,
								  "refillAmount": 100
								}
								"""))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.capacity").value(500))
				.andExpect(jsonPath("$.data.tokenCount").value(10))
				.andExpect(jsonPath("$.data.refillIntervalMinutes").value(1))
				.andExpect(jsonPath("$.data.refillAmount").value(100));

		// 2. 手動補水（600 超過 500 上限，應受限於 500）
		mockMvc.perform(post("/flow-control/buckets/{bucketName}/refill", bucketName)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "amount": 600
								}
								"""))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.code").value("200"))
				.andExpect(jsonPath("$.data.tokenCount").value(500));

		// 3. 緊急清空
		mockMvc.perform(post("/flow-control/buckets/{bucketName}/clear", bucketName))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.code").value("200"))
				.andExpect(jsonPath("$.data.tokenCount").value(0));

		// 4. 查詢已註冊令牌桶清單
		mockMvc.perform(get("/flow-control/buckets"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.code").value("200"))
				.andExpect(jsonPath("$.data", hasItem(bucketName)));
	}

	/**
	 * <pre>
	 * Feature: 動態調參安全護欄與參數驗證
	 *   Scenario: 傳入非法參數或超過 maxCapacityLimit 上限時拒絕更新
	 *     Given 測試環境設定 max-capacity-limit 為 1000 且存在合法令牌桶
	 *     When 傳入 capacity<=0、capacity>1000、refillIntervalMinutes<=0、refillAmount<0 或 refill amount<=0
	 *     Then 所有非法請求皆回傳 HTTP 400 且原令牌桶資料維持不變
	 * </pre>
	 */
	@Test
	void shouldReturnBadRequestWhenParametersViolateGuardrails() throws Exception {
		String bucketName = createTestBucket("admin-guardrail-bucket", 30, 100, 1, 10);

		// capacity <= 0
		mockMvc.perform(patch("/flow-control/buckets/{bucketName}/config", bucketName)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"capacity": 0, "refillIntervalMinutes": 1, "refillAmount": 10}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));

		// capacity 超過測試上限 1000
		mockMvc.perform(patch("/flow-control/buckets/{bucketName}/config", bucketName)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"capacity": 1001, "refillIntervalMinutes": 1, "refillAmount": 10}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));

		// refillIntervalMinutes <= 0
		mockMvc.perform(patch("/flow-control/buckets/{bucketName}/config", bucketName)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"capacity": 100, "refillIntervalMinutes": 0, "refillAmount": 10}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));

		// refillAmount < 0
		mockMvc.perform(patch("/flow-control/buckets/{bucketName}/config", bucketName)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"capacity": 100, "refillIntervalMinutes": 1, "refillAmount": -1}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));

		// refill amount <= 0
		mockMvc.perform(post("/flow-control/buckets/{bucketName}/refill", bucketName)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"amount": 0}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));

		// 驗證原資料未被破壞
		TokenBucketGottenResult unchanged = tokenBucketManagerPort.findByBucketName(bucketName).orElseThrow();
		assertThat(unchanged.capacity()).isEqualTo(100);
		assertThat(unchanged.tokenCount()).isEqualTo(30);
	}

	/**
	 * <pre>
	 * Feature: 不存在令牌桶之錯誤處理
	 *   Scenario: 對不存在的令牌桶呼叫調參、補水或清空端點
	 *     Given 資料庫不存在名為 missing-admin-bucket 的令牌桶
	 *     When 呼叫 PATCH /config、POST /refill 或 POST /clear
	 *     Then 三支端點皆回傳 HTTP 404 與統一錯誤載體
	 * </pre>
	 */
	@Test
	void shouldReturnNotFoundWhenBucketDoesNotExist() throws Exception {
		String missingBucket = "missing-admin-bucket";

		mockMvc.perform(patch("/flow-control/buckets/{bucketName}/config", missingBucket)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"capacity": 50, "refillIntervalMinutes": 2, "refillAmount": 10}
								"""))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("404"));

		mockMvc.perform(post("/flow-control/buckets/{bucketName}/refill", missingBucket)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"amount": 10}
								"""))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("404"));

		mockMvc.perform(post("/flow-control/buckets/{bucketName}/clear", missingBucket))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("404"));
	}

	/**
	 * <pre>
	 * Feature: 併發扣減與動態調參原子性
	 *   Scenario: 多執行緒即時消耗 Token 的同時執行線上擴容，不可遺失任何扣減紀錄
	 *     Given 資料庫存在初始 100 個 Token、容量 100 的令牌桶
	 *     When 20 個執行緒併發呼叫 acquireToken，同時背景執行 PATCH 動態擴容至 300
	 *     Then 所有請求皆正常完成，剩餘 Token 數加上實際扣減數嚴格等於 100（零遺失更新），且新容量 300 生效
	 * </pre>
	 */
	@Test
	void shouldNotLoseTokenDeductionsDuringConcurrentConfigUpdate() throws Exception {
		String bucketName = createTestBucket("admin-concurrent-bucket", 100, 100, 1, 10);
		int workerCount = 20;
		ExecutorService executor = Executors.newFixedThreadPool(workerCount + 1);
		CountDownLatch startLatch = new CountDownLatch(1);
		AtomicInteger acquiredCount = new AtomicInteger(0);
		List<Future<?>> futures = new ArrayList<>();

		try {
			for (int i = 0; i < workerCount; i++) {
				futures.add(executor.submit(() -> {
					startLatch.await(5, TimeUnit.SECONDS);
					if (tokenBucketManagerPort.acquireToken(bucketName)) {
						acquiredCount.incrementAndGet();
					}
					return null;
				}));
			}

			futures.add(executor.submit(() -> {
				startLatch.await(5, TimeUnit.SECONDS);
				mockMvc.perform(patch("/flow-control/buckets/{bucketName}/config", bucketName)
								.contentType(MediaType.APPLICATION_JSON)
								.content("""
										{
										  "capacity": 300,
										  "refillIntervalMinutes": 2,
										  "refillAmount": 50,
										  "clampCurrentTokens": true,
										  "resetRefillWindow": true
										}
										"""))
						.andExpect(status().isOk());
				return null;
			}));

			startLatch.countDown();
			for (Future<?> future : futures) {
				future.get(15, TimeUnit.SECONDS);
			}
		} finally {
			executor.shutdownNow();
		}

		TokenBucketGottenResult finalState = tokenBucketManagerPort.findByBucketName(bucketName).orElseThrow();
		assertThat(finalState.capacity()).isEqualTo(300);
		assertThat(finalState.refillIntervalMinutes()).isEqualTo(2);
		assertThat(finalState.refillAmount()).isEqualTo(50);
		assertThat(finalState.tokenCount() + acquiredCount.get()).isEqualTo(100);
	}
}

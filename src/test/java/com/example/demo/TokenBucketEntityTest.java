package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.example.demo.application.shared.command.CreateQueuedRequestCommand;
import com.example.demo.application.shared.command.CreateTokenBucketCommand;
import com.example.demo.infrastructure.persistence.bucket.entity.TokenBucket;
import com.example.demo.infrastructure.persistence.queue.entity.QueuedRequest;
import com.example.demo.infrastructure.persistence.queue.vo.RequestStatus;

/**
 * 令牌桶與排隊請求實體邊界與狀態流轉單元測試
 */
class TokenBucketEntityTest {

	/**
	 * <pre>
	 * Feature: 令牌桶建立邊界檢核
	 *   Scenario: 傳入非法容量或補發間隔參數建立令牌桶
	 *     Given CreateTokenBucketCommand 的 capacity <= 0 或 tokenCount > capacity
	 *     When 呼叫 TokenBucket.create()
	 *     Then 應拋出 IllegalArgumentException 拒絕非法狀態
	 * </pre>
	 */
	@Test
	void shouldRejectInvalidBucketParameters() {
		TokenBucket bucket = new TokenBucket();

		CreateTokenBucketCommand invalidCapacity = CreateTokenBucketCommand.builder()
				.bucketName("b1")
				.system("sys")
				.capacity(0)
				.tokenCount(0)
				.refillIntervalMinutes(1)
				.refillAmount(5)
				.build();
		assertThatThrownBy(() -> bucket.create(invalidCapacity))
				.isInstanceOf(IllegalArgumentException.class);

		CreateTokenBucketCommand overflowInitial = CreateTokenBucketCommand.builder()
				.bucketName("b1")
				.system("sys")
				.capacity(10)
				.tokenCount(11)
				.refillIntervalMinutes(1)
				.refillAmount(5)
				.build();
		assertThatThrownBy(() -> bucket.create(overflowInitial))
				.isInstanceOf(IllegalArgumentException.class);
	}

	/**
	 * <pre>
	 * Feature: 令牌桶扣減、補發與回補行為
	 *   Scenario: 補充與回補 Token 不應超過容量上限，且回補不更動上次定時補發時間
	 *     Given 容量為 10、初始 Token 為 2 的令牌桶
	 *     When 執行補發 20 個 Token、扣減 3 個 Token、再回補 5 個 Token
	 *     Then 補發後上限為 10，扣減後剩 7，回補後上限仍為 10 且 lastRefillTime 不變
	 * </pre>
	 */
	@Test
	void shouldCapTokensAtCapacityAndPreserveLastRefillTimeOnRestore() {
		TokenBucket bucket = new TokenBucket();
		bucket.create(CreateTokenBucketCommand.builder()
				.bucketName("test-bucket")
				.system("TestSystem")
				.capacity(10)
				.tokenCount(2)
				.refillIntervalMinutes(1)
				.refillAmount(5)
				.build());

		Instant refillAt = Instant.parse("2026-12-09T10:00:00Z");
		bucket.addTokens(20, refillAt);
		assertThat(bucket.getTokenCount()).isEqualTo(10);
		assertThat(bucket.getLastRefillTime()).isEqualTo(refillAt);

		assertThat(bucket.acquireTokens(3)).isEqualTo(3);
		assertThat(bucket.getTokenCount()).isEqualTo(7);

		bucket.restoreTokens(5);
		assertThat(bucket.getTokenCount()).isEqualTo(10);
		assertThat(bucket.getLastRefillTime()).isEqualTo(refillAt);
	}

	/**
	 * <pre>
	 * Feature: 排隊請求狀態生命週期與死信隔離
	 *   Scenario: 請求連續失敗達到 maxRetries 上限時轉為 DEAD
	 *     Given 一筆 maxRetries 為 2 的 PENDING 排隊請求
	 *     When 經過第一次失敗與第二次失敗
	 *     Then 第一次失敗應為 ERROR（retryCount=1），第二次失敗應轉為 DEAD（retryCount=2）
	 * </pre>
	 */
	@Test
	void shouldTransitionQueuedRequestToDeadAfterMaxRetries() {
		Instant t0 = Instant.parse("2026-12-09T10:00:00Z");
		QueuedRequest request = new QueuedRequest();
		request.create(CreateQueuedRequestCommand.builder()
				.bucketName("flow-control")
				.system("TestSystem")
				.type("test-op")
				.classType(String.class.getName())
				.content("\"payload\"")
				.maxRetries(2)
				.build(), t0);

		assertThat(request.getStatus()).isEqualTo(RequestStatus.PENDING);

		request.markProcessing(t0.plusSeconds(1));
		assertThat(request.getStatus()).isEqualTo(RequestStatus.PROCESSING);
		assertThat(request.getProcessingStartedAt()).isEqualTo(t0.plusSeconds(1));

		request.markError("first failure", t0.plusSeconds(2));
		assertThat(request.getStatus()).isEqualTo(RequestStatus.ERROR);
		assertThat(request.getRetryCount()).isEqualTo(1);
		assertThat(request.getProcessingStartedAt()).isNull();

		request.markProcessing(t0.plusSeconds(3));
		request.markError("second failure", t0.plusSeconds(4));
		assertThat(request.getStatus()).isEqualTo(RequestStatus.DEAD);
		assertThat(request.getRetryCount()).isEqualTo(2);
		assertThat(request.getProcessingStartedAt()).isEqualTo(t0.plusSeconds(3));
	}

	/**
	 * <pre>
	 * Feature: 排隊請求完成後保留開始處理時間
	 *   Scenario: 請求經 markProcessing 後成功 markDone
	 *     Given 一筆 PENDING 排隊請求
	 *     When 於 t0+1s 呼叫 markProcessing，並於 t0+2s 呼叫 markDone
	 *     Then 狀態應轉為 DONE、lastUpdatedDate 為 t0+2s，且 processingStartedAt 仍保留為 t0+1s
	 * </pre>
	 */
	@Test
	void shouldPreserveProcessingStartedAtWhenMarkedDone() {
		Instant t0 = Instant.parse("2026-12-09T10:00:00Z");
		QueuedRequest request = new QueuedRequest();
		request.create(CreateQueuedRequestCommand.builder()
				.bucketName("flow-control")
				.system("TestSystem")
				.type("test-op")
				.classType(String.class.getName())
				.content("\"payload\"")
				.build(), t0);

		request.markProcessing(t0.plusSeconds(1));
		request.markDone(t0.plusSeconds(2));

		assertThat(request.getStatus()).isEqualTo(RequestStatus.DONE);
		assertThat(request.getProcessingStartedAt()).isEqualTo(t0.plusSeconds(1));
		assertThat(request.getLastUpdatedDate()).isEqualTo(t0.plusSeconds(2));
		assertThat(request.getErrorMessage()).isNull();
	}
}

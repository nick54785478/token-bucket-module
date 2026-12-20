package com.example.demo.application.assembler;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.springframework.stereotype.Component;

import com.example.demo.application.shared.dto.queue.PagedQueuedRequestResult;
import com.example.demo.application.shared.dto.queue.QueuedRequestGottenResult;
import com.example.demo.application.shared.dto.bucket.TokenBucketGottenResult;
import com.example.demo.application.shared.dto.bucket.TokenBucketQueriedData;
import com.example.demo.application.shared.dto.bucket.TokenBucketQueriedData.QueueRequestQueriedData;
import com.example.demo.util.DateTransformUtil;

/**
 * 令牌桶監控查詢資料組裝器
 *
 * <p>
 * 僅操作應用層純 DTO（{@link TokenBucketGottenResult} 與 {@link PagedQueuedRequestResult}），
 * 不依賴任何基礎設施實體或 Spring Data 技術物件。
 * </p>
 */
@Component
public class TokenBucketAssembler {

	/**
	 * 組裝令牌桶監控查詢結果。
	 *
	 * @param bucket    令牌桶狀態載體（不可為 {@code null}）
	 * @param pagedData 排隊請求分頁結果載體
	 * @return 組裝後的 {@link TokenBucketQueriedData}
	 */
	public TokenBucketQueriedData assembleTokenBucketQueriedData(
			TokenBucketGottenResult bucket,
			PagedQueuedRequestResult pagedData) {
		List<QueueRequestQueriedData> queueItems = pagedData.content().stream()
				.map(this::toQueueRequestQueriedData)
				.toList();

		Instant lastRefillTime = bucket.lastRefillTime();
		Instant nextRefillTime = (lastRefillTime == null || bucket.refillIntervalMinutes() == null)
				? null
				: lastRefillTime.plus(Duration.ofMinutes(bucket.refillIntervalMinutes()));

		TokenBucketQueriedData result = new TokenBucketQueriedData();
		result.setBucketName(bucket.bucketName());
		result.setLastAddedTimePoint(
				DateTransformUtil.format(DateTransformUtil.DEFAULT_DATE_TIME_PATTERN, lastRefillTime));
		result.setAddingTimepoint(
				DateTransformUtil.format(DateTransformUtil.DEFAULT_DATE_TIME_PATTERN, nextRefillTime));
		result.setCapacity(bucket.capacity());
		result.setRefillIntervalMinutes(bucket.refillIntervalMinutes());
		result.setRefillTokenNum(bucket.refillAmount());
		result.setTokenNum(bucket.tokenCount());
		result.setRequestNum(pagedData.totalElements());
		result.setRequestQueueContent(queueItems);
		return result;
	}

	private QueueRequestQueriedData toQueueRequestQueriedData(QueuedRequestGottenResult item) {
		return new QueueRequestQueriedData(
				item.uuid(),
				item.bucketName(),
				item.system(),
				item.type(),
				item.classType(),
				item.content(),
				item.errorMessage(),
				item.status(),
				item.retryCount(),
				item.maxRetries(),
				item.createdDate(),
				item.lastUpdatedDate());
	}
}

package com.example.demo.application.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.assembler.TokenBucketAssembler;
import com.example.demo.application.port.out.RequestQueueManagerPort;
import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.application.shared.dto.queue.PagedQueuedRequestResult;
import com.example.demo.application.shared.dto.bucket.TokenBucketGottenResult;
import com.example.demo.application.shared.dto.bucket.TokenBucketQueriedData;
import com.example.demo.application.shared.exception.TokenBucketNotFoundException;

import lombok.RequiredArgsConstructor;

/**
 * 令牌桶查詢服務（CQRS QueryService）
 *
 * <p>
 * 僅透過應用層 Outbound Port（{@link TokenBucketManagerPort}、{@link RequestQueueManagerPort}）查詢資料，
 * 負責提供令牌桶狀態與排隊中請求的唯讀監控查詢。
 * </p>
 */
@Service
@RequiredArgsConstructor
public class TokenBucketQueryService {

	private static final int MONITOR_PAGE_SIZE = 10;

	private final TokenBucketAssembler tokenBucketAssembler;
	private final TokenBucketManagerPort tokenBucketManagerPort;
	private final RequestQueueManagerPort requestQueueManagerPort;

	/**
	 * 取得指定令牌桶的監控資料與前 10 筆待處理請求。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 令牌桶監控資料
	 * @throws IllegalArgumentException     當 {@code bucketName} 為空白時拋出
	 * @throws TokenBucketNotFoundException 當查無對應令牌桶時拋出
	 */
	@Transactional(readOnly = true)
	public TokenBucketQueriedData monitor(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			throw new IllegalArgumentException("bucket 名稱不可為空白");
		}

		TokenBucketGottenResult bucket = tokenBucketManagerPort.findByBucketName(bucketName.trim())
				.orElseThrow(() -> new TokenBucketNotFoundException(bucketName));

		PagedQueuedRequestResult pagedData = requestQueueManagerPort.findPendingPage(
				bucket.bucketName(), 0, MONITOR_PAGE_SIZE);

		return tokenBucketAssembler.assembleTokenBucketQueriedData(bucket, pagedData);
	}
}

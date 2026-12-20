package com.example.demo.infrastructure.adapter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.shared.command.CreateQueuedRequestCommand;
import com.example.demo.application.shared.vo.FlowControlRuntimeSettings;
import com.example.demo.application.shared.dto.queue.PagedQueuedRequestResult;
import com.example.demo.application.shared.dto.queue.QueuedRequestGottenResult;
import com.example.demo.application.port.out.RequestQueueManagerPort;
import com.example.demo.infrastructure.persistence.bucket.entity.TokenBucket;
import com.example.demo.infrastructure.persistence.bucket.repository.TokenBucketRepository;
import com.example.demo.infrastructure.persistence.queue.entity.QueuedRequest;
import com.example.demo.infrastructure.persistence.queue.repository.RequestQueueRepository;
import com.example.demo.infrastructure.persistence.queue.vo.RequestStatus;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Request Queue 管理適配器
 *
 * <p>
 * 實作 {@link RequestQueueManagerPort}，將 JPA {@link QueuedRequest} 與 Spring Data {@link Page}
 * 封裝於基礎設施層內部，僅對應用層回傳純 DTO 載體，並依設定自動切換 MSSQL 原生行級鎖與標準 JPA 查詢。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RequestQueueManagerAdapter implements RequestQueueManagerPort {

	private static final List<RequestStatus> ELIGIBLE_STATUSES = List.of(RequestStatus.PENDING, RequestStatus.ERROR);
	private static final List<String> ELIGIBLE_STATUS_NAMES = List.of(
			RequestStatus.PENDING.name(), RequestStatus.ERROR.name());
	private static final int BATCH_INSERT_CHUNK_SIZE = 100;

	private final TokenBucketRepository tokenBucketRepository;
	private final RequestQueueRepository requestQueueRepository;
	private final FlowControlRuntimeSettings runtimeSettings;
	private final Clock clock;

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional(readOnly = true)
	public QueuedRequestGottenResult dequeueRequest(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			log.warn("[Queue] bucketName 為空，無法 dequeueRequest");
			return null;
		}

		return requestQueueRepository
				.findFirstByBucketNameAndStatusInOrderByCreatedDateAsc(bucketName, ELIGIBLE_STATUSES)
				.map(this::toResult)
				.orElse(null);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public List<QueuedRequestGottenResult> dequeueRequests(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			log.warn("[Queue] bucketName 為空，無法 dequeueRequests");
			return Collections.emptyList();
		}

		TokenBucket bucket = tokenBucketRepository.findByBucketName(bucketName).orElse(null);
		if (bucket == null || bucket.getTokenCount() == null || bucket.getTokenCount() <= 0) {
			return Collections.emptyList();
		}

		return dequeueRequests(bucketName, bucket.getTokenCount());
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public List<QueuedRequestGottenResult> dequeueRequests(String bucketName, int maxCount) {
		if (bucketName == null || bucketName.isBlank() || maxCount <= 0) {
			return Collections.emptyList();
		}

		List<QueuedRequest> entities = runtimeSettings.useMssqlDialect()
				? requestQueueRepository.fetchNextBatchForProcess(bucketName, ELIGIBLE_STATUS_NAMES, maxCount)
				: requestQueueRepository.fetchNextBatchForProcessStandard(
						bucketName, ELIGIBLE_STATUSES, PageRequest.of(0, maxCount));

		return entities.stream().map(this::toResult).toList();
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public void enqueueRequest(CreateQueuedRequestCommand command) {
		if (command == null) {
			log.warn("[Queue] 拒絕加入 null command");
			return;
		}
		QueuedRequest entity = new QueuedRequest();
		entity.create(command, Instant.now(clock));
		requestQueueRepository.save(entity);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public void enqueueRequests(List<CreateQueuedRequestCommand> commands) {
		enqueueRequestsBatch(commands);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public int enqueueRequestsBatch(List<CreateQueuedRequestCommand> commands) {
		if (commands == null || commands.isEmpty()) {
			log.debug("[Queue] commands 為空，略過批次入隊");
			return 0;
		}

		Instant baseNow = Instant.now(clock);
		int totalSaved = 0;
		List<QueuedRequest> chunk = new ArrayList<>(Math.min(commands.size(), BATCH_INSERT_CHUNK_SIZE));

		for (int i = 0; i < commands.size(); i++) {
			CreateQueuedRequestCommand cmd = commands.get(i);
			if (cmd == null) {
				continue;
			}
			QueuedRequest entity = new QueuedRequest();
			// 以微秒遞增時間戳（相容 MSSQL DATETIME2(6)），確保批次入隊內嚴格維持原始 FIFO 順序
			entity.create(cmd, baseNow.plusNanos((long) i * 1_000L));
			chunk.add(entity);

			if (chunk.size() >= BATCH_INSERT_CHUNK_SIZE) {
				requestQueueRepository.saveAll(chunk);
				requestQueueRepository.flush();
				totalSaved += chunk.size();
				chunk.clear();
			}
		}

		if (!chunk.isEmpty()) {
			requestQueueRepository.saveAll(chunk);
			requestQueueRepository.flush();
			totalSaved += chunk.size();
		}

		log.debug("[Queue] 批次入隊完成，寫入 {} 筆 PENDING 請求", totalSaved);
		return totalSaved;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public List<QueuedRequestGottenResult> markProcessing(List<String> requestIds) {
		if (requestIds == null || requestIds.isEmpty()) {
			return Collections.emptyList();
		}
		Instant now = Instant.now(clock);
		List<QueuedRequest> entities = requestQueueRepository.findAllById(requestIds);
		entities.forEach(entity -> entity.markProcessing(now));
		Map<String, QueuedRequestGottenResult> savedById = requestQueueRepository.saveAll(entities).stream()
				.map(this::toResult)
				.collect(Collectors.toMap(QueuedRequestGottenResult::uuid, Function.identity()));

		// 嚴格維持傳入 requestIds 的 FIFO 順序，避免 findAllById（IN 查詢）打亂原排序
		return requestIds.stream()
				.map(savedById::get)
				.filter(Objects::nonNull)
				.toList();
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public void markDone(String requestId) {
		if (requestId == null || requestId.isBlank()) {
			return;
		}
		requestQueueRepository.findById(requestId).ifPresent(entity -> {
			entity.markDone(Instant.now(clock));
			requestQueueRepository.save(entity);
		});
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public void markError(String requestId, String errorMessage) {
		if (requestId == null || requestId.isBlank()) {
			return;
		}
		requestQueueRepository.findById(requestId).ifPresent(entity -> {
			entity.markError(errorMessage, Instant.now(clock));
			requestQueueRepository.save(entity);
			log.warn("[Queue][MARK-FAILED] 排隊請求標記失敗 uuid={}, bucketName={}, status={}, retryCount={}/{}, error={}",
					entity.getUuid(), entity.getBucketName(), entity.getStatus(),
					entity.getRetryCount(), entity.getMaxRetries(), errorMessage);
		});
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional(readOnly = true)
	public PagedQueuedRequestResult findPendingPage(String bucketName, int page, int size) {
		PageRequest pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.ASC, "createdDate"));
		Page<QueuedRequest> paged = requestQueueRepository.findByBucketNameAndStatus(
				bucketName, RequestStatus.PENDING, pageable);
		List<QueuedRequestGottenResult> content = paged.getContent().stream()
				.map(this::toResult)
				.toList();
		return new PagedQueuedRequestResult(paged.getTotalElements(), content);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public int recoverTimedOutProcessingRequests(String bucketName, Duration timeout) {
		if (bucketName == null || bucketName.isBlank() || timeout == null || timeout.isNegative() || timeout.isZero()) {
			return 0;
		}
		Instant now = Instant.now(clock);
		Instant threshold = now.minus(timeout);
		int recovered = requestQueueRepository.recoverTimedOutProcessingRequests(bucketName, threshold, now);
		if (recovered > 0) {
			log.warn("[Queue] 回收 {} 筆超時卡死的 PROCESSING 請求回 PENDING，bucketName={}", recovered, bucketName);
		}
		return recovered;
	}

	private QueuedRequestGottenResult toResult(QueuedRequest entity) {
		return new QueuedRequestGottenResult(
				entity.getUuid(),
				entity.getBucketName(),
				entity.getSystem(),
				entity.getType(),
				entity.getClassType(),
				entity.getContent(),
				entity.getErrorMessage(),
				entity.getStatus() == null ? null : entity.getStatus().name(),
				entity.getRetryCount(),
				entity.getMaxRetries(),
				entity.getProcessingStartedAt(),
				entity.getCreatedDate(),
				entity.getLastUpdatedDate());
	}
}

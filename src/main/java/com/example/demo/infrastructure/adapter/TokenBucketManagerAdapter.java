package com.example.demo.infrastructure.adapter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.shared.command.CreateTokenBucketCommand;
import com.example.demo.application.shared.command.UpdateTokenBucketConfigCommand;
import com.example.demo.application.shared.vo.FlowControlRuntimeSettings;
import com.example.demo.application.shared.dto.bucket.TokenBucketGottenResult;
import com.example.demo.application.shared.exception.TokenBucketAlreadyExistsException;
import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.infrastructure.persistence.bucket.entity.TokenBucket;
import com.example.demo.infrastructure.persistence.bucket.repository.TokenBucketRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Token Bucket 管理適配器
 *
 * <p>
 * 實作 {@link TokenBucketManagerPort}，負責於基礎設施層轉換 JPA {@link TokenBucket} 實體與
 * 純應用層載體 {@link TokenBucketGottenResult}，並以資料庫原子條件更新確保多節點併發一致性。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TokenBucketManagerAdapter implements TokenBucketManagerPort {

	private static final int MAX_DEDUCT_RETRIES = 5;

	private final TokenBucketRepository tokenBucketRepository;
	private final FlowControlRuntimeSettings runtimeSettings;
	private final Clock clock;

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public void generateTokenBucket(String bucketName, String system, Integer tokenCount, Integer capacity,
			Integer refillIntervalMinutes, Integer refillAmount) {
		if (tokenBucketRepository.findByBucketName(bucketName).isPresent()) {
			return;
		}

		CreateTokenBucketCommand command = CreateTokenBucketCommand.builder()
				.bucketName(bucketName)
				.system(system)
				.tokenCount(tokenCount)
				.capacity(capacity)
				.refillAmount(refillAmount)
				.refillIntervalMinutes(refillIntervalMinutes)
				.build();

		TokenBucket entity = new TokenBucket();
		entity.create(command);

		try {
			tokenBucketRepository.saveAndFlush(entity);
			log.info("[TokenBucket] 已建立令牌桶 bucketName={}, capacity={}, refillIntervalMinutes={}, refillAmount={}",
					bucketName, capacity, refillIntervalMinutes, refillAmount);
		} catch (DataIntegrityViolationException ex) {
			log.info("[TokenBucket] 令牌桶 {} 已由其他節點建立，略過重複初始化", bucketName);
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public TokenBucketGottenResult createBucket(CreateTokenBucketCommand command) {
		if (command == null || command.getBucketName() == null || command.getBucketName().isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		String trimmedName = command.getBucketName().trim();
		if (tokenBucketRepository.findByBucketName(trimmedName).isPresent()) {
			throw new TokenBucketAlreadyExistsException(trimmedName);
		}

		TokenBucket entity = new TokenBucket();
		entity.create(command);

		try {
			TokenBucket saved = tokenBucketRepository.saveAndFlush(entity);
			log.info("[TokenBucket] 已透過管理介面註冊令牌桶 bucketName={}, system={}, tokenCount={}, capacity={}, "
					+ "refillIntervalMinutes={}, refillAmount={}",
					saved.getBucketName(), saved.getSystem(), saved.getTokenCount(),
					saved.getCapacity(), saved.getRefillIntervalMinutes(), saved.getRefillAmount());
			return toResult(saved);
		} catch (DataIntegrityViolationException ex) {
			throw new TokenBucketAlreadyExistsException(trimmedName);
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public boolean deleteBucket(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			return false;
		}
		String trimmedName = bucketName.trim();
		Optional<TokenBucket> existing = tokenBucketRepository.findByBucketName(trimmedName);
		if (existing.isEmpty()) {
			return false;
		}
		tokenBucketRepository.delete(existing.get());
		tokenBucketRepository.flush();
		log.info("[TokenBucket] 已從資料庫移除令牌桶 bucketName={}", trimmedName);
		return true;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional(readOnly = true)
	public Optional<TokenBucketGottenResult> findByBucketName(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			return Optional.empty();
		}
		return tokenBucketRepository.findByBucketName(bucketName).map(this::toResult);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public boolean acquireToken(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			return false;
		}
		return tokenBucketRepository.decrementTokensAtomically(bucketName, 1) > 0;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public int acquireTokens(String bucketName, int acquiredCount) {
		if (bucketName == null || bucketName.isBlank() || acquiredCount <= 0) {
			return 0;
		}

		for (int attempt = 0; attempt < MAX_DEDUCT_RETRIES; attempt++) {
			TokenBucket bucket = tokenBucketRepository.findByBucketName(bucketName).orElse(null);
			if (bucket == null || bucket.getTokenCount() == null || bucket.getTokenCount() <= 0) {
				return 0;
			}

			int toDeduct = Math.min(acquiredCount, bucket.getTokenCount());
			int updated = tokenBucketRepository.decrementTokensAtomically(bucketName, toDeduct);
			if (updated > 0) {
				return toDeduct;
			}
			log.debug("[TokenBucket] 批次扣減發生併發競爭，準備重試 bucketName={}, attempt={}", bucketName, attempt + 1);
		}

		log.warn("[TokenBucket] 批次扣減重試達上限仍發生併發衝突 bucketName={}, requested={}", bucketName, acquiredCount);
		return 0;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public void fillTokens(String bucketName, Integer fillAmount) {
		if (bucketName == null || bucketName.isBlank() || fillAmount == null || fillAmount <= 0) {
			return;
		}
		tokenBucketRepository.refillTokensAtomically(bucketName, fillAmount, Instant.now(clock));
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public void restoreTokens(String bucketName, int restoreAmount) {
		if (bucketName == null || bucketName.isBlank() || restoreAmount <= 0) {
			return;
		}
		tokenBucketRepository.restoreTokensAtomically(bucketName, restoreAmount);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public void clearTokens(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			return;
		}
		int updated = tokenBucketRepository.clearTokensAtomically(bucketName);
		if (updated > 0) {
			log.info("[TokenBucket] 已清空令牌桶所有 Token bucketName={}", bucketName);
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public Optional<TokenBucketGottenResult> updateBucketConfig(UpdateTokenBucketConfigCommand command) {
		if (command == null || command.getBucketName() == null || command.getBucketName().isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		if (command.getCapacity() == null || command.getCapacity() <= 0) {
			throw new IllegalArgumentException("capacity 必須大於 0");
		}
		if (command.getRefillIntervalMinutes() == null || command.getRefillIntervalMinutes() <= 0) {
			throw new IllegalArgumentException("refillIntervalMinutes 必須大於 0");
		}
		if (command.getRefillAmount() == null || command.getRefillAmount() < 0) {
			throw new IllegalArgumentException("refillAmount 不可小於 0");
		}

		String trimmedName = command.getBucketName().trim();
		Optional<TokenBucketGottenResult> beforeOpt = tokenBucketRepository.findByBucketName(trimmedName)
				.map(this::toResult);
		if (beforeOpt.isEmpty()) {
			return Optional.empty();
		}

		TokenBucketGottenResult before = beforeOpt.get();
		Instant now = Instant.now(clock);
		int updated = tokenBucketRepository.updateConfigAtomically(
				trimmedName,
				command.getCapacity(),
				command.getRefillIntervalMinutes(),
				command.getRefillAmount(),
				command.isClampCurrentTokens(),
				command.isResetRefillWindow(),
				now);
		if (updated <= 0) {
			return Optional.empty();
		}

		Optional<TokenBucketGottenResult> afterOpt = tokenBucketRepository.findByBucketName(trimmedName)
				.map(this::toResult);
		afterOpt.ifPresent(after -> log.info(
				"[TokenBucket] 動態更新令牌桶參數完成 bucketName={}, capacity: {} -> {}, "
						+ "refillIntervalMinutes: {} -> {}, refillAmount: {} -> {}, "
						+ "tokenCount: {} -> {}, clampCurrentTokens={}, resetRefillWindow={}",
				trimmedName,
				before.capacity(), after.capacity(),
				before.refillIntervalMinutes(), after.refillIntervalMinutes(),
				before.refillAmount(), after.refillAmount(),
				before.tokenCount(), after.tokenCount(),
				command.isClampCurrentTokens(),
				command.isResetRefillWindow()));
		return afterOpt;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public void fillTokensByInterval(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			return;
		}

		TokenBucket bucket = tokenBucketRepository.findByBucketName(bucketName).orElse(null);
		if (bucket == null || bucket.getRefillAmount() == null || bucket.getRefillAmount() <= 0) {
			return;
		}
		if (bucket.getRefillIntervalMinutes() == null || bucket.getRefillIntervalMinutes() <= 0) {
			log.warn("[TokenBucket] refillIntervalMinutes 設定異常，略過補發 bucketName={}", bucketName);
			return;
		}

		Instant now = Instant.now(clock);
		Instant lastRefillTime = bucket.getLastRefillTime();

		if (lastRefillTime == null) {
			int updated = tokenBucketRepository.refillFirstTimeCas(bucketName, bucket.getRefillAmount(), now);
			if (updated > 0) {
				log.debug("[TokenBucket] 初次 CAS 補發 Token 完成 bucketName={}, added={}",
						bucketName, bucket.getRefillAmount());
			} else {
				log.debug("[TokenBucket] 初次補發已被其他節點搶先完成，略過重複補發 bucketName={}", bucketName);
			}
			return;
		}

		long intervalSeconds = bucket.getRefillIntervalMinutes() * 60L;
		long toleranceSeconds = Math.max(0L, runtimeSettings.refillToleranceSeconds());
		long elapsedSeconds = Duration.between(lastRefillTime, now).getSeconds();

		if (elapsedSeconds + toleranceSeconds < intervalSeconds) {
			log.debug("[TokenBucket] 尚未達補發間隔 bucketName={}, elapsedSeconds={}, intervalSeconds={}",
					bucketName, elapsedSeconds, intervalSeconds);
			return;
		}

		long elapsedIntervals = Math.max(1L, (elapsedSeconds + toleranceSeconds) / intervalSeconds);
		long rawToAdd = elapsedIntervals * bucket.getRefillAmount();
		int tokensToAdd = (int) Math.min(bucket.getCapacity(), rawToAdd);

		int updated = tokenBucketRepository.refillByIntervalCas(bucketName, tokensToAdd, now, lastRefillTime);
		if (updated > 0) {
			log.debug("[TokenBucket] 定時 CAS 補發完成 bucketName={}, intervals={}, added={}",
					bucketName, elapsedIntervals, tokensToAdd);
		} else {
			log.debug("[TokenBucket] 定時補發 CAS 比對未命中（已由其他節點更新），略過重複補發 bucketName={}", bucketName);
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional(readOnly = true)
	public int getAvailableTokenCount(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			return 0;
		}
		return tokenBucketRepository.findByBucketName(bucketName)
				.map(bucket -> bucket.getTokenCount() == null ? 0 : Math.max(0, bucket.getTokenCount()))
				.orElse(0);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional(readOnly = true)
	public List<String> findAllBucketNames() {
		return tokenBucketRepository.findAllBucketNames();
	}

	private TokenBucketGottenResult toResult(TokenBucket entity) {
		return new TokenBucketGottenResult(
				entity.getUuid(),
				entity.getBucketName(),
				entity.getSystem(),
				entity.getTokenCount(),
				entity.getCapacity(),
				entity.getRefillIntervalMinutes(),
				entity.getRefillAmount(),
				entity.getLastRefillTime());
	}
}

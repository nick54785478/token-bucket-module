package com.example.demo.infrastructure.adapter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.demo.application.shared.dto.FlowControlRuntimeSettings;
import com.example.demo.application.port.out.DistributeLockManagerPort;
import com.example.demo.infrastructure.persistence.distribute.repository.DistributedLockRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * 分散式鎖管理適配器
 *
 * <p>
 * 採兩階段獨立 {@code REQUIRES_NEW} 交易設計，優先搶佔過期鎖再嘗試插入新鎖，
 * 避免唯一鍵衝突造成外層交易回滾與過期鎖死鎖問題。
 * </p>
 */
@Slf4j
@Component
public class DistributeLockManagerAdapter implements DistributeLockManagerPort {

	private final DistributedLockRepository distributedLockRepository;
	private final FlowControlRuntimeSettings runtimeSettings;
	private final Clock clock;
	private final TransactionTemplate requiresNewTxTemplate;

	public DistributeLockManagerAdapter(
			DistributedLockRepository distributedLockRepository,
			FlowControlRuntimeSettings runtimeSettings,
			Clock clock,
			PlatformTransactionManager transactionManager) {
		this.distributedLockRepository = distributedLockRepository;
		this.runtimeSettings = runtimeSettings;
		this.clock = clock;
		this.requiresNewTxTemplate = new TransactionTemplate(transactionManager);
		this.requiresNewTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public boolean acquireLock(String task, String ownerId, Duration ttl) {
		if (task == null || task.isBlank() || ownerId == null || ownerId.isBlank()
				|| ttl == null || ttl.isNegative() || ttl.isZero()) {
			return false;
		}

		Instant now = Instant.now(clock);
		Instant expiresAt = now.plus(ttl);
		String lockKey = this.getLockKey(task);

		Integer updated = requiresNewTxTemplate.execute(
				status -> distributedLockRepository.updateIfExpiredOrOwned(lockKey, ownerId, expiresAt, now));
		if (updated != null && updated > 0) {
			log.debug("[DistributedLock] 成功搶佔／續約鎖 lockKey={}, ownerId={}", lockKey, ownerId);
			return true;
		}

		try {
			Integer inserted = requiresNewTxTemplate.execute(
					status -> distributedLockRepository.insert(lockKey, ownerId, expiresAt, now));
			boolean acquired = inserted != null && inserted > 0;
			if (acquired) {
				log.debug("[DistributedLock] 成功建立新鎖 lockKey={}, ownerId={}", lockKey, ownerId);
			}
			return acquired;
		} catch (DataIntegrityViolationException ex) {
			log.debug("[DistributedLock] 搶鎖失敗，lockKey={} 正由其他活躍節點持有", lockKey);
			return false;
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public void releaseLock(String task, String ownerId) {
		if (task == null || task.isBlank() || ownerId == null || ownerId.isBlank()) {
			return;
		}
		String lockKey = this.getLockKey(task);
		requiresNewTxTemplate.executeWithoutResult(
				status -> distributedLockRepository.deleteByLockKeyAndOwnerId(lockKey, ownerId));
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public int clearAllExpiredLocks() {
		long retentionHours = Math.max(0L, runtimeSettings.expiredLockRetentionHours());
		Instant threshold = Instant.now(clock).minus(Duration.ofHours(retentionHours));
		Integer deleted = requiresNewTxTemplate.execute(
				status -> distributedLockRepository.deleteExpiredLocks(threshold));
		int deletedCount = deleted == null ? 0 : deleted;
		if (deletedCount > 0) {
			log.info("[DistributedLockCleaner] 已清除 {} 筆過期超過 {} 小時的鎖紀錄", deletedCount, retentionHours);
		}
		return deletedCount;
	}

}

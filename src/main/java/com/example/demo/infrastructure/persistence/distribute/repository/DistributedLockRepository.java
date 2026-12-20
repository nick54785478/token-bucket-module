package com.example.demo.infrastructure.persistence.distribute.repository;

import java.time.Instant;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.example.demo.infrastructure.persistence.distribute.entity.DistributedLock;

import jakarta.persistence.LockModeType;

/**
 * 分散式鎖資料存取介面
 *
 * <p>
 * 統一以 UTC {@link Instant} 作為時間基準，避免跨節點時區與 DB 時鐘混用造成過期判斷錯誤。
 * </p>
 */
@Repository
public interface DistributedLockRepository extends JpaRepository<DistributedLock, String> {

	/**
	 * 以悲觀鎖查詢指定鍵值與持有者的鎖紀錄。
	 *
	 * @param lockKey 鎖鍵值
	 * @param ownerId 持有者識別碼
	 * @return 鎖紀錄（若無則為 {@code null}）
	 */
	@Lock(value = LockModeType.PESSIMISTIC_WRITE)
	DistributedLock findByLockKeyAndOwnerId(String lockKey, String ownerId);

	/**
	 * 寫入新的分散式鎖紀錄（使用統一傳入之 UTC 建立時間，同時相容 MSSQL 與 H2）。
	 *
	 * @param lockKey   鎖鍵值
	 * @param ownerId   持有者識別碼
	 * @param expiresAt 過期時間（UTC）
	 * @param createdAt 建立時間（UTC）
	 * @return 新增筆數
	 */
	@Modifying
	@Query(value = """
			INSERT INTO distributed_lock (lock_key, owner_id, expires_at, created_at)
			VALUES (:lockKey, :ownerId, :expiresAt, :createdAt)
			""", nativeQuery = true)
	int insert(
			@Param("lockKey") String lockKey,
			@Param("ownerId") String ownerId,
			@Param("expiresAt") Instant expiresAt,
			@Param("createdAt") Instant createdAt);

	/**
	 * 釋放屬於指定持有者的分散式鎖。
	 *
	 * @param lockKey 鎖鍵值
	 * @param ownerId 持有者識別碼
	 * @return 刪除筆數
	 */
	@Modifying
	@Query("DELETE FROM DistributedLock l WHERE l.lockKey = :lockKey AND l.ownerId = :ownerId")
	int deleteByLockKeyAndOwnerId(@Param("lockKey") String lockKey, @Param("ownerId") String ownerId);

	/**
	 * 搶佔已過期的分散式鎖（或同持有者續約）。
	 *
	 * @param lockKey   鎖鍵值
	 * @param ownerId   新持有者識別碼
	 * @param expiresAt 新的過期時間（UTC）
	 * @param now       當前比較基準時間（UTC）
	 * @return 更新筆數（大於 0 代表搶佔成功）
	 */
	@Modifying
	@Query("""
			UPDATE DistributedLock l
			SET l.ownerId = :ownerId, l.expiresAt = :expiresAt
			WHERE l.lockKey = :lockKey
			  AND (l.expiresAt <= :now OR l.ownerId = :ownerId)
			""")
	int updateIfExpiredOrOwned(
			@Param("lockKey") String lockKey,
			@Param("ownerId") String ownerId,
			@Param("expiresAt") Instant expiresAt,
			@Param("now") Instant now);

	/**
	 * 清除所有過期時間早於門檻值的鎖紀錄。
	 *
	 * @param threshold 過期門檻時間（UTC）
	 * @return 刪除筆數
	 */
	@Modifying
	@Query("DELETE FROM DistributedLock l WHERE l.expiresAt < :threshold")
	int deleteExpiredLocks(@Param("threshold") Instant threshold);

}

package com.example.demo.infrastructure.persistence.bucket.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.example.demo.infrastructure.persistence.bucket.entity.TokenBucket;

/**
 * 令牌桶資料存取介面
 *
 * <p>
 * 提供查詢與資料庫層級的原子條件更新方法，避免多節點併發扣減或補發時發生遺失更新。
 * </p>
 */
@Repository
public interface TokenBucketRepository extends JpaRepository<TokenBucket, String> {

	/**
	 * 依令牌桶名稱查詢。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 令牌桶（若不存在則為空）
	 */
	Optional<TokenBucket> findByBucketName(String bucketName);

	/**
	 * 查詢所有已註冊的令牌桶名稱。
	 *
	 * @return 令牌桶名稱清單
	 */
	@Query("SELECT b.bucketName FROM TokenBucket b ORDER BY b.bucketName ASC")
	List<String> findAllBucketNames();

	/**
	 * 以資料庫原子條件扣減指定數量的 Token。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param amount     欲扣減的數量
	 * @return 受影響的筆數（1 代表成功扣減，0 代表不存在或 Token 不足）
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			UPDATE TokenBucket b
			SET b.tokenCount = b.tokenCount - :amount,
			    b.version = COALESCE(b.version, 0) + 1
			WHERE b.bucketName = :bucketName
			  AND b.tokenCount >= :amount
			""")
	int decrementTokensAtomically(@Param("bucketName") String bucketName, @Param("amount") int amount);

	/**
	 * 以資料庫原子方式回補 Token（不超過容量上限，不更動 lastRefillTime）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param amount     回補數量
	 * @return 受影響的筆數
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			UPDATE TokenBucket b
			SET b.tokenCount = CASE
			        WHEN b.tokenCount + :amount > b.capacity THEN b.capacity
			        ELSE b.tokenCount + :amount
			    END,
			    b.version = COALESCE(b.version, 0) + 1
			WHERE b.bucketName = :bucketName
			""")
	int restoreTokensAtomically(@Param("bucketName") String bucketName, @Param("amount") int amount);

	/**
	 * 以資料庫原子方式補充 Token 並更新上次補發時間（不超過容量上限，供手動直接補發使用）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param amount     補充數量
	 * @param refillTime 本次補發時間（UTC）
	 * @return 受影響的筆數
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			UPDATE TokenBucket b
			SET b.tokenCount = CASE
			        WHEN b.tokenCount + :amount > b.capacity THEN b.capacity
			        ELSE b.tokenCount + :amount
			    END,
			    b.lastRefillTime = :refillTime,
			    b.version = COALESCE(b.version, 0) + 1
			WHERE b.bucketName = :bucketName
			""")
	int refillTokensAtomically(
			@Param("bucketName") String bucketName,
			@Param("amount") int amount,
			@Param("refillTime") Instant refillTime);

	/**
	 * CAS 原子初次補發 Token（僅在 {@code lastRefillTime IS NULL} 時生效，防止多節點併發重複初次補發）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param amount     補充數量
	 * @param refillTime 本次補發時間（UTC）
	 * @return 受影響的筆數（1 代表成功補發，0 代表已由其他節點完成初次補發）
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			UPDATE TokenBucket b
			SET b.tokenCount = CASE
			        WHEN b.tokenCount + :amount > b.capacity THEN b.capacity
			        ELSE b.tokenCount + :amount
			    END,
			    b.lastRefillTime = :refillTime,
			    b.version = COALESCE(b.version, 0) + 1
			WHERE b.bucketName = :bucketName
			  AND b.lastRefillTime IS NULL
			""")
	int refillFirstTimeCas(
			@Param("bucketName") String bucketName,
			@Param("amount") int amount,
			@Param("refillTime") Instant refillTime);

	/**
	 * CAS 原子定時補發 Token（僅在 {@code lastRefillTime = :expectedLastRefillTime} 時生效，杜絕跨節點重複補發）。
	 *
	 * @param bucketName             令牌桶名稱
	 * @param amount                 補充數量
	 * @param refillTime             本次補發時間（UTC）
	 * @param expectedLastRefillTime 預期資料庫中的上次補發時間（CAS 比對基準）
	 * @return 受影響的筆數（1 代表成功補發，0 代表已由其他節點搶先補發）
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			UPDATE TokenBucket b
			SET b.tokenCount = CASE
			        WHEN b.tokenCount + :amount > b.capacity THEN b.capacity
			        ELSE b.tokenCount + :amount
			    END,
			    b.lastRefillTime = :refillTime,
			    b.version = COALESCE(b.version, 0) + 1
			WHERE b.bucketName = :bucketName
			  AND b.lastRefillTime = :expectedLastRefillTime
			""")
	int refillByIntervalCas(
			@Param("bucketName") String bucketName,
			@Param("amount") int amount,
			@Param("refillTime") Instant refillTime,
			@Param("expectedLastRefillTime") Instant expectedLastRefillTime);

	/**
	 * 以資料庫原子方式動態更新令牌桶核心參數，避免覆蓋同時間併發扣減中的 {@code tokenCount}。
	 *
	 * @param bucketName            令牌桶名稱
	 * @param capacity              新的最大容量上限
	 * @param refillIntervalMinutes 新的定時補發間隔（分鐘）
	 * @param refillAmount          新的每次補發數量
	 * @param clampCurrentTokens    是否將超過新上限的現有 Token 立即裁切至 {@code capacity}
	 * @param resetRefillWindow     是否將 {@code lastRefillTime} 重設為 {@code now}
	 * @param now                   目前 UTC 時間
	 * @return 受影響的筆數（1 代表更新成功，0 代表查無該令牌桶）
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			UPDATE TokenBucket b
			SET b.capacity = :capacity,
			    b.refillIntervalMinutes = :refillIntervalMinutes,
			    b.refillAmount = :refillAmount,
			    b.tokenCount = CASE
			        WHEN :clampCurrentTokens = true AND b.tokenCount > :capacity THEN :capacity
			        ELSE b.tokenCount
			    END,
			    b.lastRefillTime = CASE
			        WHEN :resetRefillWindow = true THEN :now
			        ELSE b.lastRefillTime
			    END,
			    b.version = COALESCE(b.version, 0) + 1
			WHERE b.bucketName = :bucketName
			""")
	int updateConfigAtomically(
			@Param("bucketName") String bucketName,
			@Param("capacity") int capacity,
			@Param("refillIntervalMinutes") int refillIntervalMinutes,
			@Param("refillAmount") int refillAmount,
			@Param("clampCurrentTokens") boolean clampCurrentTokens,
			@Param("resetRefillWindow") boolean resetRefillWindow,
			@Param("now") Instant now);

	/**
	 * 以資料庫原子方式清空桶內所有 Token（緊急限流熔斷使用，不影響其他設定欄位）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 受影響的筆數（1 代表清空成功，0 代表查無該令牌桶）
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			UPDATE TokenBucket b
			SET b.tokenCount = 0,
			    b.version = COALESCE(b.version, 0) + 1
			WHERE b.bucketName = :bucketName
			""")
	int clearTokensAtomically(@Param("bucketName") String bucketName);

}

package com.example.demo.infrastructure.persistence.queue.repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.example.demo.infrastructure.persistence.queue.entity.QueuedRequest;
import com.example.demo.infrastructure.persistence.queue.vo.RequestStatus;

import jakarta.persistence.LockModeType;

/**
 * 請求佇列資料存取介面
 *
 * <p>
 * 同時保留 MSSQL 專屬高效行級鎖語法（{@code UPDLOCK, READPAST, ROWLOCK}）供正式環境使用，
 * 並提供標準 JPA 悲觀鎖查詢供 H2 等其他資料庫環境測試相容。
 * </p>
 */
@Repository
public interface RequestQueueRepository extends JpaRepository<QueuedRequest, String> {

	/**
	 * 依建立時間由早到晚取出單筆待處理請求。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param statusList 允許的狀態清單
	 * @return 最早的一筆待處理請求
	 */
	Optional<QueuedRequest> findFirstByBucketNameAndStatusInOrderByCreatedDateAsc(
			String bucketName,
			List<RequestStatus> statusList);

	/**
	 * MSSQL 正式環境批次撈取待處理請求（跳過已被他交易鎖定的列，並過濾超過重試上限的資料）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param statusList 狀態名稱清單（PENDING / ERROR）
	 * @param amount     最大筆數
	 * @return 待處理請求清單
	 */
	@Query(value = """
			SELECT TOP (:amount) *
			FROM queued_request WITH (UPDLOCK, READPAST, ROWLOCK)
			WHERE bucket_name = :bucketName
			  AND status IN (:statusList)
			  AND retry_count < max_retries
			ORDER BY created_date ASC
			""", nativeQuery = true)
	List<QueuedRequest> fetchNextBatchForProcess(
			@Param("bucketName") String bucketName,
			@Param("statusList") List<String> statusList,
			@Param("amount") int amount);

	/**
	 * 標準 JPA 批次撈取待處理請求（相容 H2 / 非 MSSQL 資料庫測試使用）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param statusList 狀態列舉清單
	 * @param pageable   分頁與筆數上限
	 * @return 待處理請求清單
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("""
			SELECT q FROM QueuedRequest q
			WHERE q.bucketName = :bucketName
			  AND q.status IN :statusList
			  AND q.retryCount < q.maxRetries
			ORDER BY q.createdDate ASC
			""")
	List<QueuedRequest> fetchNextBatchForProcessStandard(
			@Param("bucketName") String bucketName,
			@Param("statusList") List<RequestStatus> statusList,
			Pageable pageable);

	/**
	 * 分頁查詢特定令牌桶與狀態的排隊請求。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param status     請求狀態
	 * @param pageable   分頁參數
	 * @return 分頁結果
	 */
	Page<QueuedRequest> findByBucketNameAndStatus(String bucketName, RequestStatus status, Pageable pageable);

	/**
	 * 回收超過指定超時門檻仍停留在 {@code PROCESSING} 狀態的請求（防止節點當機造成永久卡死）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param threshold  超時門檻時間（UTC）
	 * @param now        目前時間（UTC）
	 * @return 回收筆數
	 */
	@Modifying(clearAutomatically = true, flushAutomatically = true)
	@Query("""
			UPDATE QueuedRequest q
			SET q.status = com.example.demo.infrastructure.persistence.queue.vo.RequestStatus.PENDING,
			    q.processingStartedAt = NULL,
			    q.lastUpdatedDate = :now
			WHERE q.bucketName = :bucketName
			  AND q.status = com.example.demo.infrastructure.persistence.queue.vo.RequestStatus.PROCESSING
			  AND q.processingStartedAt < :threshold
			""")
	int recoverTimedOutProcessingRequests(
			@Param("bucketName") String bucketName,
			@Param("threshold") Instant threshold,
			@Param("now") Instant now);
}

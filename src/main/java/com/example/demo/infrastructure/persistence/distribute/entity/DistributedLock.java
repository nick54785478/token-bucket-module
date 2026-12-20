package com.example.demo.infrastructure.persistence.distribute.entity;

import java.time.Instant;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 分散式鎖持久化實體（Distributed Lock）
 *
 * <p>
 * 以 {@code lock_key} 作為主鍵確保單一任務同時僅能被單一節點持有，
 * 並透過 {@code expires_at} 索引加速過期鎖清理與搶佔檢查。
 * </p>
 */
@Getter
@Entity
@NoArgsConstructor
@Table(
		name = "distributed_lock",
		indexes = {
				@Index(name = "idx_distributed_lock_expires_at", columnList = "expires_at")
		}
)
public class DistributedLock {

	/** 分散式鎖唯一鍵值（主鍵，格式例如 {@code lock:<bucketName>}，確保同資源同時僅有一筆有效鎖） */
	@Id
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "lock_key", nullable = false, length = 100)
	private String lockKey;

	/** 鎖持有者唯一識別碼（通常為每次排程執行產生的 UUID，用於釋放鎖時防誤刪他節點所持有的鎖） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "owner_id", nullable = false, length = 100)
	private String ownerId;

	/** 鎖過期失效時間點（UTC；早於或等於當前時間時允許其他節點原子搶佔） */
	@Column(name = "expires_at", nullable = false)
	private Instant expiresAt;

	/** 鎖紀錄建立時間（UTC，建立後不可變更） */
	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	/**
	 * 建立分散式鎖實例。
	 *
	 * @param lockKey   鎖鍵值
	 * @param ownerId   持有者唯一識別碼
	 * @param expiresAt 過期時間（UTC）
	 * @param createdAt 建立時間（UTC）
	 */
	public DistributedLock(String lockKey, String ownerId, Instant expiresAt, Instant createdAt) {
		this.lockKey = lockKey;
		this.ownerId = ownerId;
		this.expiresAt = expiresAt;
		this.createdAt = createdAt;
	}

	/**
	 * 建立分散式鎖實例（以當前 UTC 時間作為建立時間）。
	 *
	 * @param lockKey   鎖鍵值
	 * @param ownerId   持有者唯一識別碼
	 * @param expiresAt 過期時間（UTC）
	 */
	public DistributedLock(String lockKey, String ownerId, Instant expiresAt) {
		this(lockKey, ownerId, expiresAt, Instant.now());
	}

}

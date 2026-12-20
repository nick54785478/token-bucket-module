package com.example.demo.infrastructure.persistence.bucket.entity;

import java.time.Instant;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.example.demo.application.shared.command.CreateTokenBucketCommand;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 令牌桶持久化實體（Token Bucket）
 *
 * <p>
 * 儲存各目標系統或端點的限流配置、目前可用 Token 數、上次補發時間（UTC）與樂觀鎖版本號。
 * {@code bucket_name} 設有唯一約束，避免分散式多節點啟動時建立重複桶。
 * </p>
 */
@Entity
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Table(
		name = "token_bucket",
		uniqueConstraints = {
				@UniqueConstraint(name = "uk_token_bucket_name", columnNames = { "bucket_name" })
		}
)
public class TokenBucket {

	/** 主鍵識別碼（UUID，由 JPA 自動產生） */
	@Id
	@Column(name = "UUID")
	@GeneratedValue(strategy = GenerationType.UUID)
	private String uuid;

	/** 令牌桶唯一名稱（具唯一約束 {@code uk_token_bucket_name}，對應 {@code @FlowControl(bucket = ...)}） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "bucket_name", nullable = false, length = 100)
	private String bucketName;

	/** 所屬目標系統名稱（識別此令牌桶保護的本地或下游外部系統） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "system", nullable = false, length = 100)
	private String system;

	/** 桶內目前剩餘可用 Token 數量（介於 {@code 0} 與 {@link #capacity} 之間） */
	@Column(name = "token_count", nullable = false)
	private Integer tokenCount;

	/** 令牌桶最大容量上限（補發或回補 Token 皆不可超過此上限，須大於 0） */
	@Column(name = "capacity", nullable = false)
	private Integer capacity;

	/** 定時補充 Token 的時間間隔（單位：分鐘，須大於 0） */
	@Column(name = "refill_interval_minutes", nullable = false)
	private Integer refillIntervalMinutes;

	/** 每到達一個補發間隔所補充的 Token 數量（不可小於 0） */
	@Column(name = "refill_amount", nullable = false)
	private Integer refillAmount;

	/** 上次定時或手動補充 Token 的時間點（UTC；新桶尚未補發前為 {@code null}） */
	@Column(name = "last_refill_time")
	private Instant lastRefillTime;

	/** JPA 樂觀鎖版本號（配合資料庫原子條件更新維護併發異動版本一致性） */
	@Version
	private Long version;

	/**
	 * 建立並初始化令牌桶配置，同時檢核所有合法邊界條件。
	 *
	 * @param command 建立令牌桶命令
	 * @throws IllegalArgumentException 當命令或參數違反合法邊界條件時拋出
	 */
	public void create(CreateTokenBucketCommand command) {
		if (command == null) {
			throw new IllegalArgumentException("CreateTokenBucketCommand 不可為 null");
		}
		if (command.getBucketName() == null || command.getBucketName().isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		if (command.getSystem() == null || command.getSystem().isBlank()) {
			throw new IllegalArgumentException("system 不可為空白");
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
		int initialTokens = command.getTokenCount() == null ? 0 : command.getTokenCount();
		if (initialTokens < 0 || initialTokens > command.getCapacity()) {
			throw new IllegalArgumentException("tokenCount 必須介於 0 與 capacity 之間");
		}

		this.bucketName = command.getBucketName().trim();
		this.system = command.getSystem().trim();
		this.capacity = command.getCapacity();
		this.refillIntervalMinutes = command.getRefillIntervalMinutes();
		this.refillAmount = command.getRefillAmount();
		this.tokenCount = initialTokens;
	}

	/**
	 * 嘗試消耗單一 Token（純記憶體狀態演練用）。
	 *
	 * <p>
	 * <strong>併發警示</strong>：正式高併發執行期請務必使用 {@code TokenBucketRepository.decrementTokensAtomically}
	 * 進行資料庫原子扣減，切勿讀取實體呼叫本方法後再 {@code save()}，以免引發併發遺失更新。
	 * </p>
	 *
	 * @return 成功扣除回傳 {@code true}，桶內無可用 Token 回傳 {@code false}
	 */
	public boolean acquireToken() {
		if (this.tokenCount == null || this.tokenCount <= 0) {
			return false;
		}
		this.tokenCount--;
		return true;
	}

	/**
	 * 嘗試批次消耗 Token。
	 *
	 * @param count 欲扣除的 Token 數量
	 * @return 實際扣除的數量（不超過桶內現有數量）
	 */
	public int acquireTokens(int count) {
		if (count <= 0 || this.tokenCount == null || this.tokenCount <= 0) {
			return 0;
		}

		int actualTaken = Math.min(count, this.tokenCount);
		this.tokenCount -= actualTaken;
		return actualTaken;
	}

	/**
	 * 補充 Token 並更新上次補發時間（不超過容量上限）。
	 *
	 * @param countToAdd 補充數量（須大於 0）
	 * @param refillTime 本次補發時間（UTC）
	 */
	public void addTokens(Integer countToAdd, Instant refillTime) {
		if (countToAdd == null || countToAdd <= 0) {
			return;
		}
		int current = this.tokenCount == null ? 0 : this.tokenCount;
		this.tokenCount = Math.min(this.capacity, current + countToAdd);
		this.lastRefillTime = refillTime == null ? Instant.now() : refillTime;
	}

	/**
	 * 補充 Token（以當前 UTC 時間作為補發時間）。
	 *
	 * @param countToAdd 補充數量
	 */
	public void addTokens(Integer countToAdd) {
		this.addTokens(countToAdd, Instant.now());
	}

	/**
	 * 回補 Token（例如目標方法執行失敗時退還），不變更上次定時補發時間且不超過容量上限。
	 *
	 * @param countToRestore 回補數量
	 */
	public void restoreTokens(int countToRestore) {
		if (countToRestore <= 0) {
			return;
		}
		int current = this.tokenCount == null ? 0 : this.tokenCount;
		this.tokenCount = Math.min(this.capacity, current + countToRestore);
	}

	/**
	 * 清空桶內所有 Token。
	 */
	public void clear() {
		this.tokenCount = 0;
	}

}

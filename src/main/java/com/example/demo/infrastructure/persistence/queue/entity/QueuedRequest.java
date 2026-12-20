package com.example.demo.infrastructure.persistence.queue.entity;

import java.time.Instant;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.example.demo.application.shared.command.CreateQueuedRequestCommand;
import com.example.demo.infrastructure.persistence.queue.vo.RequestStatus;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 請求佇列持久化實體（Queued Request）
 *
 * <p>
 * 儲存因 Token 不足而暫存的請求內容與狀態生命週期，
 * 支援 {@code PROCESSING} 狀態認領、超時回收與最大重試次數死信隔離（{@code DEAD}）。
 * </p>
 */
@Entity
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Table(
		name = "queued_request",
		indexes = {
				@Index(name = "idx_queued_request_poll", columnList = "bucket_name, status, created_date"),
				@Index(name = "idx_queued_request_processing", columnList = "status, processing_started_at")
		}
)
public class QueuedRequest {

	/** 預設最大重試次數 */
	public static final int DEFAULT_MAX_RETRIES = 3;

	/** 主鍵識別碼（UUID，由 JPA 自動產生） */
	@Id
	@Column(name = "UUID")
	@GeneratedValue(strategy = GenerationType.UUID)
	private String uuid;

	/** 所屬令牌桶名稱（對應 {@code token_bucket.bucket_name}，用於分桶撈取與監控查詢） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "bucket_name", nullable = false, length = 100)
	private String bucketName;

	/** 目標系統名稱（識別此請求對應的內部或外部系統） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "system", nullable = false, length = 100)
	private String system;

	/** 請求事件類型（例如方法名稱或自訂事件代碼，供子專案 Pull 消費時分類處理） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "type", nullable = false, length = 100)
	private String type;

	/** 原始請求參數物件的完整類別名稱（FQCN，供子專案依型別反序列化還原 {@link #content}） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "class_type", nullable = false, length = 255)
	private String classType;

	/** 序列化後的請求參數內容（JSON 格式，於 MSSQL 對應 {@code NVARCHAR(MAX)}） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "content", length = 100000)
	private String content;

	/** 最近一次處理失敗時的錯誤訊息（成功後會自動清空，於 MSSQL 對應 {@code NVARCHAR(MAX)}） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "error_message", length = 100000)
	private String errorMessage;

	/** 排隊請求處理狀態（{@code PENDING} / {@code PROCESSING} / {@code DONE} / {@code ERROR} / {@code DEAD}） */
	@Column(name = "status", nullable = false, length = 20)
	@Enumerated(EnumType.STRING)
	private RequestStatus status;

	/** 已累計的處理失敗重試次數（初始為 0，每次呼叫 {@link #markError(String, Instant)} 遞增） */
	@Column(name = "retry_count", nullable = false)
	private Integer retryCount = 0;

	/** 最大允許重試次數（當 {@link #retryCount} 達此上限時自動轉為 {@link RequestStatus#DEAD} 隔離） */
	@Column(name = "max_retries", nullable = false)
	private Integer maxRetries = DEFAULT_MAX_RETRIES;

	/** 進入 {@link RequestStatus#PROCESSING} 狀態的時間點（UTC，用於偵測並回收異常當機卡死的請求） */
	@Column(name = "processing_started_at")
	private Instant processingStartedAt;

	/** 請求入隊建立時間（UTC，作為 FIFO 先進先出排序依據，建立後不可變更） */
	@Column(name = "created_date", nullable = false, updatable = false)
	private Instant createdDate;

	/** 最後一次狀態或內容異動時間（UTC） */
	@Column(name = "last_updated_date", nullable = false)
	private Instant lastUpdatedDate;

	/**
	 * 建立請求佇列資料。
	 *
	 * @param command 建立請求佇列命令
	 * @param now     建立時間（UTC）
	 */
	public void create(CreateQueuedRequestCommand command, Instant now) {
		if (command == null) {
			throw new IllegalArgumentException("CreateQueuedRequestCommand 不可為 null");
		}
		if (command.getBucketName() == null || command.getBucketName().isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		Instant timestamp = now == null ? Instant.now() : now;
		this.bucketName = command.getBucketName().trim();
		this.system = command.getSystem() == null || command.getSystem().isBlank() ? this.bucketName : command.getSystem().trim();
		this.type = command.getType() == null || command.getType().isBlank() ? "default" : command.getType().trim();
		this.classType = command.getClassType() == null ? "" : command.getClassType();
		this.content = command.getContent();
		this.status = RequestStatus.PENDING;
		this.retryCount = 0;
		this.maxRetries = command.getMaxRetries() != null && command.getMaxRetries() > 0
				? command.getMaxRetries()
				: DEFAULT_MAX_RETRIES;
		this.createdDate = timestamp;
		this.lastUpdatedDate = timestamp;
	}

	/**
	 * 建立請求佇列資料（以當前 UTC 時間建立）。
	 *
	 * @param command 建立請求佇列命令
	 */
	public void create(CreateQueuedRequestCommand command) {
		this.create(command, Instant.now());
	}

	/**
	 * 標記為處理中，避免其他節點重複取出。
	 *
	 * @param now 認領時間（UTC）
	 */
	public void markProcessing(Instant now) {
		Instant timestamp = now == null ? Instant.now() : now;
		this.status = RequestStatus.PROCESSING;
		this.processingStartedAt = timestamp;
		this.lastUpdatedDate = timestamp;
	}

	/**
	 * 標記請求處理完成（保留 {@link #processingStartedAt} 作為開始處理與耗時追蹤軌跡）。
	 *
	 * @param now 完成時間（UTC）
	 */
	public void markDone(Instant now) {
		Instant timestamp = now == null ? Instant.now() : now;
		this.status = RequestStatus.DONE;
		this.errorMessage = null;
		this.lastUpdatedDate = timestamp;
	}

	/**
	 * 標記請求處理完成（以當前 UTC 時間）。
	 */
	public void markDone() {
		this.markDone(Instant.now());
	}

	/**
	 * 標記請求處理失敗；累計重試次數，達上限時轉為 {@link RequestStatus#DEAD} 隔離。
	 *
	 * <p>
	 * 若仍可重試（{@link RequestStatus#ERROR}）則清空 {@link #processingStartedAt} 等待下輪認領；
	 * 若已達上限進入終態 {@link RequestStatus#DEAD} 則保留最後一次開始處理時間以利事後稽核。
	 * </p>
	 *
	 * @param errorMessage 錯誤訊息
	 * @param now          失敗時間（UTC）
	 */
	public void markError(String errorMessage, Instant now) {
		Instant timestamp = now == null ? Instant.now() : now;
		int currentRetries = this.retryCount == null ? 0 : this.retryCount;
		int limit = this.maxRetries == null || this.maxRetries <= 0 ? DEFAULT_MAX_RETRIES : this.maxRetries;
		this.retryCount = currentRetries + 1;
		this.errorMessage = errorMessage;
		boolean dead = this.retryCount >= limit;
		this.status = dead ? RequestStatus.DEAD : RequestStatus.ERROR;
		if (!dead) {
			this.processingStartedAt = null;
		}
		this.lastUpdatedDate = timestamp;
	}

	/**
	 * 標記請求處理失敗（以當前 UTC 時間）。
	 *
	 * @param errorMessage 錯誤訊息
	 */
	public void markError(String errorMessage) {
		this.markError(errorMessage, Instant.now());
	}

	/**
	 * 回收超時卡死的處理中請求，重置為 {@link RequestStatus#PENDING}。
	 *
	 * @param now 回收時間（UTC）
	 */
	public void recoverToPending(Instant now) {
		Instant timestamp = now == null ? Instant.now() : now;
		this.status = RequestStatus.PENDING;
		this.processingStartedAt = null;
		this.lastUpdatedDate = timestamp;
	}
}

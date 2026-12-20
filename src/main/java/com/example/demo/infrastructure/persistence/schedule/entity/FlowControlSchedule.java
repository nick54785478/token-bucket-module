package com.example.demo.infrastructure.persistence.schedule.entity;

import java.time.Instant;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import com.example.demo.application.shared.command.CreateFlowScheduleCommand;
import com.example.demo.application.shared.command.UpdateFlowScheduleCommand;
import com.example.demo.application.shared.dto.FlowScheduleJobType;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 流量控制動態排程定義持久化實體（{@code flow_control_schedule} 表）
 *
 * <p>
 * 作為低頻異動的排程配置唯一真相來源（與高併發異動的 {@code token_bucket} 表讀寫隔離），
 * 供各節點固定同步排程 {@code ScheduleSyncJob} 定期差異對齊本地 Quartz Scheduler。
 * </p>
 */
@Entity
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Table(
		name = "flow_control_schedule",
		uniqueConstraints = {
				@UniqueConstraint(name = "uk_flow_schedule_job_name", columnNames = { "job_name" })
		},
		indexes = {
				@Index(name = "idx_flow_schedule_bucket_enabled", columnList = "bucket_name, enabled")
		}
)
public class FlowControlSchedule {

	/** 主鍵識別碼（UUID，由 JPA 自動產生） */
	@Id
	@Column(name = "UUID")
	@GeneratedValue(strategy = GenerationType.UUID)
	private String uuid;

	/** 排程唯一名稱（具唯一約束 {@code uk_flow_schedule_job_name}，對應受管群組中的 Quartz JobKey） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "job_name", nullable = false, length = 100)
	private String jobName;

	/** 綁定的目標令牌桶名稱（須存在於 {@code token_bucket} 表，同步時寫入 {@code JobDataMap}） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "bucket_name", nullable = false, length = 100)
	private String bucketName;

	/** 任務類型白名單（預設 {@link FlowScheduleJobType#BUCKET_MAINTAIN}） */
	@Enumerated(EnumType.STRING)
	@Column(name = "job_type", nullable = false, length = 30)
	private FlowScheduleJobType jobType;

	/** 擴充保留欄位：未來擴充 Pull 消費排程時對應白名單 Handler 鍵值 */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "handler_key", length = 100)
	private String handlerKey;

	/** 標準 Quartz Cron 表達式（例如 {@code 0 0/1 * * * ?}） */
	@Column(name = "cron_expression", nullable = false, length = 100)
	private String cronExpression;

	/** 排程啟停開關（{@code true} = 啟用並同步至各節點 Quartz；{@code false} = 停用並自各節點移除） */
	@Column(name = "enabled", nullable = false)
	private Boolean enabled;

	/** 排程用途與維運備註（選填，於 MSSQL 對應 {@code NVARCHAR(255)} 支援中文 Unicode） */
	@JdbcTypeCode(SqlTypes.NVARCHAR)
	@Column(name = "description", length = 255)
	private String description;

	/** 建立時間（UTC，建立後不可變更） */
	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	/** 最後異動時間（UTC） */
	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	/** JPA 樂觀鎖版本號 */
	@Version
	private Long version;

	/**
	 * 依建立命令初始化動態排程定義實體。
	 *
	 * @param command 建立排程命令物件
	 * @param now     當前 UTC 時間
	 */
	public void create(CreateFlowScheduleCommand command, Instant now) {
		if (command == null) {
			throw new IllegalArgumentException("CreateFlowScheduleCommand 不可為 null");
		}
		if (command.getJobName() == null || command.getJobName().isBlank()) {
			throw new IllegalArgumentException("jobName 不可為空白");
		}
		if (command.getBucketName() == null || command.getBucketName().isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		if (command.getCronExpression() == null || command.getCronExpression().isBlank()) {
			throw new IllegalArgumentException("cronExpression 不可為空白");
		}

		Instant timestamp = now == null ? Instant.now() : now;
		this.jobName = command.getJobName().trim();
		this.bucketName = command.getBucketName().trim();
		this.jobType = command.getJobType() == null ? FlowScheduleJobType.BUCKET_MAINTAIN : command.getJobType();
		this.handlerKey = (command.getHandlerKey() == null || command.getHandlerKey().isBlank())
				? null
				: command.getHandlerKey().trim();
		this.cronExpression = command.getCronExpression().trim();
		this.enabled = command.isEnabled();
		this.description = (command.getDescription() == null || command.getDescription().isBlank())
				? null
				: command.getDescription().trim();
		this.createdAt = timestamp;
		this.updatedAt = timestamp;
	}

	/**
	 * 依更新命令修改排程設定（僅覆寫非 {@code null} 欄位）。
	 *
	 * @param command 更新排程命令物件
	 * @param now     當前 UTC 時間
	 */
	public void update(UpdateFlowScheduleCommand command, Instant now) {
		if (command == null) {
			throw new IllegalArgumentException("UpdateFlowScheduleCommand 不可為 null");
		}
		if (command.getCronExpression() != null) {
			if (command.getCronExpression().isBlank()) {
				throw new IllegalArgumentException("cronExpression 不可為空白");
			}
			this.cronExpression = command.getCronExpression().trim();
		}
		if (command.getEnabled() != null) {
			this.enabled = command.getEnabled();
		}
		if (command.getDescription() != null) {
			this.description = command.getDescription().isBlank() ? null : command.getDescription().trim();
		}
		this.updatedAt = now == null ? Instant.now() : now;
	}
}

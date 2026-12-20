package com.example.demo.application.shared.command;

import com.example.demo.application.shared.dto.FlowScheduleJobType;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 建立動態排程定義命令物件（Command）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CreateFlowScheduleCommand {

	/** 排程唯一名稱（對應 Quartz {@code JobKey} 名稱） */
	private String jobName;

	/** 綁定的目標令牌桶名稱（須已存在於 {@code token_bucket} 表） */
	private String bucketName;

	/** 任務類型白名單（預設 {@link FlowScheduleJobType#BUCKET_MAINTAIN}） */
	@Builder.Default
	private FlowScheduleJobType jobType = FlowScheduleJobType.BUCKET_MAINTAIN;

	/** 擴充保留欄位：未來擴充 Pull 消費排程時對應白名單 Handler 鍵值 */
	private String handlerKey;

	/** Quartz Cron 表達式（例如 {@code 0 0/1 * * * ?}） */
	private String cronExpression;

	/** 排程啟停開關（預設 {@code true}） */
	@Builder.Default
	private boolean enabled = true;

	/** 排程用途與維運備註（選填） */
	private String description;
}

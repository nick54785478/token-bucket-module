package com.example.demo.application.shared.command;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 更新動態排程定義命令物件（Command）
 *
 * <p>
 * 僅覆寫非 {@code null} 的欄位，便於單獨調整 Cron、切換啟停開關或更新備註。
 * </p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UpdateFlowScheduleCommand {

	/** 目標排程唯一名稱（必填） */
	private String jobName;

	/** 新的 Quartz Cron 表達式（選填；{@code null} 代表維持原值） */
	private String cronExpression;

	/** 新的啟停開關狀態（選填；{@code null} 代表維持原值） */
	private Boolean enabled;

	/** 新的維運備註（選填；{@code null} 代表維持原值） */
	private String description;
}

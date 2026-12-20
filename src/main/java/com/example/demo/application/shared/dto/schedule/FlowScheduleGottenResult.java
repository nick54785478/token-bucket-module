package com.example.demo.application.shared.dto.schedule;

import java.time.Instant;

import com.example.demo.application.shared.vo.FlowScheduleJobType;

/**
 * 動態排程定義查詢結果載體（純應用層 DTO，不耦合 JPA Entity）
 *
 * @param uuid           主鍵識別碼
 * @param jobName        排程唯一名稱（對應 Quartz JobKey）
 * @param bucketName     綁定的目標令牌桶名稱
 * @param jobType        任務類型白名單
 * @param handlerKey     擴充保留欄位（Handler 鍵值）
 * @param cronExpression Quartz Cron 表達式
 * @param enabled        排程啟停開關（{@code true} 啟用、{@code false} 停用）
 * @param description    維運備註說明
 * @param createdAt      建立時間（UTC）
 * @param updatedAt      最後異動時間（UTC）
 */
public record FlowScheduleGottenResult(
		String uuid,
		String jobName,
		String bucketName,
		FlowScheduleJobType jobType,
		String handlerKey,
		String cronExpression,
		boolean enabled,
		String description,
		Instant createdAt,
		Instant updatedAt) {
}

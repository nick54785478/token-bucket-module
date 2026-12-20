package com.example.demo.application.shared.dto.schedule;

/**
 * 單次排程差異對齊同步結果摘要（純應用層 DTO）
 *
 * @param registeredCount  本次新註冊至本地 Quartz 的排程筆數
 * @param rescheduledCount 本次因 Cron 或設定變更而原地平滑更新的排程筆數
 * @param removedCount     本次因停用或刪除而自本地 Quartz 移除的排程筆數
 * @param skippedCount     本次設定完全一致而略過不動（冪等）的排程筆數
 * @param failedCount      本次因非法 Cron 或單筆異常而被隔離略過的排程筆數
 */
public record FlowScheduleSyncSummaryResult(
		int registeredCount,
		int rescheduledCount,
		int removedCount,
		int skippedCount,
		int failedCount) {
}

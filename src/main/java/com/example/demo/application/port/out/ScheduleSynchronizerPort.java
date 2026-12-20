package com.example.demo.application.port.out;

import com.example.demo.application.shared.dto.schedule.FlowScheduleSyncSummaryResult;

/**
 * 排程差異對齊同步與 Cron 驗證 Outbound Port
 *
 * <p>
 * 屬於 Application Layer 的抽象合約，將 Quartz {@code Scheduler} 差異對齊與
 * {@code CronExpression} 語法／頻率檢核隔離於外層實作，保持應用層零排程框架依賴。
 * </p>
 */
public interface ScheduleSynchronizerPort {

	/**
	 * 讀取資料庫 {@code flow_control_schedule} 表，與本節點本地 Quartz 受管群組執行 Diff-Only 冪等差異對齊。
	 *
	 * @return 本次同步執行統計結果（新增／原地更新／移除／略過／失敗隔離筆數）
	 */
	FlowScheduleSyncSummaryResult syncManagedSchedules();

	/**
	 * 檢核傳入字串是否為合法的 Quartz Cron 表達式。
	 *
	 * @param cronExpression 待檢核的 Cron 表達式
	 * @return 合法回傳 {@code true}，否則回傳 {@code false}
	 */
	boolean isValidCronExpression(String cronExpression);

	/**
	 * 估算合法 Quartz Cron 表達式連續觸發之間的最小間隔秒數（用於高頻排程安全護欄檢核）。
	 *
	 * @param cronExpression 合法的 Quartz Cron 表達式
	 * @return 最小觸發間隔秒數（單次未來排程回傳 {@link Long#MAX_VALUE}）
	 */
	long estimateMinIntervalSeconds(String cronExpression);
}

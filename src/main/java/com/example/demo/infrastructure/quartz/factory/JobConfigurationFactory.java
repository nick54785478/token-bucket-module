package com.example.demo.infrastructure.quartz.factory;

import java.util.Collections;
import java.util.Map;

import org.quartz.CronScheduleBuilder;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Quartz 排程註冊工廠類
 *
 * <p>
 * 支援攜帶 {@link JobDataMap} 為每個令牌桶建立各自獨立的 {@link JobDetail} 與 {@link Trigger}，
 * 並在多節點 JDBC JobStore 叢集環境下預設不覆蓋已存在之 Job，避免滾動重啟時中斷執行中排程。
 * </p>
 *
 * <p>
 * 所有 CronTrigger 統一套用 {@code MISFIRE_INSTRUCTION_DO_NOTHING} 策略：當單輪排程超時並由
 * {@code @DisallowConcurrentExecution} 阻止重疊時，錯過的觸發點直接略過並等待下一個正常 Cron 週期，
 * 避免結束後連環追趕造成系統滿載。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class JobConfigurationFactory {

	private final Scheduler scheduler;

	private JobDetail buildJobDetail(
			Class<? extends Job> jobClass,
			String jobName,
			String groupName,
			Map<String, Object> jobData) {
		JobBuilder builder = JobBuilder.newJob(jobClass)
				.withIdentity(jobName, groupName)
				.storeDurably();
		if (jobData != null && !jobData.isEmpty()) {
			builder.usingJobData(new JobDataMap(jobData));
		}
		return builder.build();
	}

	private Trigger buildCronTrigger(JobDetail jobDetail, String triggerName, String groupName, String cronExpression) {
		if (cronExpression == null || cronExpression.isBlank()) {
			return TriggerBuilder.newTrigger()
					.forJob(jobDetail)
					.withIdentity(triggerName, groupName)
					.startNow()
					.build();
		}

		return TriggerBuilder.newTrigger()
				.forJob(jobDetail)
				.withIdentity(triggerName, groupName)
				.startNow()
				.withSchedule(CronScheduleBuilder.cronSchedule(cronExpression)
						.withMisfireHandlingInstructionDoNothing())
				.build();
	}

	/**
	 * 註冊排程（預設不覆蓋已存在排程且不帶額外 JobData）。
	 *
	 * @param jobClass       Quartz Job 類別
	 * @param jobName        排程名稱
	 * @param groupName      排程群組
	 * @param triggerName    觸發器名稱
	 * @param cronExpression Cron 表達式
	 */
	public void registerSchedule(Class<? extends Job> jobClass, String jobName, String groupName, String triggerName,
			String cronExpression) {
		this.registerSchedule(jobClass, jobName, groupName, triggerName, cronExpression, false, Collections.emptyMap());
	}

	/**
	 * 註冊排程（可指定覆蓋策略，不帶額外 JobData）。
	 *
	 * @param jobClass          Quartz Job 類別
	 * @param jobName           排程名稱
	 * @param groupName         排程群組
	 * @param triggerName       觸發器名稱
	 * @param cronExpression    Cron 表達式
	 * @param overwriteExisting 是否覆蓋已存在的同名排程
	 */
	public void registerSchedule(Class<? extends Job> jobClass, String jobName, String groupName, String triggerName,
			String cronExpression, boolean overwriteExisting) {
		this.registerSchedule(jobClass, jobName, groupName, triggerName, cronExpression, overwriteExisting,
				Collections.emptyMap());
	}

	/**
	 * 註冊排程，支援攜帶自訂 {@code jobData}（例如各桶專屬 {@code bucketName}）與覆蓋策略。
	 *
	 * @param jobClass          Quartz Job 類別
	 * @param jobName           排程名稱
	 * @param groupName         排程群組
	 * @param triggerName       觸發器名稱
	 * @param cronExpression    Cron 表達式
	 * @param overwriteExisting 是否覆蓋已存在的同名排程
	 * @param jobData           傳遞給 Job 執行期讀取的參數映射
	 */
	public void registerSchedule(Class<? extends Job> jobClass, String jobName, String groupName, String triggerName,
			String cronExpression, boolean overwriteExisting, Map<String, Object> jobData) {
		JobDetail jobDetail = this.buildJobDetail(jobClass, jobName, groupName, jobData);
		Trigger trigger = this.buildCronTrigger(jobDetail, triggerName, groupName, cronExpression);
		try {
			if (scheduler.checkExists(jobDetail.getKey())) {
				if (!overwriteExisting) {
					log.info("[Quartz] 排程 {} 已存在且未啟用覆蓋模式，略過重複註冊", jobDetail.getKey());
					return;
				}
				log.info("[Quartz] 存在相同排程 key={}，依設定先刪除後重建", jobDetail.getKey());
				scheduler.deleteJob(jobDetail.getKey());
			}
			scheduler.scheduleJob(jobDetail, trigger);
			log.info("[Quartz] 已註冊排程 job=[{}] group=[{}] trigger=[{}] cron=[{}]",
					jobName, groupName, triggerName, cronExpression);
		} catch (SchedulerException e) {
			log.error("[Quartz] 註冊排程失敗 job=[{}] group=[{}] trigger=[{}] cron=[{}]",
					jobName, groupName, triggerName, cronExpression, e);
		}
	}
}

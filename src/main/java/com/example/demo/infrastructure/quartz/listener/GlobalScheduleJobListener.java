package com.example.demo.infrastructure.quartz.listener;

import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobListener;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 全域排程監聽器
 * <p>
 * 用途 : 監控所有 Quartz Job 的執行行為。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GlobalScheduleJobListener implements JobListener {

	/**
	 * 取得 Listener 名稱
	 *
	 * @return Listener 名稱
	 */
	@Override
	public String getName() {
		return "GlobalScheduleJobListener";
	}

	/**
	 * Job 執行前動作：建立執行紀錄
	 *
	 * @param context {@link JobExecutionContext}
	 */
	@Override
	public void jobToBeExecuted(JobExecutionContext context) {
		JobDetail jobDetail = context.getJobDetail();
		String jobName = jobDetail.getKey().getName();
		log.debug("[GlobalJobListener] Job {} 準備執行 : {}", jobName, jobDetail.getKey());
	}

	/**
	 * Job 被 veto（中止）時執行的動作
	 *
	 * @param context {@link JobExecutionContext}
	 */
	@Override
	public void jobExecutionVetoed(JobExecutionContext context) {
		JobDetail jobDetail = context.getJobDetail();
		String jobName = jobDetail.getKey().getName();
		log.debug("[GlobalJobListener] Job {} 被中止（Vetoed）: {}", jobName, jobDetail.getKey());
	}

	/**
	 * Job 執行完畢後的動作（不論成功或失敗皆會進入）
	 *
	 * @param context      {@link JobExecutionContext}
	 * @param jobException {@link JobExecutionException}
	 */
	@Override
	public void jobWasExecuted(JobExecutionContext context, JobExecutionException jobException) {
		JobDetail jobDetail = context.getJobDetail();
		String jobName = jobDetail.getKey().getName();
		log.debug("[GlobalJobListener] Job {} 執行完畢: {}", jobName, jobDetail.getKey());
	}

}

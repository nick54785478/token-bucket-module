package com.example.demo.presentation.scheduler;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.ScheduleSynchronizerPort;
import com.example.demo.application.shared.dto.FlowControlRuntimeSettings;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 資料庫動態排程差異同步任務（Presentation Layer - Quartz Driving Adapter）
 *
 * <p>
 * 固定週期巡檢資料庫 {@code flow_control_schedule} 表，並透過 {@link ScheduleSynchronizerPort}
 * 將變更以 Diff-Only 冪等方式同步至本節點記憶體內的 Quartz Scheduler。
 * </p>
 *
 * <p>
 * <strong>關鍵設計原則</strong>：本任務<strong>嚴禁加掛分散式鎖</strong>，確保多節點 {@code RAMJobStore}
 * 環境下叢集內每一台節點皆能各自完成本地 Quartz 排程對齊；僅於單節點內以
 * {@link DisallowConcurrentExecution} 防止同節點重疊執行。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@DisallowConcurrentExecution
public class ScheduleSyncJob implements Job {

	/** 排程差異對齊同步 Outbound Port */
	private final ScheduleSynchronizerPort scheduleSynchronizerPort;

	/** 流量控制執行期設定載體 */
	private final FlowControlRuntimeSettings runtimeSettings;

	/**
	 * Quartz 定時觸發入口：檢查模組總開關後執行本節點受管排程之 Diff-Only 同步。
	 *
	 * @param context Quartz 執行上下文
	 * @throws JobExecutionException Quartz 執行例外
	 */
	@Override
	public void execute(JobExecutionContext context) throws JobExecutionException {
		if (!runtimeSettings.enabled()) {
			return;
		}
		log.debug("[ScheduleSyncJob] 開始執行本節點動態排程差異對齊");
		scheduleSynchronizerPort.syncManagedSchedules();
	}
}

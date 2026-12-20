package com.example.demo.presentation.scheduler;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.DistributeLockManagerPort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 清理過期分散式鎖的排程任務
 *
 * <p>
 * 交易邊界收斂於 {@link DistributeLockManagerPort#clearAllExpiredLocks()} 內部，
 * 避免 Quartz 任務直接依賴方法層級代理交易。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@DisallowConcurrentExecution
public class CleanExpiredLocksJob implements Job {

	private final DistributeLockManagerPort distributeLockManagerPort;

	/**
	 * 執行過期分散式鎖清理。
	 *
	 * @param context Quartz 執行上下文
	 */
	@Override
	public void execute(JobExecutionContext context) throws JobExecutionException {
		int deleted = distributeLockManagerPort.clearAllExpiredLocks();
		log.debug("[CleanExpiredLocksJob] 清理過期鎖任務完成，共移除 {} 筆", deleted);
	}

}

package com.example.demo.application.service;

import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.example.demo.application.port.out.FlowScheduleManagerPort;
import com.example.demo.application.port.out.ScheduleSynchronizerPort;
import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.application.shared.command.CreateFlowScheduleCommand;
import com.example.demo.application.shared.command.UpdateFlowScheduleCommand;
import com.example.demo.application.shared.vo.FlowControlRuntimeSettings;
import com.example.demo.application.shared.dto.schedule.FlowScheduleGottenResult;
import com.example.demo.application.shared.vo.FlowScheduleJobType;
import com.example.demo.application.shared.dto.schedule.FlowScheduleSyncSummaryResult;
import com.example.demo.application.shared.exception.FlowScheduleNotFoundException;
import com.example.demo.application.shared.exception.TokenBucketNotFoundException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 流量控制動態排程命令調度服務（Application Layer）
 *
 * <p>
 * 負責驗證排程建立／更新請求（檢核 {@code bucketName} 存在性、Cron 語法合法性與最低間隔護欄），
 * 將排程定義持久化至 {@code flow_control_schedule} 表，並於資料庫交易正式提交（{@code afterCommit}）後
 * 立即觸發本節點執行一次差異對齊同步；若交易回滾則絕不異動本地 Quartz。
 * 叢集內其餘節點將於下一輪 {@code ScheduleSyncJob} 巡檢自動對齊。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FlowScheduleCommandService {

	private final FlowScheduleManagerPort flowScheduleManagerPort;
	private final TokenBucketManagerPort tokenBucketManagerPort;
	private final FlowControlRuntimeSettings runtimeSettings;
	private final ObjectProvider<ScheduleSynchronizerPort> scheduleSynchronizerPortProvider;

	/**
	 * 查詢資料庫中所有已定義的動態排程清單（依 {@code jobName} 排序）。
	 *
	 * @return 動態排程定義清單
	 */
	@Transactional(readOnly = true)
	public List<FlowScheduleGottenResult> listSchedules() {
		return flowScheduleManagerPort.findAllSchedules();
	}

	/**
	 * 建立新的動態排程定義並觸發本節點即時對齊至 Quartz。
	 *
	 * @param command 建立排程命令物件
	 * @return 新建立完成的排程定義快照
	 * @throws IllegalArgumentException     當欄位缺漏、Cron 非法或觸發頻率低於安全間隔護欄時拋出
	 * @throws TokenBucketNotFoundException 當綁定的 {@code bucketName} 尚未於 {@code token_bucket} 表註冊時拋出
	 */
	@Transactional
	public FlowScheduleGottenResult createSchedule(CreateFlowScheduleCommand command) {
		if (command == null) {
			throw new IllegalArgumentException("建立排程命令不可為 null");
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

		String trimmedBucket = command.getBucketName().trim();
		tokenBucketManagerPort.findByBucketName(trimmedBucket)
				.orElseThrow(() -> new TokenBucketNotFoundException(trimmedBucket));

		String trimmedCron = command.getCronExpression().trim();
		validateCronAndGuardrail(trimmedCron);

		FlowScheduleJobType resolvedJobType = command.getJobType() == null
				? FlowScheduleJobType.BUCKET_MAINTAIN
				: command.getJobType();
		if (resolvedJobType == FlowScheduleJobType.PULL_CONSUMER
				&& (command.getHandlerKey() == null || command.getHandlerKey().isBlank())) {
			throw new IllegalArgumentException("當 jobType 為 PULL_CONSUMER 時，handlerKey 不可為空白");
		}

		CreateFlowScheduleCommand normalized = CreateFlowScheduleCommand.builder()
				.jobName(command.getJobName().trim())
				.bucketName(trimmedBucket)
				.jobType(resolvedJobType)
				.handlerKey(command.getHandlerKey())
				.cronExpression(trimmedCron)
				.enabled(command.isEnabled())
				.description(command.getDescription())
				.build();

		FlowScheduleGottenResult created = flowScheduleManagerPort.createSchedule(normalized);
		warnIfMaintainCronSlowerThanBucketRefill(
				created.jobName(), created.bucketName(), created.jobType(), created.cronExpression());
		triggerSyncAfterCommit();
		return created;
	}

	/**
	 * 更新既有動態排程定義（Cron 表達式、啟停開關或備註）並觸發本節點即時對齊。
	 *
	 * @param command 更新排程命令物件
	 * @return 更新後的排程定義快照
	 * @throws IllegalArgumentException      當 {@code jobName} 空白、無任何可更新欄位或 Cron 違反護欄時拋出
	 * @throws FlowScheduleNotFoundException 當查無目標排程定義時拋出
	 */
	@Transactional
	public FlowScheduleGottenResult updateSchedule(UpdateFlowScheduleCommand command) {
		if (command == null || command.getJobName() == null || command.getJobName().isBlank()) {
			throw new IllegalArgumentException("jobName 不可為空白");
		}
		if (command.getCronExpression() == null
				&& command.getEnabled() == null
				&& command.getDescription() == null) {
			throw new IllegalArgumentException("至少須提供 cronExpression、enabled 或 description 其中一項更新欄位");
		}

		String trimmedCron = null;
		if (command.getCronExpression() != null) {
			if (command.getCronExpression().isBlank()) {
				throw new IllegalArgumentException("cronExpression 不可為空白");
			}
			trimmedCron = command.getCronExpression().trim();
			validateCronAndGuardrail(trimmedCron);
		}

		String trimmedJobName = command.getJobName().trim();
		UpdateFlowScheduleCommand normalized = UpdateFlowScheduleCommand.builder()
				.jobName(trimmedJobName)
				.cronExpression(trimmedCron)
				.enabled(command.getEnabled())
				.description(command.getDescription())
				.build();

		FlowScheduleGottenResult updated = flowScheduleManagerPort.updateSchedule(normalized)
				.orElseThrow(() -> new FlowScheduleNotFoundException(trimmedJobName));
		if (trimmedCron != null) {
			warnIfMaintainCronSlowerThanBucketRefill(
					updated.jobName(), updated.bucketName(), updated.jobType(), updated.cronExpression());
		}
		triggerSyncAfterCommit();
		return updated;
	}

	/**
	 * 刪除指定動態排程定義並同步自本節點 Quartz 移除。
	 *
	 * @param jobName 目標排程名稱
	 * @throws IllegalArgumentException      當 {@code jobName} 為空白時拋出
	 * @throws FlowScheduleNotFoundException 當查無目標排程定義時拋出
	 */
	@Transactional
	public void deleteSchedule(String jobName) {
		if (jobName == null || jobName.isBlank()) {
			throw new IllegalArgumentException("jobName 不可為空白");
		}
		String trimmedJobName = jobName.trim();
		boolean deleted = flowScheduleManagerPort.deleteSchedule(trimmedJobName);
		if (!deleted) {
			throw new FlowScheduleNotFoundException(trimmedJobName);
		}
		triggerSyncAfterCommit();
	}

	/**
	 * 手動立即觸發本節點執行一次資料庫與 Quartz 之間的差異對齊同步。
	 *
	 * @return 本次同步執行統計摘要
	 */
	public FlowScheduleSyncSummaryResult syncNow() {
		ScheduleSynchronizerPort synchronizer = scheduleSynchronizerPortProvider.getIfAvailable();
		if (synchronizer == null) {
			return new FlowScheduleSyncSummaryResult(0, 0, 0, 0, 0);
		}
		return synchronizer.syncManagedSchedules();
	}

	private void triggerSyncAfterCommit() {
		Runnable syncAction = () -> {
			try {
				scheduleSynchronizerPortProvider.ifAvailable(ScheduleSynchronizerPort::syncManagedSchedules);
			} catch (Exception ex) {
				log.warn("[FlowScheduleCommandService] 交易提交後觸發本地排程同步失敗（將由下一輪 ScheduleSyncJob 自動補對齊）", ex);
			}
		};

		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					syncAction.run();
				}
			});
		} else {
			syncAction.run();
		}
	}

	private void validateCronAndGuardrail(String cronExpression) {
		ScheduleSynchronizerPort synchronizer = scheduleSynchronizerPortProvider.getIfAvailable();
		if (synchronizer == null) {
			return;
		}
		if (!synchronizer.isValidCronExpression(cronExpression)) {
			throw new IllegalArgumentException("無效的 Quartz Cron 表達式: " + cronExpression);
		}
		int minIntervalSeconds = runtimeSettings.minScheduleIntervalSeconds();
		if (minIntervalSeconds > 0) {
			long actualIntervalSeconds = synchronizer.estimateMinIntervalSeconds(cronExpression);
			if (actualIntervalSeconds < minIntervalSeconds) {
				throw new IllegalArgumentException(
						"排程觸發頻率過高：最小間隔為 " + actualIntervalSeconds + " 秒，不得低於安全護欄 "
								+ minIntervalSeconds + " 秒（cron: " + cronExpression + "）");
			}
		}
	}

	/**
	 * 當維護排程（{@link FlowScheduleJobType#BUCKET_MAINTAIN}）的 Cron 觸發間隔長於目標令牌桶的
	 * {@code refillIntervalMinutes} 時輸出警告日誌，提醒維運實際補水節奏將以較慢的 Cron 為準（單次固定補 1 份，不跨區間暴衝）。
	 *
	 * @param jobName        排程名稱
	 * @param bucketName     綁定的目標令牌桶名稱
	 * @param jobType        排程任務類型
	 * @param cronExpression 排程 Cron 表達式
	 */
	private void warnIfMaintainCronSlowerThanBucketRefill(
			String jobName,
			String bucketName,
			FlowScheduleJobType jobType,
			String cronExpression) {
		if (jobType != FlowScheduleJobType.BUCKET_MAINTAIN) {
			return;
		}
		ScheduleSynchronizerPort synchronizer = scheduleSynchronizerPortProvider.getIfAvailable();
		if (synchronizer == null || cronExpression == null) {
			return;
		}
		long cronIntervalSeconds = synchronizer.estimateMinIntervalSeconds(cronExpression);
		if (cronIntervalSeconds == Long.MAX_VALUE) {
			return;
		}
		tokenBucketManagerPort.findByBucketName(bucketName).ifPresent(bucket -> {
			if (bucket.refillIntervalMinutes() == null || bucket.refillIntervalMinutes() <= 0) {
				return;
			}
			long bucketIntervalSeconds = bucket.refillIntervalMinutes() * 60L;
			if (cronIntervalSeconds > bucketIntervalSeconds) {
				log.warn("[FlowScheduleCommandService] 維護排程 Cron 間隔（{}s）長於令牌桶 refillIntervalMinutes（{}m={}s），"
								+ "實際補水將依排程節奏單次固定補 1 份（refillAmount={}，不跨區間倍數暴衝）。"
								+ "若欲精準對齊，請同步調整 token_bucket.refillIntervalMinutes 或將 Cron 維持每分鐘巡檢。"
								+ " jobName={}, bucketName={}, cron={}",
						cronIntervalSeconds, bucket.refillIntervalMinutes(), bucketIntervalSeconds,
						bucket.refillAmount(), jobName, bucketName, cronExpression);
			}
		});
	}
}

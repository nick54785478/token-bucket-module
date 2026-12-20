package com.example.demo.presentation.scheduler;

import java.util.List;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobDataMap;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.PayloadSerializerPort;
import com.example.demo.application.service.SampleExternalApiApplicationService;
import com.example.demo.application.service.TokenBucketCommandService;
import com.example.demo.application.shared.dto.queue.QueuedRequestGottenResult;
import com.example.demo.application.shared.dto.sample.SampleExternalApiRequest;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 外部 API 純入隊削峰示範 Pull 消費排程（實作白名單 {@link PullConsumerJob}）
 *
 * <p>
 * 僅需透過 {@code POST /flow-control/schedules}（或 DB 寫入 {@code flow_control_schedule} 表）
 * 指定 {@code jobType = PULL_CONSUMER} 與 {@code handlerKey = sample-external-api-consume}，
 * 即可由 {@code ScheduleSyncJob} 跨節點自動註冊與啟停，無須額外撰寫 Registrar。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@DisallowConcurrentExecution
@ConditionalOnProperty(prefix = "flow-control.sample", name = "enabled", havingValue = "true")
public class SampleExternalApiConsumeJob implements PullConsumerJob {

	/** 對應 {@code flow_control_schedule.handler_key} 的白名單鍵值 */
	public static final String HANDLER_KEY = "sample-external-api-consume";

	private final TokenBucketCommandService tokenBucketCommandService;
	private final SampleExternalApiApplicationService sampleExternalApiApplicationService;
	private final PayloadSerializerPort payloadSerializerPort;

	/**
	 * {@inheritDoc}
	 */
	@Override
	public String getHandlerKey() {
		return HANDLER_KEY;
	}

	/**
	 * Quartz 定時觸發入口：優先讀取 {@link JobDataMap} 綁定的 {@code bucketName}，未指定時退回預設外部 API 示範桶。
	 *
	 * @param context Quartz 執行上下文
	 * @throws JobExecutionException Quartz 執行例外
	 */
	@Override
	public void execute(JobExecutionContext context) throws JobExecutionException {
		JobDataMap dataMap = context == null ? null : context.getMergedJobDataMap();
		String bucketName = dataMap == null ? null : dataMap.getString(ProcessFlowJob.JOB_DATA_BUCKET_NAME);
		consumeOnce(bucketName);
	}

	/**
	 * 立即針對預設外部 API 示範桶執行一輪 Pull 拉取與模擬外呼。
	 *
	 * @return 本輪認領並處理的總筆數
	 */
	public int consumeOnce() {
		return consumeOnce(SampleExternalApiApplicationService.EXTERNAL_API_BUCKET);
	}

	/**
	 * 立即針對指定令牌桶執行一輪 Pull 拉取與模擬外呼（依桶內現有 Token 數與模組預設上限認領）。
	 *
	 * @param bucketName 目標令牌桶名稱（空白時退回 {@link SampleExternalApiApplicationService#EXTERNAL_API_BUCKET}）
	 * @return 本輪認領並處理的總筆數
	 */
	public int consumeOnce(String bucketName) {
		String targetBucket = (bucketName == null || bucketName.isBlank())
				? SampleExternalApiApplicationService.EXTERNAL_API_BUCKET
				: bucketName.trim();

		List<QueuedRequestGottenResult> claimed = tokenBucketCommandService.claimQueuedRequests(targetBucket);
		if (claimed.isEmpty()) {
			return 0;
		}

		log.info("[SampleExternalApiConsumeJob] 本輪認領 {} 筆外部 API 排隊請求準備外呼，bucketName={}",
				claimed.size(), targetBucket);
		for (QueuedRequestGottenResult item : claimed) {
			try {
				SampleExternalApiRequest request = payloadSerializerPort.deserialize(
						item.content(), item.classType(), SampleExternalApiRequest.class);
				sampleExternalApiApplicationService.callMockExternalApi(request);
				tokenBucketCommandService.markRequestDone(item.uuid());
			} catch (Exception ex) {
				log.error("[SampleExternalApiConsumeJob] 模擬外部 API 呼叫失敗 uuid={}, error={}",
						item.uuid(), ex.getMessage());
				tokenBucketCommandService.markRequestFailed(item.uuid(), ex.getMessage());
			}
		}
		return claimed.size();
	}
}

package com.example.demo.presentation.scheduler;

import java.util.List;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.JobDataMap;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.PayloadSerializerPort;
import com.example.demo.application.service.SampleFlowService;
import com.example.demo.application.service.TokenBucketCommandService;
import com.example.demo.application.shared.dto.queue.QueuedRequestGottenResult;
import com.example.demo.application.shared.dto.sample.SampleFlowPayload;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 示範用 Pull 消費排程（專門消化 {@code flow-control} 令牌桶的排隊請求）
 *
 * <p>
 * 示範 Pull 模式下的標準消費實作：
 * </p>
 * <ol>
 * <li>主動呼叫 {@link TokenBucketCommandService#claimQueuedRequests(String)} 依可用
 * Token 配額認領 {@code PROCESSING} 請求。</li>
 * <li>依每筆請求的 {@code classType} 與 {@code content} 反序列化回
 * {@link SampleFlowPayload}。</li>
 * <li>執行業務重播並回報 {@code markRequestDone} 或 {@code markRequestFailed}（達上限自動轉
 * {@code DEAD}）。</li>
 * </ol>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@DisallowConcurrentExecution
@ConditionalOnProperty(prefix = "flow-control.sample", name = "enabled", havingValue = "true")
public class SampleFlowConsumeJob implements PullConsumerJob {

	/** 本示範 Pull 消費排程於 {@code flow_control_schedule.handler_key} 對應的白名單鍵值 */
	public static final String HANDLER_KEY = "sample-flow-consume";

	/** 令牌桶命令服務，負責 Pull 認領與狀態回報 */
	private final TokenBucketCommandService tokenBucketCommandService;

	/** 示範流量服務，負責執行重播邏輯 */
	private final SampleFlowService sampleFlowService;

	/** 請求負載反序列化 Outbound Port */
	private final PayloadSerializerPort payloadSerializerPort;

	/**
	 * {@inheritDoc}
	 */
	@Override
	public String getHandlerKey() {
		return HANDLER_KEY;
	}

	/**
	 * Quartz 定時觸發入口：優先從 {@link JobDataMap} 讀取動態排程綁定的 {@code bucketName}，
	 * 若未指定則退回 {@link SampleFlowService#DEFAULT_BUCKET}。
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
	 * 立即針對預設示範令牌桶執行一輪 Pull 拉取與消化（供測試 API 手動觸發驗證）。
	 *
	 * @return 本輪認領並處理的總筆數
	 */
	public int consumeOnce() {
		return consumeOnce(SampleFlowService.DEFAULT_BUCKET);
	}

	/**
	 * 立即針對指定令牌桶執行一輪 Pull 拉取與消化（完全依桶內現有 Token 數與模組預設上限認領）。
	 *
	 * @param bucketName 目標令牌桶名稱（若為空白則退回 {@link SampleFlowService#DEFAULT_BUCKET}）
	 * @return 本輪認領並處理的總筆數
	 */
	public int consumeOnce(String bucketName) {
		String targetBucket = (bucketName == null || bucketName.isBlank())
				? SampleFlowService.DEFAULT_BUCKET
				: bucketName.trim();
		List<QueuedRequestGottenResult> claimed = tokenBucketCommandService.claimQueuedRequests(targetBucket);
		if (claimed.isEmpty()) {
			return 0;
		}

		log.info("[SampleFlowConsumeJob] 本輪共認領 {} 筆排隊請求準備消化，bucketName={}", claimed.size(), targetBucket);
		for (QueuedRequestGottenResult item : claimed) {
			try {
				SampleFlowPayload flowPayload = payloadSerializerPort.deserialize(
						item.content(), item.classType(), SampleFlowPayload.class);
				sampleFlowService.replayQueuedRequest(flowPayload);
				tokenBucketCommandService.markRequestDone(item.uuid());
			} catch (Exception ex) {
				log.error("[SampleFlowConsumeJob] 重播失敗 uuid={}, error={}", item.uuid(), ex.getMessage());
				tokenBucketCommandService.markRequestFailed(item.uuid(), ex.getMessage());
			}
		}
		return claimed.size();
	}
}

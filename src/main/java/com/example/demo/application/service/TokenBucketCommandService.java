package com.example.demo.application.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.example.demo.application.annotation.FlowControl;
import com.example.demo.application.port.out.FlowScheduleManagerPort;
import com.example.demo.application.port.out.PayloadSerializerPort;
import com.example.demo.application.port.out.RequestQueueManagerPort;
import com.example.demo.application.port.out.ScheduleSynchronizerPort;
import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.application.shared.command.CreateQueuedRequestCommand;
import com.example.demo.application.shared.command.CreateTokenBucketCommand;
import com.example.demo.application.shared.command.UpdateTokenBucketConfigCommand;
import com.example.demo.application.shared.dto.bucket.BatchFlowControlPartitionResult;
import com.example.demo.application.shared.vo.FlowControlRuntimeSettings;
import com.example.demo.application.shared.dto.queue.QueuedRequestGottenResult;
import com.example.demo.application.shared.dto.bucket.TokenBucketGottenResult;
import com.example.demo.application.shared.exception.TokenBucketNotFoundException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 令牌桶命令調度服務（維護與 Pull 消費嚴格分離）
 *
 * <p>
 * 明確拆分「維護（補水／回收）」與「消費（拉取／扣減／記帳）」兩條路徑：
 * </p>
 * <ul>
 * <li>{@link #maintainBucket(String)}：專供具分散式鎖保護的 {@code ProcessFlowJob} 呼叫，負責回收超時 {@code PROCESSING} 請求並以 CAS 原子補發 Token。</li>
 * <li>{@link #claimQueuedRequests(String)}：專供子專案 Pull 消費排程呼叫，<strong>不觸發補水</strong>，僅依桶內現有可用 Token 數撈取佇列、原子批次扣減並標記 {@code PROCESSING}。</li>
 * <li>{@link #markRequestDone(String)} / {@link #markRequestFailed(String, String)}：供子專案於處理完畢後回報狀態（達重試上限自動隔離為 {@code DEAD}）。</li>
 * <li>{@link #updateBucketConfig(UpdateTokenBucketConfigCommand)} / {@link #fillBucketTokens(String, int)} /
 * {@link #clearBucketTokens(String)} / {@link #listBucketNames()}：提供執行期動態調整令牌桶參數與維運控制能力。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TokenBucketCommandService {

	private final TokenBucketManagerPort tokenBucketManagerPort;
	private final RequestQueueManagerPort requestQueueManagerPort;
	private final FlowScheduleManagerPort flowScheduleManagerPort;
	private final PayloadSerializerPort payloadSerializerPort;
	private final FlowControlRuntimeSettings runtimeSettings;
	private final ObjectProvider<ScheduleSynchronizerPort> scheduleSynchronizerPortProvider;

	/**
	 * 執行令牌桶例行維護：回收超時卡死的 {@code PROCESSING} 請求，並依補發間隔以 CAS 原子補充 Token。
	 *
	 * <p>
	 * 應由具分散式鎖保護的維護排程（{@code ProcessFlowJob}）定時觸發。
	 * </p>
	 *
	 * @param bucketName 令牌桶名稱
	 */
	@Transactional
	public void maintainBucket(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			return;
		}
		long timeoutSeconds = runtimeSettings.processingTimeoutSeconds();
		if (timeoutSeconds > 0) {
			requestQueueManagerPort.recoverTimedOutProcessingRequests(bucketName, Duration.ofSeconds(timeoutSeconds));
		}
		tokenBucketManagerPort.fillTokensByInterval(bucketName);
	}

	/**
	 * Pull 拉取模式核心入口：純粹依目前桶內現有可用 Token 數與模組預設批次上限（{@code defaultClaimBatchSize}）
	 * 認領本輪可處理的排隊請求（不觸發補發 Token）。
	 *
	 * <p>
	 * 回傳的每筆 {@link QueuedRequestGottenResult} 皆已批次扣除對應 Token 並標記為 {@code PROCESSING}，
	 * 呼叫端（子專案）可依 {@code classType} 與 {@code content} 自行反序列化處理，
	 * 完成後呼叫 {@link #markRequestDone(String)} 或 {@link #markRequestFailed(String, String)}。
	 * </p>
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 已認領且標記為 {@code PROCESSING} 的請求清單（無可用 Token 或無待處理請求時回傳空清單）
	 */
	@Transactional
	public List<QueuedRequestGottenResult> claimQueuedRequests(String bucketName) {
		return claimQueuedRequestsInternal(bucketName, runtimeSettings.defaultClaimBatchSize());
	}

	/**
	 * Pull 拉取模式指定批次上限入口：以 {@code min(可用 Token 數, maxBatchSize)} 作為單輪認領上限（不觸發補發 Token）。
	 *
	 * <p>
	 * 建議子專案依據「{@code maxBatchSize × 單筆外部呼叫最大 Timeout ≪ processingTimeoutSeconds}」原則設定此參數，
	 * 避免離峰容量放大時單輪認領過多請求，導致後段請求停留在 {@code PROCESSING} 超過超時門檻而被其他節點重複執行。
	 * </p>
	 *
	 * @param bucketName   令牌桶名稱
	 * @param maxBatchSize 單輪最多認領筆數上限（必須大於 {@code 0}）
	 * @return 已認領且標記為 {@code PROCESSING} 的請求清單（無可用 Token 或無待處理請求時回傳空清單）
	 * @throws IllegalArgumentException 當 {@code maxBatchSize <= 0} 時拋出
	 */
	@Transactional
	public List<QueuedRequestGottenResult> claimQueuedRequests(String bucketName, int maxBatchSize) {
		if (maxBatchSize <= 0) {
			throw new IllegalArgumentException("maxBatchSize 必須大於 0");
		}
		return claimQueuedRequestsInternal(bucketName, maxBatchSize);
	}

	private List<QueuedRequestGottenResult> claimQueuedRequestsInternal(String bucketName, int effectiveMaxBatchSize) {
		if (bucketName == null || bucketName.isBlank()) {
			return Collections.emptyList();
		}

		// 1. 檢查目前可用 Token 數（嚴格分離：此處不順帶補水，補發專責交由 ProcessFlowJob）
		int availableTokens = tokenBucketManagerPort.getAvailableTokenCount(bucketName);
		if (availableTokens <= 0) {
			return Collections.emptyList();
		}

		// 2. 結合單輪批次上限計算實際撈取上限（effectiveMaxBatchSize <= 0 代表不額外設限）
		int pollLimit = effectiveMaxBatchSize > 0
				? Math.min(availableTokens, effectiveMaxBatchSize)
				: availableTokens;

		// 3. 依配額上限撈取待處理請求（FIFO）
		List<QueuedRequestGottenResult> candidates = requestQueueManagerPort.dequeueRequests(bucketName, pollLimit);
		if (candidates.isEmpty()) {
			return Collections.emptyList();
		}

		// 4. 原子批次扣減 Token，並嚴格依據「實際成功扣除數」裁切認領筆數（防即時流量併發搶走造成超額放行）
		int actualAcquired = tokenBucketManagerPort.acquireTokens(bucketName, candidates.size());
		if (actualAcquired <= 0) {
			log.info("[TokenBucketCommandService][CLAIM-CONTENDED] Token 已被即時流量或他節點消耗完畢，本輪不認領 bucketName={}, availableBefore={}, candidates={}",
					bucketName, availableTokens, candidates.size());
			return Collections.emptyList();
		}

		int claimCount = Math.min(actualAcquired, candidates.size());
		List<String> claimedIds = candidates.subList(0, claimCount).stream()
				.map(QueuedRequestGottenResult::uuid)
				.toList();

		List<QueuedRequestGottenResult> claimed = requestQueueManagerPort.markProcessing(claimedIds);
		log.info("[TokenBucketCommandService][CLAIM-OK] 已認領佇列請求並標記 PROCESSING bucketName={}, "
						+ "availableTokens={}, effectiveMaxBatchSize={}, pollLimit={}, candidates={}, actualAcquired={}, claimedCount={}",
				bucketName, availableTokens, effectiveMaxBatchSize, pollLimit, candidates.size(), actualAcquired, claimed.size());
		return claimed;
	}

	/**
	 * 標記單筆排隊請求已成功處理完成（{@code DONE}）。
	 *
	 * @param requestId 請求識別碼
	 */
	@Transactional
	public void markRequestDone(String requestId) {
		requestQueueManagerPort.markDone(requestId);
	}

	/**
	 * 標記單筆排隊請求處理失敗（達重試上限時由底層自動轉為 {@code DEAD} 隔離）。
	 *
	 * @param requestId    請求識別碼
	 * @param errorMessage 錯誤訊息
	 */
	@Transactional
	public void markRequestFailed(String requestId, String errorMessage) {
		requestQueueManagerPort.markError(requestId, errorMessage);
	}

	/**
	 * Queue-First 純入隊削峰入口：將多筆請求負載批次序列化並一次寫入 {@code queued_request}（使用預設重試次數）。
	 *
	 * <p>
	 * 本方法<strong>完全不觸碰 {@code token_bucket} 熱點列</strong>，特別適合保護外部 API 的高吞吐批次寫入情境，
	 * 後續統一由 Pull 消費排程依桶內現有 {@code tokenCount} 平穩消化。
	 * </p>
	 *
	 * @param bucketName 目標令牌桶名稱
	 * @param system     目標系統名稱（空白時沿用 {@code bucketName}）
	 * @param type       請求事件類型（空白時預設 {@code batch-enqueue}）
	 * @param payloads   欲批次入隊的請求負載清單
	 * @return 實際批次寫入佇列的筆數
	 */
	@Transactional
	public int enqueueRequestsBatch(String bucketName, String system, String type, List<?> payloads) {
		return enqueueRequestsBatch(bucketName, system, type, payloads, FlowControl.DEFAULT_MAX_RETRIES);
	}

	/**
	 * Queue-First 純入隊削峰入口：將多筆請求負載批次序列化並以單一交易 JDBC Batch 寫入 {@code queued_request}。
	 *
	 * <p>
	 * 本方法<strong>完全不觸碰 {@code token_bucket} 熱點列</strong>，可避免高併發下爭搶令牌桶行鎖而耗盡 DB 連線池。
	 * </p>
	 *
	 * @param bucketName 目標令牌桶名稱（不可空白）
	 * @param system     目標系統名稱（空白時沿用 {@code bucketName}）
	 * @param type       請求事件類型（空白時預設 {@code batch-enqueue}）
	 * @param payloads   欲批次入隊的請求負載清單（空清單直接回傳 {@code 0}）
	 * @param maxRetries 最大失敗重試次數（{@code <= 0} 時套用預設值 {@value FlowControl#DEFAULT_MAX_RETRIES}）
	 * @return 實際批次寫入佇列的筆數
	 * @throws IllegalArgumentException 當 {@code bucketName} 為空白時拋出
	 */
	@Transactional
	public int enqueueRequestsBatch(String bucketName, String system, String type, List<?> payloads, int maxRetries) {
		if (bucketName == null || bucketName.isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		if (payloads == null || payloads.isEmpty()) {
			return 0;
		}
		String trimmedBucket = bucketName.trim();
		List<CreateQueuedRequestCommand> commands = buildQueuedCommands(trimmedBucket, system, type, payloads, maxRetries);
		return requestQueueManagerPort.enqueueRequestsBatch(commands);
	}

	/**
	 * 程式化批次分流入口（Batch Acquire &amp; Enqueue，使用預設重試次數）：
	 * 先以 1 次原子批次預扣取得當下可用 Token，回傳可立即執行的子清單，其餘超額資料一次批次寫入佇列。
	 *
	 * @param bucketName 目標令牌桶名稱
	 * @param system     目標系統名稱（空白時沿用 {@code bucketName}）
	 * @param type       請求事件類型（空白時預設 {@code batch-enqueue}）
	 * @param payloads   待送出的請求負載清單
	 * @param <T>        負載型別
	 * @return 分流結果（含可立即執行的 {@code acquiredItems} 與已批次入隊筆數 {@code queuedCount}）
	 */
	@Transactional
	public <T> BatchFlowControlPartitionResult<T> acquireAndEnqueueBatch(
			String bucketName,
			String system,
			String type,
			List<T> payloads) {
		return acquireAndEnqueueBatch(bucketName, system, type, payloads, FlowControl.DEFAULT_MAX_RETRIES);
	}

	/**
	 * 程式化批次分流入口（Batch Acquire &amp; Enqueue）：
	 * 將「大量單筆 AOP 攔截」收斂為「1 次原子批次預扣 + 1 次 JDBC Batch 入隊」，大幅降低 DB 連線池與鎖爭搶壓力。
	 *
	 * <p>
	 * 呼叫端取得回傳的 {@link BatchFlowControlPartitionResult} 後，應於<strong>交易外</strong>針對
	 * {@code acquiredItems} 呼叫目標外部 API，避免外部網路等待期間佔用資料庫連線；若個別呼叫失敗可呼叫
	 * {@link #restoreBucketTokens(String, int)} 退還 Token。
	 * </p>
	 *
	 * @param bucketName 目標令牌桶名稱（不可空白）
	 * @param system     目標系統名稱（空白時沿用 {@code bucketName}）
	 * @param type       請求事件類型（空白時預設 {@code batch-enqueue}）
	 * @param payloads   待送出的請求負載清單
	 * @param maxRetries 超額入隊請求之最大失敗重試次數（{@code <= 0} 時套用預設值）
	 * @param <T>        負載型別
	 * @return 分流結果（當模組總開關關閉時全數透傳於 {@code acquiredItems} 且 {@code queuedCount = 0}）
	 * @throws IllegalArgumentException 當 {@code bucketName} 為空白時拋出
	 */
	@Transactional
	public <T> BatchFlowControlPartitionResult<T> acquireAndEnqueueBatch(
			String bucketName,
			String system,
			String type,
			List<T> payloads,
			int maxRetries) {
		if (bucketName == null || bucketName.isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		if (payloads == null || payloads.isEmpty()) {
			return new BatchFlowControlPartitionResult<>(Collections.emptyList(), 0);
		}
		if (!runtimeSettings.enabled()) {
			return new BatchFlowControlPartitionResult<>(List.copyOf(payloads), 0);
		}

		String trimmedBucket = bucketName.trim();
		int acquiredCount = tokenBucketManagerPort.acquireTokens(trimmedBucket, payloads.size());
		int safeAcquired = Math.max(0, Math.min(acquiredCount, payloads.size()));

		List<T> acquiredItems = safeAcquired == 0
				? Collections.emptyList()
				: List.copyOf(payloads.subList(0, safeAcquired));

		int queuedCount = 0;
		if (safeAcquired < payloads.size()) {
			List<T> overflowItems = payloads.subList(safeAcquired, payloads.size());
			List<CreateQueuedRequestCommand> commands = buildQueuedCommands(
					trimmedBucket, system, type, overflowItems, maxRetries);
			queuedCount = requestQueueManagerPort.enqueueRequestsBatch(commands);
		}

		log.debug("[TokenBucketCommandService] 批次分流完成 bucketName={}, total={}, acquired={}, queued={}",
				trimmedBucket, payloads.size(), acquiredItems.size(), queuedCount);
		return new BatchFlowControlPartitionResult<>(acquiredItems, queuedCount);
	}

	/**
	 * 退還指定數量的 Token 至目標令牌桶（供程式化批次呼叫外部 API 發生異常時回補配額，不異動補發時間且不超過容量上限）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param amount     欲回補的 Token 數量（須大於 0）
	 * @throws IllegalArgumentException 當 {@code bucketName} 為空白或 {@code amount <= 0} 時拋出
	 */
	@Transactional
	public void restoreBucketTokens(String bucketName, int amount) {
		if (bucketName == null || bucketName.isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		if (amount <= 0) {
			throw new IllegalArgumentException("回補數量 amount 必須大於 0");
		}
		tokenBucketManagerPort.restoreTokens(bucketName.trim(), amount);
	}

	private List<CreateQueuedRequestCommand> buildQueuedCommands(
			String bucketName,
			String system,
			String type,
			List<?> payloads,
			int maxRetries) {
		String resolvedSystem = (system == null || system.isBlank()) ? bucketName : system.trim();
		String resolvedType = (type == null || type.isBlank()) ? "batch-enqueue" : type.trim();
		int effectiveMaxRetries = maxRetries > 0 ? maxRetries : FlowControl.DEFAULT_MAX_RETRIES;

		List<CreateQueuedRequestCommand> commands = new ArrayList<>(payloads.size());
		for (Object payload : payloads) {
			String classType = payload == null ? Object.class.getName() : payload.getClass().getName();
			String content = payloadSerializerPort.serialize(payload);
			commands.add(CreateQueuedRequestCommand.builder()
					.bucketName(bucketName)
					.system(resolvedSystem)
					.type(resolvedType)
					.classType(classType)
					.content(content)
					.maxRetries(effectiveMaxRetries)
					.build());
		}
		return commands;
	}

	/**
	 * 於資料庫註冊建立新的令牌桶（排程註冊統一由 {@code flow_control_schedule} 表與 {@code ScheduleSyncJob} 管理）。
	 *
	 * @param command 建立令牌桶命令物件
	 * @return 建立完成的令牌桶狀態快照
	 * @throws IllegalArgumentException 當參數不合法或超過 {@code maxCapacityLimit} 安全護欄時拋出
	 */
	@Transactional
	public TokenBucketGottenResult createBucket(CreateTokenBucketCommand command) {
		if (command == null) {
			throw new IllegalArgumentException("建立命令不可為 null");
		}
		if (command.getBucketName() == null || command.getBucketName().isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		if (command.getCapacity() == null || command.getCapacity() <= 0) {
			throw new IllegalArgumentException("capacity 必須大於 0");
		}
		int maxCapacityLimit = runtimeSettings.maxCapacityLimit();
		if (maxCapacityLimit > 0 && command.getCapacity() > maxCapacityLimit) {
			throw new IllegalArgumentException(
					"capacity 不可超過安全上限 " + maxCapacityLimit + "，實際傳入值: " + command.getCapacity());
		}
		if (command.getRefillIntervalMinutes() == null || command.getRefillIntervalMinutes() <= 0) {
			throw new IllegalArgumentException("refillIntervalMinutes 必須大於 0");
		}
		if (command.getRefillAmount() == null || command.getRefillAmount() < 0) {
			throw new IllegalArgumentException("refillAmount 不可小於 0");
		}
		int initialTokens = command.getTokenCount() == null ? 0 : command.getTokenCount();
		if (initialTokens < 0 || initialTokens > command.getCapacity()) {
			throw new IllegalArgumentException("initialTokens 必須介於 0 與 capacity 之間");
		}

		String trimmedName = command.getBucketName().trim();
		String resolvedSystem = (command.getSystem() == null || command.getSystem().isBlank())
				? trimmedName
				: command.getSystem().trim();

		CreateTokenBucketCommand normalized = CreateTokenBucketCommand.builder()
				.bucketName(trimmedName)
				.system(resolvedSystem)
				.tokenCount(initialTokens)
				.capacity(command.getCapacity())
				.refillIntervalMinutes(command.getRefillIntervalMinutes())
				.refillAmount(command.getRefillAmount())
				.build();

		return tokenBucketManagerPort.createBucket(normalized);
	}

	/**
	 * 從資料庫移除指定令牌桶，並一併清理關聯的動態排程定義與本地 Quartz 排程。
	 *
	 * @param bucketName 令牌桶名稱
	 * @throws IllegalArgumentException     當 {@code bucketName} 為空白時拋出
	 * @throws TokenBucketNotFoundException 當目標令牌桶不存在時拋出
	 */
	@Transactional
	public void deleteBucket(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		String trimmedName = bucketName.trim();
		boolean deleted = tokenBucketManagerPort.deleteBucket(trimmedName);
		if (!deleted) {
			throw new TokenBucketNotFoundException(trimmedName);
		}
		flowScheduleManagerPort.deleteSchedulesByBucketName(trimmedName);
		Runnable cleanupSchedules = () -> {
			try {
				scheduleSynchronizerPortProvider.ifAvailable(ScheduleSynchronizerPort::syncManagedSchedules);
			} catch (Exception ex) {
				log.warn("[TokenBucketCommandService] 刪除桶後清理本地 Quartz 排程失敗（將由下一輪 ScheduleSyncJob 自動清理）bucketName={}",
						trimmedName, ex);
			}
		};
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					cleanupSchedules.run();
				}
			});
		} else {
			cleanupSchedules.run();
		}
	}

	/**
	 * 動態更新令牌桶執行期參數（容量上限、補發間隔分鐘數、每次補發量）。
	 *
	 * <p>
	 * 會依序驗證參數合法性與最大容量安全護欄（{@code maxCapacityLimit}），再委由底層以單一資料庫原子
	 * {@code UPDATE} 更新設定，避免干擾同時間併發執行中的 Token 扣減作業。
	 * </p>
	 *
	 * @param command 動態更新令牌桶參數命令物件
	 * @return 更新後的令牌桶狀態快照
	 * @throws IllegalArgumentException     當參數缺漏、數值不合法或超過安全護欄上限時拋出
	 * @throws TokenBucketNotFoundException 當目標令牌桶不存在時拋出
	 */
	@Transactional
	public TokenBucketGottenResult updateBucketConfig(UpdateTokenBucketConfigCommand command) {
		if (command == null) {
			throw new IllegalArgumentException("更新命令不可為 null");
		}
		if (command.getBucketName() == null || command.getBucketName().isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		if (command.getCapacity() == null || command.getCapacity() <= 0) {
			throw new IllegalArgumentException("capacity 必須大於 0");
		}
		int maxCapacityLimit = runtimeSettings.maxCapacityLimit();
		if (maxCapacityLimit > 0 && command.getCapacity() > maxCapacityLimit) {
			throw new IllegalArgumentException(
					"capacity 不可超過安全上限 " + maxCapacityLimit + "，實際傳入值: " + command.getCapacity());
		}
		if (command.getRefillIntervalMinutes() == null || command.getRefillIntervalMinutes() <= 0) {
			throw new IllegalArgumentException("refillIntervalMinutes 必須大於 0");
		}
		if (command.getRefillAmount() == null || command.getRefillAmount() < 0) {
			throw new IllegalArgumentException("refillAmount 不可小於 0");
		}

		String trimmedName = command.getBucketName().trim();
		UpdateTokenBucketConfigCommand normalized = UpdateTokenBucketConfigCommand.builder()
				.bucketName(trimmedName)
				.capacity(command.getCapacity())
				.refillIntervalMinutes(command.getRefillIntervalMinutes())
				.refillAmount(command.getRefillAmount())
				.clampCurrentTokens(command.isClampCurrentTokens())
				.resetRefillWindow(command.isResetRefillWindow())
				.build();

		return tokenBucketManagerPort.updateBucketConfig(normalized)
				.orElseThrow(() -> new TokenBucketNotFoundException(trimmedName));
	}

	/**
	 * 手動補充指定令牌桶的 Token 數量（不超過目前容量上限，並更新上次補發時間）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param amount     欲補充的 Token 數量（必須大於 0）
	 * @return 補發後的令牌桶狀態快照
	 * @throws IllegalArgumentException     當 {@code bucketName} 為空白或 {@code amount <= 0} 時拋出
	 * @throws TokenBucketNotFoundException 當目標令牌桶不存在時拋出
	 */
	@Transactional
	public TokenBucketGottenResult fillBucketTokens(String bucketName, int amount) {
		if (bucketName == null || bucketName.isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}
		if (amount <= 0) {
			throw new IllegalArgumentException("補充數量 amount 必須大於 0");
		}

		String trimmedName = bucketName.trim();
		tokenBucketManagerPort.findByBucketName(trimmedName)
				.orElseThrow(() -> new TokenBucketNotFoundException(trimmedName));

		tokenBucketManagerPort.fillTokens(trimmedName, amount);
		log.info("[TokenBucketCommandService] 已手動補充 Token bucketName={}, amount={}", trimmedName, amount);

		return tokenBucketManagerPort.findByBucketName(trimmedName)
				.orElseThrow(() -> new TokenBucketNotFoundException(trimmedName));
	}

	/**
	 * 手動清空指定令牌桶內所有 Token（緊急限流熔斷使用）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 清空後的令牌桶狀態快照
	 * @throws IllegalArgumentException     當 {@code bucketName} 為空白時拋出
	 * @throws TokenBucketNotFoundException 當目標令牌桶不存在時拋出
	 */
	@Transactional
	public TokenBucketGottenResult clearBucketTokens(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			throw new IllegalArgumentException("bucketName 不可為空白");
		}

		String trimmedName = bucketName.trim();
		tokenBucketManagerPort.findByBucketName(trimmedName)
				.orElseThrow(() -> new TokenBucketNotFoundException(trimmedName));

		tokenBucketManagerPort.clearTokens(trimmedName);
		return tokenBucketManagerPort.findByBucketName(trimmedName)
				.orElseThrow(() -> new TokenBucketNotFoundException(trimmedName));
	}

	/**
	 * 查詢所有已註冊的令牌桶名稱清單（依字母排序）。
	 *
	 * @return 令牌桶名稱清單
	 */
	@Transactional(readOnly = true)
	public List<String> listBucketNames() {
		return tokenBucketManagerPort.findAllBucketNames();
	}
}

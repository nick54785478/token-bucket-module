package com.example.demo.presentation.scheduler;

import java.time.Duration;
import java.util.UUID;

import org.quartz.DisallowConcurrentExecution;
import org.quartz.Job;
import org.quartz.JobDataMap;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.springframework.stereotype.Component;

import com.example.demo.application.port.out.DistributeLockManagerPort;
import com.example.demo.application.service.TokenBucketCommandService;
import com.example.demo.application.shared.vo.FlowControlRuntimeSettings;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 單一令牌桶專屬維護排程任務（Presentation Layer - Quartz Driving Adapter，Per-Bucket 獨立排程）
 *
 * <p>
 * 在六角形架構中扮演排程觸發入口，並採 Pull 消費模式分工：本任務僅專責基礎設施維護（回收超時
 * {@code PROCESSING} 請求與定時補發 Token），不直接執行宿主子專案的業務重送邏輯，使分散式鎖持有時間收斂在純 DB 短交易內。
 * </p>
 *
 * <p>
 * 每個令牌桶皆由 {@code ScheduleJobRegistrar} 註冊獨立的 Quartz {@code JobKey}（{@code process-flow-<bucketName>}）
 * 與 {@code Trigger}：
 * </p>
 * <ul>
 * <li>透過 {@code JobDataMap} 傳入專屬 {@code bucketName}，僅維護單一令牌桶，達成桶間故障隔離與獨立節奏。</li>
 * <li>搭配 {@link DisallowConcurrentExecution} 確保同節點上同一令牌桶不重疊執行，不同令牌桶之間可完全並行互不阻塞。</li>
 * <li>跨節點互斥則透過 {@link DistributeLockManagerPort} 資料庫分散式鎖保護，避免多實例重複補發。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@DisallowConcurrentExecution
public class ProcessFlowJob implements Job {

	/** Quartz {@link JobDataMap} 中存放目標令牌桶名稱的鍵值 */
	public static final String JOB_DATA_BUCKET_NAME = "bucketName";

	/** 分散式鎖管理 Outbound Port，用於多節點間針對單一令牌桶的互斥搶鎖與釋放 */
	private final DistributeLockManagerPort distributeLockManagerPort;

	/** 令牌桶命令調度服務，負責在短交易內執行超時請求回收與定時補發 Token */
	private final TokenBucketCommandService tokenBucketCommandService;

	/** 流量控制執行期設定載體，提供模組啟用狀態與分散式鎖 TTL 配置 */
	private final FlowControlRuntimeSettings runtimeSettings;

	/**
	 * Quartz 排程觸發入口：檢查模組啟用狀態後，從 {@link JobDataMap} 讀取本排程專屬的 {@code bucketName} 並執行單桶維護。
	 *
	 * @param context Quartz 任務執行上下文（內含合併後的 {@link JobDataMap} 與 {@code JobDetail}）
	 * @throws JobExecutionException Quartz 介面宣告之排程執行例外
	 */
	@Override
	public void execute(JobExecutionContext context) throws JobExecutionException {
		// 若模組總開關已關閉，直接略過本輪維護
		if (!runtimeSettings.enabled()) {
			return;
		}

		// 讀取該 JobDetail 綁定的專屬令牌桶名稱（Per-Bucket 隔離依據）
		JobDataMap dataMap = context.getMergedJobDataMap();
		String bucketName = dataMap == null ? null : dataMap.getString(JOB_DATA_BUCKET_NAME);
		if (bucketName == null || bucketName.isBlank()) {
			log.warn("[ProcessFlowJob] JobDataMap 缺少 {}，略過執行 jobKey={}",
					JOB_DATA_BUCKET_NAME, context.getJobDetail().getKey());
			return;
		}

		log.info("[ProcessFlowJob][TRIGGER] 開始單桶維護排程 jobKey={}, bucketName={}, fireTime={}",
				context.getJobDetail().getKey(), bucketName, context.getFireTime());
		maintainBucket(bucketName);
	}

	/**
	 * 在分散式鎖保護下對指定單一令牌桶執行「超時 {@code PROCESSING} 請求回收 + 定時補發 Token」。
	 *
	 * <p>
	 * 每次呼叫皆產生唯一的 {@code ownerId}，確保 {@code finally} 釋放鎖時僅會刪除本次執行所持有的鎖，
	 * 不會誤刪其他節點在鎖過期後搶佔的新鎖。
	 * </p>
	 *
	 * @param bucketName 目標令牌桶名稱（為空或空白時直接回傳 {@code false}）
	 * @return 成功取得分散式鎖並完成維護回傳 {@code true}；未取得鎖或名稱無效回傳 {@code false}
	 */
	public boolean maintainBucket(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			return false;
		}

		// 為本次執行產生唯一持有者識別碼，防止誤釋放其他節點持有的鎖
		String ownerId = UUID.randomUUID().toString();
		// 保護性下限：確保分散式鎖 TTL 至少為 1 秒
		Duration lockTtl = Duration.ofSeconds(Math.max(1L, runtimeSettings.lockTtlSeconds()));

		boolean locked = acquireDistributedLockSafely(bucketName, ownerId, lockTtl);
		if (!locked) {
			log.info("[ProcessFlowJob][LOCK-SKIP] 未取得分散式鎖（他節點維護中），跳過本輪 bucketName={}, ownerId={}",
					bucketName, ownerId);
			return false;
		}

		log.info("[ProcessFlowJob][LOCK-OK] 已取得分散式鎖，開始執行維護 bucketName={}, ownerId={}, lockTtlSeconds={}",
				bucketName, ownerId, lockTtl.toSeconds());
		try {
			// 於鎖內執行純 DB 短交易維護（回收卡死請求 + 依間隔原子補發 Token）
			tokenBucketCommandService.maintainBucket(bucketName);
			return true;
		} finally {
			// 確保不論維護是否成功皆立即釋放鎖（僅刪除符合 ownerId 之紀錄）
			distributeLockManagerPort.releaseLock(bucketName, ownerId);
			log.debug("[ProcessFlowJob][LOCK-RELEASE] 已釋放分散式鎖 bucketName={}, ownerId={}", bucketName, ownerId);
		}
	}

	/**
	 * 安全嘗試取得分散式鎖，擷取底層非預期異常並轉為 {@code false}，避免單次搶鎖異常中斷 Quartz 排程調度。
	 *
	 * @param lockName 鎖名稱（對應目標令牌桶名稱）
	 * @param ownerId  本次執行的唯一持有者識別碼
	 * @param ttl      鎖存活時間
	 * @return 成功取得鎖回傳 {@code true}，搶鎖失敗或發生異常回傳 {@code false}
	 */
	private boolean acquireDistributedLockSafely(String lockName, String ownerId, Duration ttl) {
		try {
			return distributeLockManagerPort.acquireLock(lockName, ownerId, ttl);
		} catch (Exception ex) {
			log.warn("[ProcessFlowJob] 取得分散式鎖發生異常 bucketName={}", lockName, ex);
			return false;
		}
	}

}

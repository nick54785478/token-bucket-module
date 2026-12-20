package com.example.demo.config.registration;

import com.example.demo.application.port.out.ScheduleSynchronizerPort;
import com.example.demo.config.properties.FlowControlProperties;
import com.example.demo.infrastructure.quartz.factory.JobConfigurationFactory;
import com.example.demo.infrastructure.quartz.listener.GlobalScheduleJobListener;
import com.example.demo.presentation.scheduler.CleanExpiredLocksJob;
import com.example.demo.presentation.scheduler.ScheduleSyncJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.impl.matchers.EverythingMatcher;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Quartz 系統排程與全域監聽器啟動註冊器（Configuration Layer）
 *
 * <p>
 * 僅在 {@code flow-control.schedule.enabled=true}（預設）時由 Spring 載入執行。
 * 作為最外層 Configuration Layer 的排程組裝入口，職責收斂為以下三項系統級初始化作業：
 * </p>
 * <ol>
 * <li>向 Quartz {@link Scheduler} 掛載 {@link GlobalScheduleJobListener}，統一記錄所有排程的執行開始、完成與例外日誌。</li>
 * <li>於系統群組 {@value #FLOW_CONTROL_GROUP} 註冊全域唯一的 {@link CleanExpiredLocksJob}，定期清理過期的分散式鎖紀錄。</li>
 * <li>當 {@code flow-control.schedule.sync-enabled=true}（預設）時，於系統群組註冊固定巡檢排程
 * {@link ScheduleSyncJob}，並於啟動就緒當下立即依資料庫 {@code flow_control_schedule} 表執行一次初始對齊。</li>
 * </ol>
 *
 * <p>
 * <strong>為何使用 {@link ApplicationReadyEvent} 而非 {@code @PostConstruct}</strong>：
 * 確保 DataSource、JPA Schema 驗證與 {@code spring.sql.init}（例如本機 H2 示範 init SQL）皆已完整執行完畢後，
 * 才觸發首次 {@link ScheduleSynchronizerPort#syncManagedSchedules()}，避免開機時讀到尚未初始化完成的排程資料表。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "flow-control.schedule", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ScheduleJobRegistrar {

    /**
     * 流量控制模組系統固定排程專屬的 Quartz 群組名稱（與資料庫受管群組 {@code flow-control-managed} 嚴格隔離）
     */
    public static final String FLOW_CONTROL_GROUP = "flow-control";

    /**
     * 單桶維護排程的標準 Job 名稱前綴（格式：{@code process-flow-<bucketName>}）
     */
    public static final String PROCESS_FLOW_JOB_PREFIX = "process-flow-";

    /**
     * 資料庫動態排程差異同步巡檢任務名稱
     */
    public static final String SCHEDULE_SYNC_JOB_NAME = "schedule-sync";

    /**
     * Quartz 核心排程器，用於掛載全域監聽器與管理系統排程
     */
    private final Scheduler scheduler;

    /**
     * 排程註冊輔助工廠，統一封裝 JobDetail、CronTrigger 與 Misfire（DoNothing）建立規則
     */
    private final JobConfigurationFactory jobConfigurationFactory;

    /**
     * 全域排程生命週期監聽器，負責觀測所有 Job 執行耗時與異常狀態
     */
    private final GlobalScheduleJobListener globalScheduleJobListener;

    /**
     * 資料庫動態排程同步 Port，啟動就緒時觸發首次受管群組對齊
     */
    private final ScheduleSynchronizerPort scheduleSynchronizerPort;

    /**
     * 流量控制模組外部化設定（包含排程開關、Cron 表達式與覆寫策略）
     */
    private final FlowControlProperties properties;

    /**
     * 應用程式完全就緒後之啟動入口方法。
     *
     * <p>
     * 依序完成監聽器掛載、過期分散式鎖清理排程註冊，以及動態排程差異同步排程註冊與首次立即對齊，
     * 讓節點上線後不須等待第一個巡檢週期即可開始服務既有的動態限流排程。
     * </p>
     */
    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        this.registerJobListeners();
        this.registerCleanExpiredLocksJob();
        this.registerAndRunScheduleSyncJob();
    }

    /**
     * 組合指定令牌桶專屬維護排程的標準 Job 名稱。
     *
     * @param bucketName 令牌桶唯一名稱
     * @return 維護排程 Job 名稱（格式：{@code process-flow-<bucketName>}）
     */
    public static String buildBucketJobName(String bucketName) {
        return PROCESS_FLOW_JOB_PREFIX + bucketName;
    }

    /**
     * 向 Quartz 排程器註冊全域 {@link GlobalScheduleJobListener}（監聽範圍：{@link EverythingMatcher#allJobs()}）。
     *
     * <p>
     * 若監聽器掛載失敗僅記錄錯誤日誌而不阻斷系統啟動，避免非核心觀測功能影響限流主流程。
     * </p>
     */
    private void registerJobListeners() {
        try {
            scheduler.getListenerManager().addJobListener(globalScheduleJobListener, EverythingMatcher.allJobs());
            log.info("[Quartz] 已註冊全域排程監聽器 {}", globalScheduleJobListener.getName());
        } catch (SchedulerException e) {
            log.error("[Quartz] 註冊全域排程監聽器失敗", e);
        }
    }

    /**
     * 註冊系統層級的過期分散式鎖清理排程 {@link CleanExpiredLocksJob}。
     *
     * <p>
     * 歸屬於系統群組 {@value #FLOW_CONTROL_GROUP}，不受資料庫動態排程孤兒清理機制影響；
     * 執行週期與是否覆蓋既有 Job 由 {@code flow-control.schedule.clean-locks-cron} 與
     * {@code flow-control.schedule.overwrite-existing-jobs} 控制。
     * </p>
     */
    private void registerCleanExpiredLocksJob() {
        FlowControlProperties.ScheduleProperties scheduleProps = properties.getSchedule();
        jobConfigurationFactory.registerSchedule(CleanExpiredLocksJob.class, "clean-expired-locks", FLOW_CONTROL_GROUP, "clean-expired-locks-trigger", scheduleProps.getCleanLocksCron(), scheduleProps.isOverwriteExistingJobs());
    }

    /**
     * 註冊資料庫動態排程差異同步巡檢任務 {@link ScheduleSyncJob}，並於啟動當下立即執行一次初始對齊。
     *
     * <p>
     * 當 {@code flow-control.schedule.sync-enabled=false} 時會跳過註冊與初始同步（適用於僅需純手動控制或關閉動態同步的環境）；
     * 啟用時該任務歸屬於系統群組 {@value #FLOW_CONTROL_GROUP}，且於多節點環境下刻意不加分散式鎖，
     * 確保每個節點的本地 Quartz 皆能獨立對齊資料庫狀態。
     * </p>
     */
    private void registerAndRunScheduleSyncJob() {
        FlowControlProperties.ScheduleProperties scheduleProps = properties.getSchedule();
        if (!scheduleProps.isSyncEnabled()) {
            log.info("[Quartz] 資料庫動態排程同步巡檢已關閉（flow-control.schedule.sync-enabled=false）");
            return;
        }

        // 1. 註冊週期性差異同步排程（歸屬系統群組，避免被自身的受管孤兒清理邏輯誤刪）
        jobConfigurationFactory.registerSchedule(ScheduleSyncJob.class, SCHEDULE_SYNC_JOB_NAME, FLOW_CONTROL_GROUP, SCHEDULE_SYNC_JOB_NAME + "-trigger", scheduleProps.getSyncCron(), scheduleProps.isOverwriteExistingJobs());

        // 2. 啟動就緒當下立即對齊一次，縮短冷啟動到排程生效的空窗期
        scheduleSynchronizerPort.syncManagedSchedules();
    }
}

package com.example.demo.config.registration;

import com.example.demo.application.port.out.FlowScheduleManagerPort;
import com.example.demo.application.port.out.ScheduleSynchronizerPort;
import com.example.demo.application.shared.vo.FlowControlRuntimeSettings;
import com.example.demo.application.shared.dto.schedule.FlowScheduleGottenResult;
import com.example.demo.application.shared.vo.FlowScheduleJobType;
import com.example.demo.application.shared.dto.schedule.FlowScheduleSyncSummaryResult;
import com.example.demo.infrastructure.quartz.factory.JobConfigurationFactory;
import com.example.demo.presentation.scheduler.ProcessFlowJob;
import com.example.demo.presentation.scheduler.PullConsumerJob;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.quartz.CronExpression;
import org.quartz.CronScheduleBuilder;
import org.quartz.CronTrigger;
import org.quartz.Job;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.quartz.impl.matchers.GroupMatcher;
import org.springframework.stereotype.Component;

import java.text.ParseException;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 資料庫動態排程與本地 Quartz 差異對齊同步器（Configuration Layer）
 *
 * <p>
 * 實作應用層 Outbound Port {@link ScheduleSynchronizerPort}，扮演資料庫 {@code flow_control_schedule} 表
 * 與本節點本地 Quartz 受管群組（{@value #MANAGED_SCHEDULE_GROUP}）之間的最終一致性對齊核心。
 * 由於各服務節點採用獨立記憶體型 {@code RAMJobStore}，每個節點會透過定時 {@code ScheduleSyncJob} 或
 * 管理 API 的交易 {@code afterCommit} 回呼各自執行本同步器（無須跨節點分散式鎖）。
 * </p>
 *
 * <p>核心防禦與架構保證：</p>
 * <ul>
 * <li><strong>嚴格 Diff-Only 冪等比對</strong>：僅在排程新增、JobDetail 異動、Cron 異動、停用或刪除時才操作 Quartz；
 * 設定完全一致時直接略過，絕不每輪暴力刪建，避免打斷進行中任務或重置觸發排期。</li>
 * <li><strong>群組隔離保護</strong>：所有增刪改查嚴格限定於 {@value #MANAGED_SCHEDULE_GROUP} 群組，
 * 絕不觸碰系統群組 {@code flow-control}（如 {@code clean-expired-locks}、{@code schedule-sync}）或宿主專案既有排程。</li>
 * <li><strong>單筆異常隔離與舊任務保護</strong>：每筆 DB 紀錄各自 {@code try-catch} 並受任務類型白名單與 Cron 最低間隔護欄檢查；
 * 若某筆既有排程因人為誤改 DB 導致驗證失敗，將納入 {@code protectedFailedJobNames} 防止後續孤兒清理流程誤刪原運行中任務。</li>
 * <li><strong>本機執行緒互斥</strong>：{@link #syncManagedSchedules()} 加上 {@code synchronized}，
 * 防止管理 API 即時觸發與週期性 {@code ScheduleSyncJob} 同時異動同一個本地 {@link Scheduler} 造成競態錯誤。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FlowScheduleSynchronizer implements ScheduleSynchronizerPort {

    /**
     * 專供 {@code flow_control_schedule} 表動態管理的 Quartz Job / Trigger 群組名稱
     */
    public static final String MANAGED_SCHEDULE_GROUP = "flow-control-managed";

    /**
     * 估算 Cron 最短觸發間隔時連續取樣的未來觸發次數（多次取樣可抓出不規則 Cron，例如 {@code 0,5 * * * * ?}）
     */
    private static final int CRON_SAMPLE_ITERATIONS = 5;

    /**
     * 本地 Quartz 排程器，用於查詢、更新、重新排程與刪除受管群組任務
     */
    private final Scheduler scheduler;

    /**
     * Quartz 任務註冊工廠，統一套用 {@code MISFIRE_INSTRUCTION_DO_NOTHING} 與 JobDataMap 裝配
     */
    private final JobConfigurationFactory jobConfigurationFactory;

    /**
     * 動態排程持久化查詢 Port，負責讀取資料庫 {@code flow_control_schedule} 完整快照
     */
    private final FlowScheduleManagerPort flowScheduleManagerPort;

    /**
     * 模組執行期參數快照，提供 {@code minScheduleIntervalSeconds} 等安全護欄門檻
     */
    private final FlowControlRuntimeSettings runtimeSettings;

    /**
     * Spring 容器中所有實作 {@link PullConsumerJob} 的白名單消費排程清單（依 {@code getHandlerKey()} 映射）
     */
    private final List<PullConsumerJob> pullConsumerJobs;

    /**
     * 執行一輪「資料庫 {@code flow_control_schedule} → 本地 Quartz 受管群組」的 Diff-Only 差異同步。
     *
     * <p>執行流程依序分為六個階段：</p>
     * <ol>
     * <li>處理 {@code enabled=false} 停用排程：若本地存在則刪除，否則計為 {@code skipped}。</li>
     * <li>驗證 Cron 語法與最低觸發間隔安全護欄（防止直接手改 DB 注入高頻或無效 Cron）。</li>
     * <li>依 {@link FlowScheduleJobType} 與白名單 {@code handlerKey} 解析目標 {@link Job} 類別（杜絕任意類名反射）。</li>
     * <li>若本地 Quartz 尚無對應 {@link JobKey}，執行初次註冊。</li>
     * <li>若本地已存在，執行 Diff-Only 比對：目標類別或 {@code bucketName} 異動時重註冊；僅 Cron 或 Misfire 策略異動時呼叫
     * {@link Scheduler#rescheduleJob} 原地平滑更新 Trigger；完全一致則略過。</li>
     * <li>掃描本地受管群組快照，清除「已不在 DB 啟用清單且未處於失敗保護名單」的孤兒排程。</li>
     * </ol>
     *
     * @return 本輪差異同步統計摘要（包含新增、重排、移除、略過與失敗筆數）
     */
    @Override
    public synchronized FlowScheduleSyncSummaryResult syncManagedSchedules() {
        // 讀取資料庫全量定義與本機受管群組現況快照，作為本輪差異比對基準
        List<FlowScheduleGottenResult> dbSchedules = flowScheduleManagerPort.findAllSchedules();
        Set<JobKey> existingManagedKeys = listManagedJobKeys();

        // 記錄本輪合法且啟用中的排程名稱，用於最後階段識別已從 DB 刪除的孤兒排程
        Set<String> activeDbJobNames = new HashSet<>();
        // 記錄本輪檢核或同步失敗的排程名稱，保護既有本地排程不被孤兒清理誤刪
        Set<String> protectedFailedJobNames = new HashSet<>();

        int registered = 0;
        int rescheduled = 0;
        int removed = 0;
        int skipped = 0;
        int failed = 0;

        for (FlowScheduleGottenResult schedule : dbSchedules) {
            SyncOutcome outcome = syncSingleSchedule(schedule, activeDbJobNames, protectedFailedJobNames);
            switch (outcome) {
                case REGISTERED -> registered++;
                case RESCHEDULED -> rescheduled++;
                case REMOVED -> removed++;
                case SKIPPED -> skipped++;
                case FAILED -> failed++;
            }
        }

        // 6. 清理「本地受管群組存在但 DB 已刪除（或非啟用）」的孤兒排程；失敗保護清單不予誤刪
        for (JobKey existingKey : existingManagedKeys) {
            String name = existingKey.getName();
            if (activeDbJobNames.contains(name) || protectedFailedJobNames.contains(name)) {
                continue;
            }
            try {
                if (scheduler.checkExists(existingKey)) {
                    scheduler.deleteJob(existingKey);
                    removed++;
                    log.info("[ScheduleSync] 已清理資料庫不存在的孤兒排程 jobKey={}", existingKey);
                }
            } catch (Exception ex) {
                failed++;
                log.error("[ScheduleSync] 清理孤兒排程失敗 jobKey={}", existingKey, ex);
            }
        }

        FlowScheduleSyncSummaryResult summary = new FlowScheduleSyncSummaryResult(
                registered, rescheduled, removed, skipped, failed);

        // 僅在實際有變動或失敗時輸出 INFO 日誌，無差異巡檢降級為 DEBUG 以避免洗版
        if (registered > 0 || rescheduled > 0 || removed > 0 || failed > 0) {
            log.info("[ScheduleSync] 動態排程差異對齊完成: registered={}, rescheduled={}, removed={}, skipped={}, failed={}",
                    registered, rescheduled, removed, skipped, failed);
        } else {
            log.debug("[ScheduleSync] 動態排程完全一致（無差異）: skipped={}", skipped);
        }
        return summary;
    }

    /**
     * 單筆動態排程同步執行單元（具備單筆異常隔離與提早返回結構，避免迴圈內堆疊多處 {@code continue}）。
     *
     * @param schedule                單筆資料庫排程定義
     * @param activeDbJobNames        本輪合法且啟用中的排程名稱集合（供孤兒清理比對）
     * @param protectedFailedJobNames 本輪失敗之排程名稱保護集合（防孤兒清理誤刪）
     * @return 單筆排程的同步結果分類
     */
    private SyncOutcome syncSingleSchedule(
            FlowScheduleGottenResult schedule,
            Set<String> activeDbJobNames,
            Set<String> protectedFailedJobNames) {
        String jobName = schedule.jobName();
        JobKey jobKey = JobKey.jobKey(jobName, MANAGED_SCHEDULE_GROUP);
        TriggerKey triggerKey = TriggerKey.triggerKey(buildTriggerName(jobName), MANAGED_SCHEDULE_GROUP);

        try {
            // 1. 停用狀態：若本地存在則立即移除停跑，否則略過不異動
            if (!schedule.enabled()) {
                return removeDisabledSchedule(jobKey);
            }

            // 2. 檢核 Cron 合法性與最低間隔護欄（避免 DB 手改壞資料中斷整輪同步或打爆 DB）
            if (!passesCronGuardrails(schedule)) {
                protectedFailedJobNames.add(jobName);
                return SyncOutcome.FAILED;
            }

            // 3. 白名單映射具體 Job 類別（嚴禁任意類名反射載入）
            Class<? extends Job> targetJobClass = resolveJobClass(schedule.jobType(), schedule.handlerKey());
            if (targetJobClass == null) {
                protectedFailedJobNames.add(jobName);
                log.error("[ScheduleSync] 不支援的排程類型或找不到對應白名單 handlerKey，jobName={}, jobType={}, handlerKey={}",
                        jobName, schedule.jobType(), schedule.handlerKey());
                return SyncOutcome.FAILED;
            }

            activeDbJobNames.add(jobName);
            // 將綁定的 bucketName 注入 JobDataMap，讓 ProcessFlowJob 與 PullConsumerJob 皆能動態鎖定目標桶
            Map<String, Object> expectedJobData = Map.of(
                    ProcessFlowJob.JOB_DATA_BUCKET_NAME, schedule.bucketName());

            // 4. 本地尚未存在 -> 初次註冊 JobDetail 與 CronTrigger
            if (!scheduler.checkExists(jobKey)) {
                jobConfigurationFactory.registerSchedule(
                        targetJobClass,
                        jobName,
                        MANAGED_SCHEDULE_GROUP,
                        triggerKey.getName(),
                        schedule.cronExpression(),
                        false,
                        expectedJobData);
                return SyncOutcome.REGISTERED;
            }

            // 5. 本地已存在 -> 嚴格 Diff-Only 比對與原地平滑更新
            return reconcileExistingSchedule(schedule, jobKey, triggerKey, targetJobClass, expectedJobData);
        } catch (Exception ex) {
            // 單筆異常隔離：記錄失敗並加入保護清單，確保其他合法排程仍可完成對齊
            protectedFailedJobNames.add(jobName);
            log.error("[ScheduleSync] 單筆排程同步發生異常（已隔離不影響其他排程）jobName={}", jobName, ex);
            return SyncOutcome.FAILED;
        }
    }

    /**
     * 處理已停用排程：若本地 Quartz 存在則刪除，否則略過。
     *
     * @param jobKey 目標受管排程 {@link JobKey}
     * @return {@link SyncOutcome#REMOVED} 或 {@link SyncOutcome#SKIPPED}
     * @throws SchedulerException Quartz 操作失敗時拋出
     */
    private SyncOutcome removeDisabledSchedule(JobKey jobKey) throws SchedulerException {
        if (scheduler.checkExists(jobKey)) {
            scheduler.deleteJob(jobKey);
            log.info("[ScheduleSync] 排程已停用，已自本地 Quartz 移除 jobKey={}", jobKey);
            return SyncOutcome.REMOVED;
        }
        return SyncOutcome.SKIPPED;
    }

    /**
     * 驗證排程定義的 Cron 語法合法性與最低觸發間隔安全護欄。
     *
     * @param schedule 待驗證之排程定義
     * @return {@code true} 表示通過全部護欄；否則記錄錯誤日誌並回傳 {@code false}
     */
    private boolean passesCronGuardrails(FlowScheduleGottenResult schedule) {
        String jobName = schedule.jobName();
        String cronExpression = schedule.cronExpression();
        if (!isValidCronExpression(cronExpression)) {
            log.error("[ScheduleSync] 略過非法 Cron 排程定義 jobName={}, cron={}", jobName, cronExpression);
            return false;
        }
        int minIntervalSeconds = runtimeSettings.minScheduleIntervalSeconds();
        if (minIntervalSeconds > 0 && estimateMinIntervalSeconds(cronExpression) < minIntervalSeconds) {
            log.error("[ScheduleSync] 略過低於安全間隔護欄（{}s）之高頻排程 jobName={}, cron={}",
                    minIntervalSeconds, jobName, cronExpression);
            return false;
        }
        return true;
    }

    /**
     * 對本地已存在的受管排程執行嚴格 Diff-Only 比對：
     * 目標類別或 {@code bucketName} 異動時重註冊；僅 Cron 或 Misfire 策略異動時平滑 {@code rescheduleJob}；完全一致則略過。
     *
     * @param schedule        資料庫排程定義
     * @param jobKey          本地受管 {@link JobKey}
     * @param triggerKey      本地受管 {@link TriggerKey}
     * @param targetJobClass  白名單解析後之目標 {@link Job} 類別
     * @param expectedJobData 預期注入的 {@code JobDataMap} 內容
     * @return {@link SyncOutcome#RESCHEDULED} 或 {@link SyncOutcome#SKIPPED}
     * @throws SchedulerException Quartz 操作失敗時拋出
     */
    private SyncOutcome reconcileExistingSchedule(
            FlowScheduleGottenResult schedule,
            JobKey jobKey,
            TriggerKey triggerKey,
            Class<? extends Job> targetJobClass,
            Map<String, Object> expectedJobData) throws SchedulerException {
        JobDetail existingDetail = scheduler.getJobDetail(jobKey);
        Trigger existingTrigger = scheduler.getTrigger(triggerKey);

        boolean detailChanged = existingDetail == null
                || !targetJobClass.equals(existingDetail.getJobClass())
                || !Objects.equals(
                schedule.bucketName(),
                existingDetail.getJobDataMap().getString(ProcessFlowJob.JOB_DATA_BUCKET_NAME));

        // 若執行類別或綁定令牌桶改變，必須重建 JobDetail（傳入 overwrite=true）
        if (detailChanged) {
            jobConfigurationFactory.registerSchedule(
                    targetJobClass,
                    schedule.jobName(),
                    MANAGED_SCHEDULE_GROUP,
                    triggerKey.getName(),
                    schedule.cronExpression(),
                    true,
                    expectedJobData);
            log.info("[ScheduleSync] 偵測到 JobDetail 目標異動，已重新註冊 jobKey={}, bucket={}",
                    jobKey, schedule.bucketName());
            return SyncOutcome.RESCHEDULED;
        }

        // 若 Cron 與 Misfire 策略皆未變動，直接略過維持原排程節奏
        String trimmedCron = schedule.cronExpression().trim();
        if (existingTrigger instanceof CronTrigger cronTrigger
                && trimmedCron.equals(cronTrigger.getCronExpression())
                && cronTrigger.getMisfireInstruction() == CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING) {
            return SyncOutcome.SKIPPED;
        }

        // 僅 Cron 或 Misfire 策略異動：呼叫 rescheduleJob 原地平滑替換 Trigger（保留既有 JobDetail）
        CronTrigger updatedTrigger = TriggerBuilder.newTrigger()
                .forJob(jobKey)
                .withIdentity(triggerKey)
                .startNow()
                .withSchedule(CronScheduleBuilder.cronSchedule(trimmedCron)
                        .withMisfireHandlingInstructionDoNothing())
                .build();
        scheduler.rescheduleJob(triggerKey, updatedTrigger);
        log.info("[ScheduleSync] 已原地平滑更新排程 Cron jobKey={}, newCron={}", jobKey, trimmedCron);
        return SyncOutcome.RESCHEDULED;
    }

    /**
     * 單筆排程差異同步結果分類
     */
    private enum SyncOutcome {
        REGISTERED,
        RESCHEDULED,
        REMOVED,
        SKIPPED,
        FAILED
    }

    /**
     * 驗證傳入字串是否為合法的 Quartz 6／7 欄 Cron 表達式。
     *
     * @param cronExpression 待檢核之 Cron 表達式
     * @return {@code true} 表示非空白且符合 Quartz {@link CronExpression} 語法；否則為 {@code false}
     */
    @Override
    public boolean isValidCronExpression(String cronExpression) {
        if (cronExpression == null || cronExpression.isBlank()) {
            return false;
        }
        return CronExpression.isValidExpression(cronExpression.trim());
    }

    /**
     * 透過連續取樣未來 {@value #CRON_SAMPLE_ITERATIONS} 個觸發時間點，估算 Cron 表達式的最短相鄰觸發間隔（秒）。
     *
     * <p>
     * 用於對比 {@code flow-control.schedule.min-schedule-interval-seconds} 安全護欄，
     * 防止誤設每秒觸發或密集不規則 Cron（例如 {@code 0,2 * * * * ?}）造成資料庫鎖競爭與連線耗盡。
     * </p>
     *
     * @param cronExpression 合法的 Quartz Cron 表達式
     * @return 相鄰觸發時間點之最小間隔秒數；若無後續觸發時間（例如已過期年份）則回傳 {@link Long#MAX_VALUE}
     * @throws IllegalArgumentException 當 {@code cronExpression} 為空白或語法無效時拋出
     */
    @Override
    public long estimateMinIntervalSeconds(String cronExpression) {
        if (!isValidCronExpression(cronExpression)) {
            throw new IllegalArgumentException("無效的 Quartz Cron 表達式: " + cronExpression);
        }
        try {
            CronExpression cron = new CronExpression(cronExpression.trim());
            Date first = cron.getNextValidTimeAfter(new Date());
            if (first == null) {
                return Long.MAX_VALUE;
            }
            long minSeconds = Long.MAX_VALUE;
            Date current = first;
            for (int i = 0; i < CRON_SAMPLE_ITERATIONS; i++) {
                Date next = cron.getNextValidTimeAfter(current);
                if (next == null) {
                    break;
                }
                long diffSeconds = (next.getTime() - current.getTime()) / 1000L;
                if (diffSeconds < minSeconds) {
                    minSeconds = diffSeconds;
                }
                current = next;
            }
            return minSeconds;
        } catch (ParseException ex) {
            throw new IllegalArgumentException("無效的 Quartz Cron 表達式: " + cronExpression, ex);
        }
    }

    /**
     * 組合受管排程對應的標準 Trigger 名稱。
     *
     * @param jobName 排程唯一名稱
     * @return Trigger 名稱（格式：{@code <jobName>-trigger}）
     */
    public static String buildTriggerName(String jobName) {
        return jobName + "-trigger";
    }

    /**
     * 依據任務類型白名單與 {@code handlerKey} 解析實際執行的 Quartz {@link Job} 類別。
     *
     * <p>
     * 透過顯式列舉與 Spring Bean 白名單進行映射，避免從資料庫直接以 {@code Class.forName} 載入任意類別造成資安風險。
     * </p>
     *
     * @param jobType    資料庫定義之任務類型列舉
     * @param handlerKey Pull 消費排程白名單鍵值（僅 {@link FlowScheduleJobType#PULL_CONSUMER} 需要）
     * @return 對應之 {@link Job} 類別；若類型不支援或查無白名單實作則回傳 {@code null}
     */
    private Class<? extends Job> resolveJobClass(FlowScheduleJobType jobType, String handlerKey) {
        if (jobType == null) {
            return null;
        }
        return switch (jobType) {
            case BUCKET_MAINTAIN -> ProcessFlowJob.class;
            case PULL_CONSUMER -> resolvePullConsumerJobClass(handlerKey);
        };
    }

    /**
     * 由 Spring 注入的 {@link PullConsumerJob} 白名單集合中，依 {@code handlerKey} 精準查找對應的消費排程類別。
     *
     * @param handlerKey 排程定義之白名單鍵值
     * @return 符合鍵值的 {@link PullConsumerJob} 實作類別；若鍵值空白或查無對應 Bean 則回傳 {@code null}
     */
    private Class<? extends Job> resolvePullConsumerJobClass(String handlerKey) {
        if (handlerKey == null || handlerKey.isBlank() || pullConsumerJobs == null) {
            return null;
        }
        String trimmedKey = handlerKey.trim();
        for (PullConsumerJob job : pullConsumerJobs) {
            if (trimmedKey.equals(job.getHandlerKey())) {
                return job.getClass();
            }
        }
        return null;
    }

    /**
     * 查詢目前本地 Quartz 排程器中，所有歸屬於受管群組 {@value #MANAGED_SCHEDULE_GROUP} 的 {@link JobKey} 快照。
     *
     * <p>
     * 嚴格以 {@link GroupMatcher#jobGroupEquals(String)} 限縮範圍，確保絕不掃描或影響系統群組或其他業務排程。
     * 若查詢發生 {@link SchedulerException}，記錄錯誤日誌並回傳空集合以安全降級。
     * </p>
     *
     * @return 受管群組目前的 {@link JobKey} 集合（查詢失敗時為不可變空集合）
     */
    private Set<JobKey> listManagedJobKeys() {
        try {
            Set<JobKey> keys = scheduler.getJobKeys(GroupMatcher.jobGroupEquals(MANAGED_SCHEDULE_GROUP));
            return keys == null ? Set.of() : keys;
        } catch (SchedulerException ex) {
            log.error("[ScheduleSync] 查詢本地受管 Quartz JobKeys 失敗", ex);
            return Set.of();
        }
    }
}

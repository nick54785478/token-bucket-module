package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.quartz.CronTrigger;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.Trigger;
import org.quartz.TriggerKey;
import org.quartz.impl.matchers.GroupMatcher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.application.service.FlowScheduleCommandService;
import com.example.demo.application.shared.command.CreateFlowScheduleCommand;
import com.example.demo.application.shared.dto.FlowScheduleJobType;
import com.example.demo.config.registration.FlowScheduleSynchronizer;
import com.example.demo.config.registration.ScheduleJobRegistrar;
import com.example.demo.infrastructure.persistence.bucket.repository.TokenBucketRepository;
import com.example.demo.infrastructure.persistence.schedule.entity.FlowControlSchedule;
import com.example.demo.infrastructure.persistence.schedule.repository.FlowControlScheduleRepository;
import com.example.demo.infrastructure.quartz.factory.JobConfigurationFactory;
import com.example.demo.presentation.scheduler.CleanExpiredLocksJob;
import com.example.demo.presentation.scheduler.ProcessFlowJob;
import com.example.demo.presentation.scheduler.SampleFlowConsumeJob;
import com.example.demo.presentation.scheduler.ScheduleSyncJob;

/**
 * 資料庫動態排程表（{@code flow_control_schedule}）、{@code ScheduleSyncJob} 差異同步與管理 API 整合測試
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class FlowScheduleSyncAndAdminApiTest {

	@Autowired
	private MockMvc mockMvc;

	@Autowired
	private TokenBucketManagerPort tokenBucketManagerPort;

	@Autowired
	private TokenBucketRepository tokenBucketRepository;

	@Autowired
	private FlowControlScheduleRepository flowControlScheduleRepository;

	@Autowired
	private Scheduler scheduler;

	@Autowired
	private ScheduleSyncJob scheduleSyncJob;

	@Autowired
	private JobConfigurationFactory jobConfigurationFactory;

	@Autowired
	private FlowScheduleCommandService flowScheduleCommandService;

	@Autowired
	private TransactionTemplate transactionTemplate;

	@Autowired
	private DataSource dataSource;

	private final List<String> createdBuckets = new ArrayList<>();

	@AfterEach
	void tearDown() throws Exception {
		flowControlScheduleRepository.deleteAll();
		Set<JobKey> managedKeys = scheduler.getJobKeys(
				GroupMatcher.jobGroupEquals(FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP));
		if (managedKeys != null) {
			for (JobKey key : managedKeys) {
				scheduler.deleteJob(key);
			}
		}
		for (String bucketName : createdBuckets) {
			tokenBucketRepository.findByBucketName(bucketName).ifPresent(tokenBucketRepository::delete);
		}
		createdBuckets.clear();
	}

	private String createBucket(String bucketName) {
		createdBuckets.add(bucketName);
		tokenBucketManagerPort.generateTokenBucket(bucketName, "ScheduleTestSystem", 10, 100, 1, 10);
		return bucketName;
	}

	/**
	 * <pre>
	 * Feature: 動態排程表生命週期、原地平滑更新與 Diff-Only 冪等同步
	 *   Scenario: 透過管理 API 建立排程、重複同步驗證冪等、修改 Cron、停用／復用與刪除
	 *     Given 資料庫存在令牌桶 sched-lifecycle-bucket
	 *     When 依序執行 POST 建立排程、呼叫 sync-now 驗證無異動、PATCH 更新 Cron、PATCH 關閉再啟用、GET 清單與 DELETE 刪除
	 *     Then Quartz 受管群組應依序完成註冊（含 DoNothing Misfire）、冪等略過、原地更新 Cron、停用移除、重新註冊與刪除清理
	 * </pre>
	 */
	@Test
	void shouldCreateIdempotentlySyncRescheduleToggleAndDeleteManagedSchedule() throws Exception {
		String bucketName = createBucket("sched-lifecycle-bucket");
		String jobName = "process-flow-sched-lifecycle";
		JobKey jobKey = JobKey.jobKey(jobName, FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP);
		TriggerKey triggerKey = TriggerKey.triggerKey(
				FlowScheduleSynchronizer.buildTriggerName(jobName),
				FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP);

		// 1. 建立動態排程 -> 201 並即時註冊至受管群組
		mockMvc.perform(post("/flow-control/schedules")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "jobName": "process-flow-sched-lifecycle",
								  "bucketName": "sched-lifecycle-bucket",
								  "jobType": "BUCKET_MAINTAIN",
								  "cronExpression": "0 0/2 * * * ?",
								  "enabled": true,
								  "description": "每 2 分鐘維護補水"
								}
								"""))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.code").value("201"))
				.andExpect(jsonPath("$.data.jobName").value(jobName))
				.andExpect(jsonPath("$.data.bucketName").value(bucketName))
				.andExpect(jsonPath("$.data.cronExpression").value("0 0/2 * * * ?"))
				.andExpect(jsonPath("$.data.enabled").value(true));

		assertThat(scheduler.checkExists(jobKey)).isTrue();
		Trigger trigger = scheduler.getTrigger(triggerKey);
		assertThat(trigger).isInstanceOf(CronTrigger.class);
		assertThat(((CronTrigger) trigger).getCronExpression()).isEqualTo("0 0/2 * * * ?");
		assertThat(trigger.getMisfireInstruction()).isEqualTo(CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING);
		assertThat(scheduler.getJobDetail(jobKey).getJobDataMap().getString(ProcessFlowJob.JOB_DATA_BUCKET_NAME))
				.isEqualTo(bucketName);

		// 2. DB 無異動時執行 sync-now -> 嚴格冪等（全部 skipped，0 新增 / 0 更新 / 0 移除）
		mockMvc.perform(post("/flow-control/schedules/sync-now"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.registeredCount").value(0))
				.andExpect(jsonPath("$.data.rescheduledCount").value(0))
				.andExpect(jsonPath("$.data.removedCount").value(0))
				.andExpect(jsonPath("$.data.skippedCount").value(1))
				.andExpect(jsonPath("$.data.failedCount").value(0));

		// 3. PATCH 修改 Cron -> 原地平滑更新 Trigger
		mockMvc.perform(patch("/flow-control/schedules/{jobName}", jobName)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "cronExpression": "0 0/5 * * * ?",
								  "description": "改為每 5 分鐘巡檢"
								}
								"""))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.cronExpression").value("0 0/5 * * * ?"));

		CronTrigger rescheduled = (CronTrigger) scheduler.getTrigger(triggerKey);
		assertThat(rescheduled.getCronExpression()).isEqualTo("0 0/5 * * * ?");
		assertThat(rescheduled.getMisfireInstruction()).isEqualTo(CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING);

		// 4. PATCH 停用（enabled=false）-> 自 Quartz 移除
		mockMvc.perform(patch("/flow-control/schedules/{jobName}", jobName)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"enabled": false}
								"""))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.enabled").value(false));
		assertThat(scheduler.checkExists(jobKey)).isFalse();

		// 5. PATCH 重新啟用（enabled=true）-> 自動重新註冊
		mockMvc.perform(patch("/flow-control/schedules/{jobName}", jobName)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"enabled": true}
								"""))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.enabled").value(true));
		assertThat(scheduler.checkExists(jobKey)).isTrue();

		// 6. GET 清單查詢包含該排程
		mockMvc.perform(get("/flow-control/schedules"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data[*].jobName", hasItem(jobName)));

		// 7. DELETE 刪除排程 -> 自 DB 與 Quartz 移除，再次刪除回傳 404
		mockMvc.perform(delete("/flow-control/schedules/{jobName}", jobName))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.jobName").value(jobName));
		assertThat(scheduler.checkExists(jobKey)).isFalse();

		mockMvc.perform(delete("/flow-control/schedules/{jobName}", jobName))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("404"));
	}

	/**
	 * <pre>
	 * Feature: 動態排程管理 API 護欄與防呆檢核
	 *   Scenario: 傳入不存在的桶名、非法 Cron、高頻 Cron、重複排程名與空更新請求
	 *     Given 資料庫存在合法令牌桶 sched-guard-bucket 與一筆既有排程
	 *     When 呼叫 POST / PATCH 傳入各項非法情境
	 *     Then 不存在桶回傳 404、非法或低於 10 秒護欄 Cron 回傳 400、重複 jobName 回傳 409、空更新回傳 400
	 * </pre>
	 */
	@Test
	void shouldValidateMissingBucketInvalidCronHighFrequencyAndDuplicateJobName() throws Exception {
		createBucket("sched-guard-bucket");

		// 1. 綁定不存在的令牌桶 -> 404
		mockMvc.perform(post("/flow-control/schedules")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "jobName": "job-missing-bucket",
								  "bucketName": "non-existent-bucket",
								  "cronExpression": "0 0/1 * * * ?"
								}
								"""))
				.andExpect(status().isNotFound())
				.andExpect(jsonPath("$.code").value("404"));

		// 2. 非法 Cron 語法 -> 400
		mockMvc.perform(post("/flow-control/schedules")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "jobName": "job-invalid-cron",
								  "bucketName": "sched-guard-bucket",
								  "cronExpression": "NOT_A_CRON"
								}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));

		// 3. 高頻 Cron（每 1 秒，低於 10 秒安全護欄）-> 400
		mockMvc.perform(post("/flow-control/schedules")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "jobName": "job-too-fast",
								  "bucketName": "sched-guard-bucket",
								  "cronExpression": "* * * * * ?"
								}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));

		// 4. 建立合法排程後重複建立同名 -> 409 Conflict
		String validPayload = """
				{
				  "jobName": "job-dup-check",
				  "bucketName": "sched-guard-bucket",
				  "cronExpression": "0 0/1 * * * ?"
				}
				""";
		mockMvc.perform(post("/flow-control/schedules")
						.contentType(MediaType.APPLICATION_JSON)
						.content(validPayload))
				.andExpect(status().isCreated());

		mockMvc.perform(post("/flow-control/schedules")
						.contentType(MediaType.APPLICATION_JSON)
						.content(validPayload))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.code").value("409"));

		// 5. 空更新內容 -> 400
		mockMvc.perform(patch("/flow-control/schedules/job-dup-check")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{}"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));
	}

	/**
	 * <pre>
	 * Feature: ScheduleSyncJob 單筆故障隔離、受管群組保護與孤兒排程自動清理
	 *   Scenario: DB 同時存在正常與壞掉的 Cron 紀錄，且系統群組另有固定系統排程
	 *     Given 系統群組 flow-control 有一支系統排程；DB 直接寫入一筆合法排程與一筆壞掉 Cron 的排程
	 *     When 執行 ScheduleSyncJob.execute()，之後從 DB 直接刪除合法排程並再次呼叫 sync-now
	 *     Then 合法排程成功註冊、壞資料被單筆隔離不影響同步、系統群組排程完全不受影響，且 DB 刪除後孤兒排程自動清理
	 * </pre>
	 */
	@Test
	void shouldIsolateBadDbRowProtectSystemGroupAndCleanOrphanSchedules() throws Exception {
		String bucketName = createBucket("sched-isolate-bucket");
		String systemJobName = "system-clean-test-job";
		JobKey systemJobKey = JobKey.jobKey(systemJobName, ScheduleJobRegistrar.FLOW_CONTROL_GROUP);

		try {
			// 在系統群組註冊一支非受管系統排程
			jobConfigurationFactory.registerSchedule(
					CleanExpiredLocksJob.class,
					systemJobName,
					ScheduleJobRegistrar.FLOW_CONTROL_GROUP,
					systemJobName + "-trigger",
					"0 15 * * * ?",
					true);

			// 直接寫入 DB：1 筆合法 + 1 筆手改壞掉的 Cron
			FlowControlSchedule good = new FlowControlSchedule();
			good.create(CreateFlowScheduleCommand.builder()
					.jobName("sync-good-job")
					.bucketName(bucketName)
					.jobType(FlowScheduleJobType.BUCKET_MAINTAIN)
					.cronExpression("0 0/1 * * * ?")
					.enabled(true)
					.build(), Instant.now());

			FlowControlSchedule corrupted = new FlowControlSchedule();
			corrupted.create(CreateFlowScheduleCommand.builder()
					.jobName("sync-corrupted-job")
					.bucketName(bucketName)
					.jobType(FlowScheduleJobType.BUCKET_MAINTAIN)
					.cronExpression("BROKEN_CRON")
					.enabled(true)
					.build(), Instant.now());

			flowControlScheduleRepository.saveAllAndFlush(List.of(good, corrupted));

			// 直接執行固定同步排程 Job（無須分散式鎖）
			scheduleSyncJob.execute(Mockito.mock(JobExecutionContext.class));

			JobKey goodKey = JobKey.jobKey("sync-good-job", FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP);
			JobKey badKey = JobKey.jobKey("sync-corrupted-job", FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP);
			assertThat(scheduler.checkExists(goodKey)).isTrue();
			assertThat(scheduler.checkExists(badKey)).isFalse();
			assertThat(scheduler.checkExists(systemJobKey)).isTrue();

			// 模擬他節點直接刪除 DB 紀錄 -> 本節點 sync-now 自動清理孤兒排程且不誤刪系統排程
			flowControlScheduleRepository.delete(good);
			flowControlScheduleRepository.flush();

			mockMvc.perform(post("/flow-control/schedules/sync-now"))
					.andExpect(status().isOk())
					.andExpect(jsonPath("$.data.removedCount").value(1))
					.andExpect(jsonPath("$.data.failedCount").value(1));

			assertThat(scheduler.checkExists(goodKey)).isFalse();
			assertThat(scheduler.checkExists(systemJobKey)).isTrue();
		} finally {
			scheduler.deleteJob(systemJobKey);
		}
	}

	/**
	 * <pre>
	 * Feature: 刪除令牌桶時連動清理關聯動態排程
	 *   Scenario: 移除已綁定動態排程的令牌桶
	 *     Given 令牌桶 sched-cascade-bucket 已建立並綁定一支動態排程 job-cascade-clean
	 *     When 呼叫 DELETE /flow-control/buckets/sched-cascade-bucket
	 *     Then 該桶對應的 DB 排程定義與本地 Quartz 受管排程皆應一併清除，不殘留孤兒排程
	 * </pre>
	 */
	@Test
	void shouldCascadeCleanManagedSchedulesWhenDeletingBucket() throws Exception {
		String bucketName = createBucket("sched-cascade-bucket");
		String jobName = "job-cascade-clean";
		JobKey jobKey = JobKey.jobKey(jobName, FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP);

		mockMvc.perform(post("/flow-control/schedules")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "jobName": "job-cascade-clean",
								  "bucketName": "sched-cascade-bucket",
								  "cronExpression": "0 0/1 * * * ?"
								}
								"""))
				.andExpect(status().isCreated());

		assertThat(scheduler.checkExists(jobKey)).isTrue();
		assertThat(flowControlScheduleRepository.findByJobName(jobName)).isPresent();

		mockMvc.perform(delete("/flow-control/buckets/{bucketName}", bucketName))
				.andExpect(status().isOk());

		assertThat(flowControlScheduleRepository.findByJobName(jobName)).isEmpty();
		assertThat(scheduler.checkExists(jobKey)).isFalse();
	}

	/**
	 * <pre>
	 * Feature: 交易回滾防護（afterCommit 同步保證）
	 *   Scenario: 在外部交易內建立動態排程後主動標記交易回滾
	 *     Given 令牌桶 sched-rollback-bucket 存在且於外部交易內呼叫 flowScheduleCommandService.createSchedule()
	 *     When 外部交易觸發 setRollbackOnly() 回滾
	 *     Then 資料庫不得留存該排程紀錄，且本地 Quartz 受管群組亦絕不可提前註冊該排程
	 * </pre>
	 */
	@Test
	void shouldNotSyncQuartzWhenDatabaseTransactionRollsBack() throws Exception {
		String bucketName = createBucket("sched-rollback-bucket");
		String jobName = "job-rollback-guard";
		JobKey jobKey = JobKey.jobKey(jobName, FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP);

		transactionTemplate.executeWithoutResult(status -> {
			flowScheduleCommandService.createSchedule(CreateFlowScheduleCommand.builder()
					.jobName(jobName)
					.bucketName(bucketName)
					.jobType(FlowScheduleJobType.BUCKET_MAINTAIN)
					.cronExpression("0 0/1 * * * ?")
					.enabled(true)
					.build());
			// 交易尚未 Commit 前，本地 Quartz 不應提前被修改
			try {
				assertThat(scheduler.checkExists(jobKey)).isFalse();
			} catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
			status.setRollbackOnly();
		});

		assertThat(flowControlScheduleRepository.findByJobName(jobName)).isEmpty();
		assertThat(scheduler.checkExists(jobKey)).isFalse();
	}

	/**
	 * <pre>
	 * Feature: 透過 init SQL 腳本註冊示範桶與雙類型排程（BUCKET_MAINTAIN + PULL_CONSUMER）
	 *   Scenario: 重複執行 init-sample-h2.sql 後觸發同步，並驗證 PULL_CONSUMER 缺少 handlerKey 被拒絕
	 *     Given 資料庫尚未匯入示範資料，且 SampleFlowConsumeJob 已註冊白名單 handlerKey=sample-flow-consume
	 *     When 連續兩次執行 sql/init-sample-h2.sql 驗證冪等性，呼叫 POST /flow-control/schedules/sync-now，並測試建立缺 handlerKey 之 PULL_CONSUMER
	 *     Then Quartz 受管群組應自動註冊 process-flow-flow-control（ProcessFlowJob）與 sample-flow-consume（SampleFlowConsumeJob），且缺 handlerKey 回傳 400
	 * </pre>
	 */
	@Test
	void shouldLoadInitSampleSqlIdempotentlyAndSyncMaintainAndPullConsumerJobs() throws Exception {
		createdBuckets.add("flow-control");

		ResourceDatabasePopulator populator = new ResourceDatabasePopulator(
				new ClassPathResource("sql/init-sample-h2.sql"));
		// 連續執行兩次，驗證 MERGE 腳本完全冪等
		populator.execute(dataSource);
		populator.execute(dataSource);

		mockMvc.perform(post("/flow-control/schedules/sync-now"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.registeredCount").value(2))
				.andExpect(jsonPath("$.data.failedCount").value(0));

		JobKey maintainKey = JobKey.jobKey("process-flow-flow-control", FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP);
		JobKey pullKey = JobKey.jobKey("sample-flow-consume", FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP);

		assertThat(scheduler.checkExists(maintainKey)).isTrue();
		assertThat(scheduler.getJobDetail(maintainKey).getJobClass()).isEqualTo(ProcessFlowJob.class);

		assertThat(scheduler.checkExists(pullKey)).isTrue();
		assertThat(scheduler.getJobDetail(pullKey).getJobClass()).isEqualTo(SampleFlowConsumeJob.class);
		CronTrigger pullTrigger = (CronTrigger) scheduler.getTrigger(TriggerKey.triggerKey(
				FlowScheduleSynchronizer.buildTriggerName("sample-flow-consume"),
				FlowScheduleSynchronizer.MANAGED_SCHEDULE_GROUP));
		assertThat(pullTrigger.getCronExpression()).isEqualTo("0/30 * * * * ?");
		assertThat(pullTrigger.getMisfireInstruction()).isEqualTo(CronTrigger.MISFIRE_INSTRUCTION_DO_NOTHING);

		// PULL_CONSUMER 缺少 handlerKey -> 400 Bad Request
		mockMvc.perform(post("/flow-control/schedules")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{
								  "jobName": "invalid-pull-job",
								  "bucketName": "flow-control",
								  "jobType": "PULL_CONSUMER",
								  "cronExpression": "0/30 * * * * ?"
								}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("400"));
	}
}

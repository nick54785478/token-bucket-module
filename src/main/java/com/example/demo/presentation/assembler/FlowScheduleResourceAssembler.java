package com.example.demo.presentation.assembler;

import java.util.List;

import org.springframework.stereotype.Component;

import com.example.demo.application.shared.command.CreateFlowScheduleCommand;
import com.example.demo.application.shared.command.UpdateFlowScheduleCommand;
import com.example.demo.application.shared.dto.schedule.FlowScheduleGottenResult;
import com.example.demo.application.shared.vo.FlowScheduleJobType;
import com.example.demo.application.shared.dto.schedule.FlowScheduleSyncSummaryResult;
import com.example.demo.presentation.resource.in.CreateFlowScheduleResource;
import com.example.demo.presentation.resource.in.UpdateFlowScheduleResource;
import com.example.demo.presentation.resource.out.FlowScheduleCreatedResource;
import com.example.demo.presentation.resource.out.FlowScheduleCreatedResource.FlowScheduleData;
import com.example.demo.presentation.resource.out.FlowScheduleDeletedResource;
import com.example.demo.presentation.resource.out.FlowScheduleListedResource;
import com.example.demo.presentation.resource.out.FlowScheduleSyncedResource;
import com.example.demo.presentation.resource.out.FlowScheduleSyncedResource.SyncSummaryData;
import com.example.demo.presentation.resource.out.FlowScheduleUpdatedResource;
import com.example.demo.util.DateTransformUtil;

/**
 * 流量控制動態排程表現層資源組裝器（Anti-Corruption Layer）
 *
 * <p>
 * 負責表現層 Request/Response Resource 與應用層 Command/DTO 之間的純 Java 物件轉換，
 * 維持所有 Resource 為純資料載體。
 * </p>
 */
@Component
public class FlowScheduleResourceAssembler {

	/**
	 * 將建立動態排程請求載體轉換為應用層命令物件。
	 *
	 * @param resource 建立排程請求載體
	 * @return 應用層 {@link CreateFlowScheduleCommand}
	 * @throws IllegalArgumentException 當 {@code resource} 為 {@code null} 時拋出
	 */
	public CreateFlowScheduleCommand toCreateCommand(CreateFlowScheduleResource resource) {
		if (resource == null) {
			throw new IllegalArgumentException("請求內容不可為空");
		}
		boolean enabled = resource.getEnabled() == null || resource.getEnabled();
		FlowScheduleJobType jobType = resource.getJobType() == null
				? FlowScheduleJobType.BUCKET_MAINTAIN
				: resource.getJobType();

		return CreateFlowScheduleCommand.builder()
				.jobName(resource.getJobName())
				.bucketName(resource.getBucketName())
				.jobType(jobType)
				.handlerKey(resource.getHandlerKey())
				.cronExpression(resource.getCronExpression())
				.enabled(enabled)
				.description(resource.getDescription())
				.build();
	}

	/**
	 * 將更新動態排程請求載體轉換為應用層命令物件。
	 *
	 * @param jobName  目標排程唯一名稱
	 * @param resource 更新排程請求載體
	 * @return 應用層 {@link UpdateFlowScheduleCommand}
	 * @throws IllegalArgumentException 當 {@code resource} 為 {@code null} 時拋出
	 */
	public UpdateFlowScheduleCommand toUpdateCommand(String jobName, UpdateFlowScheduleResource resource) {
		if (resource == null) {
			throw new IllegalArgumentException("請求內容不可為空");
		}
		return UpdateFlowScheduleCommand.builder()
				.jobName(jobName)
				.cronExpression(resource.getCronExpression())
				.enabled(resource.getEnabled())
				.description(resource.getDescription())
				.build();
	}

	/**
	 * 將建立結果封裝為表現層回應載體。
	 *
	 * @param code    回應狀態代碼
	 * @param message 回應說明訊息
	 * @param result  排程查詢結果 DTO
	 * @return {@link FlowScheduleCreatedResource}
	 */
	public FlowScheduleCreatedResource toCreatedResource(
			String code,
			String message,
			FlowScheduleGottenResult result) {
		return new FlowScheduleCreatedResource(code, message, toScheduleData(result));
	}

	/**
	 * 將更新結果封裝為表現層回應載體。
	 *
	 * @param code    回應狀態代碼
	 * @param message 回應說明訊息
	 * @param result  排程查詢結果 DTO
	 * @return {@link FlowScheduleUpdatedResource}
	 */
	public FlowScheduleUpdatedResource toUpdatedResource(
			String code,
			String message,
			FlowScheduleGottenResult result) {
		return new FlowScheduleUpdatedResource(code, message, toScheduleData(result));
	}

	/**
	 * 將刪除結果封裝為表現層回應載體。
	 *
	 * @param code    回應狀態代碼
	 * @param message 回應說明訊息
	 * @param jobName 已刪除的排程名稱
	 * @return {@link FlowScheduleDeletedResource}
	 */
	public FlowScheduleDeletedResource toDeletedResource(
			String code,
			String message,
			String jobName) {
		return new FlowScheduleDeletedResource(code, message, jobName);
	}

	/**
	 * 將清單查詢結果封裝為表現層回應載體。
	 *
	 * @param code      回應狀態代碼
	 * @param message   回應說明訊息
	 * @param schedules 排程定義清單
	 * @return {@link FlowScheduleListedResource}
	 */
	public FlowScheduleListedResource toListedResource(
			String code,
			String message,
			List<FlowScheduleGottenResult> schedules) {
		List<FlowScheduleData> data = schedules == null
				? List.of()
				: schedules.stream().map(this::toScheduleData).toList();
		return new FlowScheduleListedResource(code, message, data);
	}

	/**
	 * 將差異同步執行結果封裝為表現層回應載體。
	 *
	 * @param code    回應狀態代碼
	 * @param message 回應說明訊息
	 * @param summary 同步統計結果
	 * @return {@link FlowScheduleSyncedResource}
	 */
	public FlowScheduleSyncedResource toSyncedResource(
			String code,
			String message,
			FlowScheduleSyncSummaryResult summary) {
		SyncSummaryData data = summary == null ? null : new SyncSummaryData(
				summary.registeredCount(),
				summary.rescheduledCount(),
				summary.removedCount(),
				summary.skippedCount(),
				summary.failedCount());
		return new FlowScheduleSyncedResource(code, message, data);
	}

	private FlowScheduleData toScheduleData(FlowScheduleGottenResult result) {
		if (result == null) {
			return null;
		}
		return new FlowScheduleData(
				result.jobName(),
				result.bucketName(),
				result.jobType(),
				result.handlerKey(),
				result.cronExpression(),
				result.enabled(),
				result.description(),
				DateTransformUtil.format(DateTransformUtil.DEFAULT_DATE_TIME_PATTERN, result.createdAt()),
				DateTransformUtil.format(DateTransformUtil.DEFAULT_DATE_TIME_PATTERN, result.updatedAt()));
	}
}

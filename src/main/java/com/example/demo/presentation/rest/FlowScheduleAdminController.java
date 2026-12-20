package com.example.demo.presentation.rest;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.demo.application.service.FlowScheduleCommandService;
import com.example.demo.application.shared.command.CreateFlowScheduleCommand;
import com.example.demo.application.shared.command.UpdateFlowScheduleCommand;
import com.example.demo.application.shared.dto.schedule.FlowScheduleGottenResult;
import com.example.demo.application.shared.dto.schedule.FlowScheduleSyncSummaryResult;
import com.example.demo.presentation.assembler.FlowScheduleResourceAssembler;
import com.example.demo.presentation.resource.in.CreateFlowScheduleResource;
import com.example.demo.presentation.resource.in.UpdateFlowScheduleResource;
import com.example.demo.presentation.resource.out.FlowScheduleCreatedResource;
import com.example.demo.presentation.resource.out.FlowScheduleDeletedResource;
import com.example.demo.presentation.resource.out.FlowScheduleListedResource;
import com.example.demo.presentation.resource.out.FlowScheduleSyncedResource;
import com.example.demo.presentation.resource.out.FlowScheduleUpdatedResource;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

/**
 * 流量控制動態排程管理 REST Controller
 *
 * <p>
 * 維護資料庫 {@code flow_control_schedule} 表中的動態排程定義，支援線上新增、修改 Cron、啟停開關、
 * 刪除與立即觸發本節點差異對齊同步；預設啟用（可透過 {@code flow-control.admin.enabled=false} 關閉）。
 * </p>
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("${flow-control.admin.base-path:/flow-control}/schedules")
@ConditionalOnProperty(prefix = "flow-control.admin", name = "enabled", havingValue = "true", matchIfMissing = true)
@Tag(name = "3. Flow Schedule Admin", description = "資料庫動態排程表（flow_control_schedule）CRUD、啟停開關與立即差異同步 API")
public class FlowScheduleAdminController {

	private final FlowScheduleCommandService flowScheduleCommandService;
	private final FlowScheduleResourceAssembler flowScheduleResourceAssembler;

	/**
	 * 查詢所有已定義的動態排程清單。
	 *
	 * @return 排程定義清單回應載體
	 */
	@Operation(summary = "查詢動態排程定義清單", description = "回傳資料庫 flow_control_schedule 表中所有排程定義（依 jobName 排序）。")
	@ApiResponse(responseCode = "200", description = "查詢成功")
	@GetMapping
	public ResponseEntity<FlowScheduleListedResource> listSchedules() {
		List<FlowScheduleGottenResult> schedules = flowScheduleCommandService.listSchedules();
		return ResponseEntity.ok(flowScheduleResourceAssembler.toListedResource("200", "查詢成功", schedules));
	}

	/**
	 * 建立新的動態排程定義並立即觸發本節點同步至 Quartz。
	 *
	 * @param request 建立排程請求載體
	 * @return 建立結果回應載體（HTTP 201）
	 */
	@Operation(summary = "新增動態排程定義", description = "驗證目標令牌桶存在、Cron 語法與安全間隔護欄後寫入 flow_control_schedule 表，並即時同步本節點 Quartz（其他節點將於下輪 ScheduleSyncJob 自動對齊）。")
	@ApiResponses({
			@ApiResponse(responseCode = "201", description = "建立成功"),
			@ApiResponse(responseCode = "400", description = "參數缺漏、Cron 非法或頻率低於最低安全間隔護欄"),
			@ApiResponse(responseCode = "404", description = "綁定的 bucketName 尚未於 token_bucket 表註冊"),
			@ApiResponse(responseCode = "409", description = "同名排程 jobName 已存在")
	})
	@PostMapping
	public ResponseEntity<FlowScheduleCreatedResource> createSchedule(
			@RequestBody CreateFlowScheduleResource request) {
		CreateFlowScheduleCommand command = flowScheduleResourceAssembler.toCreateCommand(request);
		FlowScheduleGottenResult created = flowScheduleCommandService.createSchedule(command);
		return ResponseEntity.status(HttpStatus.CREATED)
				.body(flowScheduleResourceAssembler.toCreatedResource("201", "建立成功", created));
	}

	/**
	 * 更新既有動態排程的 Cron、啟停開關或備註，並即時觸發本節點同步。
	 *
	 * @param jobName 目標排程唯一名稱
	 * @param request 更新請求載體
	 * @return 更新結果回應載體
	 */
	@Operation(summary = "更新動態排程（Cron／啟停開關／備註）", description = "原地平滑更新 Cron 或切換 enabled 開關（停用時自各節點 Quartz 移除排程，但不影響 @FlowControl 既有攔截行為）。")
	@ApiResponses({
			@ApiResponse(responseCode = "200", description = "更新成功"),
			@ApiResponse(responseCode = "400", description = "無有效更新欄位、Cron 非法或低於最低間隔護欄"),
			@ApiResponse(responseCode = "404", description = "查無指定的排程定義")
	})
	@PatchMapping("/{jobName}")
	public ResponseEntity<FlowScheduleUpdatedResource> updateSchedule(
			@Parameter(description = "目標排程唯一名稱", example = "process-flow-external-api", required = true) @PathVariable String jobName,
			@RequestBody UpdateFlowScheduleResource request) {
		UpdateFlowScheduleCommand command = flowScheduleResourceAssembler.toUpdateCommand(jobName, request);
		FlowScheduleGottenResult updated = flowScheduleCommandService.updateSchedule(command);
		return ResponseEntity.ok(flowScheduleResourceAssembler.toUpdatedResource("200", "更新成功", updated));
	}

	/**
	 * 刪除動態排程定義並同步自各節點 Quartz 移除。
	 *
	 * @param jobName 目標排程唯一名稱
	 * @return 刪除結果回應載體
	 */
	@Operation(summary = "刪除動態排程定義", description = "自 flow_control_schedule 表刪除排程紀錄，並即時自本節點 Quartz 移除（其他節點將於下輪 ScheduleSyncJob 自動清理）。")
	@ApiResponses({
			@ApiResponse(responseCode = "200", description = "刪除成功"),
			@ApiResponse(responseCode = "404", description = "查無指定的排程定義")
	})
	@DeleteMapping("/{jobName}")
	public ResponseEntity<FlowScheduleDeletedResource> deleteSchedule(
			@Parameter(description = "目標排程唯一名稱", example = "process-flow-external-api", required = true) @PathVariable String jobName) {
		flowScheduleCommandService.deleteSchedule(jobName);
		return ResponseEntity.ok(flowScheduleResourceAssembler.toDeletedResource("200", "刪除成功", jobName.trim()));
	}

	/**
	 * 手動立即觸發本節點執行一次資料庫與 Quartz 之間的 Diff-Only 差異對齊。
	 *
	 * @return 本次同步統計摘要回應載體
	 */
	@Operation(summary = "手動立即執行一次排程差異同步", description = "立即將資料庫 flow_control_schedule 表狀態以 Diff-Only 冪等方式對齊至本節點 Quartz（無需等待固定同步排程週期）。")
	@ApiResponse(responseCode = "200", description = "同步完成")
	@PostMapping("/sync-now")
	public ResponseEntity<FlowScheduleSyncedResource> syncNow() {
		FlowScheduleSyncSummaryResult summary = flowScheduleCommandService.syncNow();
		return ResponseEntity.ok(flowScheduleResourceAssembler.toSyncedResource("200", "同步完成", summary));
	}
}

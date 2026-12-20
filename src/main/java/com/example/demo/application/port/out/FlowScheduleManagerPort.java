package com.example.demo.application.port.out;

import java.util.List;
import java.util.Optional;

import com.example.demo.application.shared.command.CreateFlowScheduleCommand;
import com.example.demo.application.shared.command.UpdateFlowScheduleCommand;
import com.example.demo.application.shared.dto.schedule.FlowScheduleGottenResult;

/**
 * 流量控制動態排程定義管理 Outbound Port
 *
 * <p>
 * 負責存取資料庫 {@code flow_control_schedule} 表，所有介面皆透過純應用層 Command 與 DTO 溝通，
 * 不暴露任何 ORM 實體或資料庫技術物件。
 * </p>
 */
public interface FlowScheduleManagerPort {

	/**
	 * 查詢資料庫中所有排程定義（依 {@code jobName} 字母排序）。
	 *
	 * @return 排程定義清單
	 */
	List<FlowScheduleGottenResult> findAllSchedules();

	/**
	 * 依排程名稱查詢單筆排程定義。
	 *
	 * @param jobName 排程唯一名稱
	 * @return 排程定義（不存在時為空）
	 */
	Optional<FlowScheduleGottenResult> findByJobName(String jobName);

	/**
	 * 建立新的排程定義紀錄（若 {@code jobName} 已存在則拋出 {@code FlowScheduleAlreadyExistsException}）。
	 *
	 * @param command 建立排程命令物件
	 * @return 新建立完成的排程定義快照
	 */
	FlowScheduleGottenResult createSchedule(CreateFlowScheduleCommand command);

	/**
	 * 更新既有排程定義（僅覆寫命令中非 {@code null} 的欄位）。
	 *
	 * @param command 更新排程命令物件
	 * @return 更新後的排程定義快照；查無排程時回傳空
	 */
	Optional<FlowScheduleGottenResult> updateSchedule(UpdateFlowScheduleCommand command);

	/**
	 * 依排程名稱刪除排程定義。
	 *
	 * @param jobName 排程唯一名稱
	 * @return 成功刪除回傳 {@code true}；查無排程回傳 {@code false}
	 */
	boolean deleteSchedule(String jobName);

	/**
	 * 刪除綁定於指定令牌桶的所有排程定義（供移除令牌桶時一併清理孤兒排程用）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 實際刪除的筆數
	 */
	int deleteSchedulesByBucketName(String bucketName);
}

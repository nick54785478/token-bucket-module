package com.example.demo.presentation.resource.in;

import com.example.demo.application.shared.dto.FlowScheduleJobType;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 建立動態排程定義請求載體（Pure Data Carrier）
 *
 * <p>
 * 僅作為表現層 JSON 請求反序列化載體，不含任何轉換邏輯；轉換作業一律由
 * {@code FlowScheduleResourceAssembler} 負責執行。
 * </p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "建立流量控制動態排程請求載體")
public class CreateFlowScheduleResource {

	/** 排程唯一名稱（對應 Quartz JobKey 名稱，必填） */
	@Schema(description = "排程唯一名稱（對應受管群組中的 Quartz JobKey）", example = "process-flow-external-api", requiredMode = Schema.RequiredMode.REQUIRED)
	private String jobName;

	/** 綁定的目標令牌桶名稱（必須已存在於 token_bucket 表，必填） */
	@Schema(description = "綁定的目標令牌桶名稱（須已存在於 token_bucket 表）", example = "flow-control", requiredMode = Schema.RequiredMode.REQUIRED)
	private String bucketName;

	/** 任務類型白名單（預設 BUCKET_MAINTAIN） */
	@Schema(description = "任務類型白名單（未填預設 BUCKET_MAINTAIN）", example = "BUCKET_MAINTAIN", defaultValue = "BUCKET_MAINTAIN")
	private FlowScheduleJobType jobType;

	/** 擴充保留欄位：未來擴充 Pull 消費排程時對應白名單 Handler 鍵值 */
	@Schema(description = "擴充保留欄位（目前 BUCKET_MAINTAIN 可不填）")
	private String handlerKey;

	/** Quartz Cron 表達式（必填且須符合最低觸發間隔安全護欄） */
	@Schema(description = "Quartz Cron 表達式（須符合最低間隔安全護欄）", example = "0 0/1 * * * ?", requiredMode = Schema.RequiredMode.REQUIRED)
	private String cronExpression;

	/** 是否立即啟用排程（未填預設 true） */
	@Schema(description = "排程啟停開關（true=啟用並同步至各節點 Quartz；false=停用，未填預設 true）", example = "true", defaultValue = "true")
	private Boolean enabled;

	/** 排程用途與維運備註（選填） */
	@Schema(description = "排程用途與維運備註", example = "每分鐘補水與超時請求回收")
	private String description;
}

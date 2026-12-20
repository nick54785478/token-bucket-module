package com.example.demo.presentation.resource.in;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 更新動態排程定義請求載體（Pure Data Carrier）
 *
 * <p>
 * 僅覆寫非 {@code null} 的欄位，便於單獨調整 Cron 表達式、切換啟停開關或更新維運備註。
 * </p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "更新流量控制動態排程請求載體（至少填寫一項）")
public class UpdateFlowScheduleResource {

	/** 新的 Quartz Cron 表達式（選填；null 代表維持原值） */
	@Schema(description = "新的 Quartz Cron 表達式（未填維持原值）", example = "0 0/2 * * * ?")
	private String cronExpression;

	/** 新的啟停開關（選填；null 代表維持原值） */
	@Schema(description = "排程啟停開關（true=啟用；false=停用並自各節點 Quartz 移除；未填維持原值）", example = "false")
	private Boolean enabled;

	/** 新的維運備註（選填；null 代表維持原值） */
	@Schema(description = "新的維運備註說明（未填維持原值）", example = "離峰調整為每 2 分鐘巡檢")
	private String description;
}

package com.example.demo.config.openapi;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.tags.Tag;

/**
 * OpenAPI 3 / Swagger UI 自動文件配置類（Configuration Layer）
 *
 * <p>
 * 集中放置於 {@code config/openapi} 套件，提供預設的 OpenAPI 文件元資訊（標題、版本、模組說明）
 * 以及依功能模組排序的頂層 {@link Tag} 分組定義。透過 {@code @ConditionalOnMissingBean(OpenAPI.class)}
 * 確保本模組嵌入宿主子專案時，若宿主已自訂 {@link OpenAPI} Bean 則自動退讓，避免發生 Bean 衝突。
 * </p>
 */
@Configuration
@ConditionalOnClass(OpenAPI.class)
public class OpenApiConfig {

	/** 監控查詢 Tag 名稱 */
	public static final String TAG_MONITOR = "1. Flow Control Monitor";

	/** 令牌桶管理 Tag 名稱 */
	public static final String TAG_BUCKET_ADMIN = "2. Token Bucket Admin";

	/** 動態排程管理 Tag 名稱 */
	public static final String TAG_SCHEDULE_ADMIN = "3. Flow Schedule Admin";

	/** 單筆 AOP 示範測試 Tag 名稱 */
	public static final String TAG_SAMPLE_AOP = "4. Sample Flow Control - AOP (Test Only)";

	/** 外部 API 純入隊削峰示範測試 Tag 名稱 */
	public static final String TAG_SAMPLE_EXTERNAL_API = "5. Sample External API - Queue-First (Test Only)";

	/**
	 * 建立流量控制模組預設的 {@link OpenAPI} 規格描述物件，並依啟用開關註冊有序的頂層 {@link Tag} 清單，
	 * 避免關閉管理或示範端點時於 Swagger UI 出現空白分組。
	 *
	 * @param monitorEnabled 是否啟用監控端點
	 * @param adminEnabled   是否啟用維運管理端點（令牌桶與動態排程）
	 * @param sampleEnabled  是否啟用示範測試端點
	 * @return {@link OpenAPI} 文件元資訊與 Tag 分組物件
	 */
	@Bean
	@ConditionalOnMissingBean(OpenAPI.class)
	public OpenAPI flowControlOpenApi(
			@Value("${flow-control.monitor.enabled:true}") boolean monitorEnabled,
			@Value("${flow-control.admin.enabled:true}") boolean adminEnabled,
			@Value("${flow-control.sample.enabled:false}") boolean sampleEnabled) {

		List<Tag> tags = new ArrayList<>();
		if (monitorEnabled) {
			tags.add(new Tag()
					.name(TAG_MONITOR)
					.description("令牌桶即時水位、補發時點與排隊佇列監控查詢 API"));
		}
		if (adminEnabled) {
			tags.add(new Tag()
					.name(TAG_BUCKET_ADMIN)
					.description("令牌桶註冊建刪、執行期動態調參（高峰縮容／離峰擴容）、手動補水與緊急清空 API"));
			tags.add(new Tag()
					.name(TAG_SCHEDULE_ADMIN)
					.description("資料庫動態排程表（flow_control_schedule）CRUD、啟停開關與立即差異同步 API"));
		}
		if (sampleEnabled) {
			tags.add(new Tag()
					.name(TAG_SAMPLE_AOP)
					.description("單筆 @FlowControl AOP 示範測試端點（放行、入隊、異常回補與 Pull 重播）"));
			tags.add(new Tag()
					.name(TAG_SAMPLE_EXTERNAL_API)
					.description("外部 API 純入隊削峰（Queue-First）示範測試端點（批次純入隊、手動 Pull 消費與 Mock 外呼歷程）"));
		}

		return new OpenAPI()
				.info(new Info()
						.title("Token Bucket Flow Control API")
						.version("v1")
						.description("分散式令牌桶流量控制模組 API 文件，涵蓋即時監控查詢、令牌桶與動態排程維運控制，以及可選的 AOP／外部 API 純入隊削峰示範端點。"))
				.tags(tags);
	}

	/**
	 * 對 SpringDoc 掃描彙整後的頂層 {@link Tag} 清單執行依名稱去重與自然排序，
	 * 確保 Swagger UI 固定依 {@code 1 → 2 → 3 → 4 → 5} 順序呈現且不出現同名重複分組。
	 *
	 * @return {@link OpenApiCustomizer} 客製化處理器
	 */
	@Bean
	public OpenApiCustomizer flowControlTagOrderCustomizer() {
		return openApi -> {
			List<Tag> existing = openApi.getTags();
			if (existing == null || existing.isEmpty()) {
				return;
			}
			Map<String, Tag> deduplicated = new LinkedHashMap<>();
			for (Tag tag : existing) {
				if (tag == null || tag.getName() == null) {
					continue;
				}
				deduplicated.merge(tag.getName(), tag, (prev, curr) ->
						(prev.getDescription() != null && !prev.getDescription().isBlank()) ? prev : curr);
			}
			List<Tag> sorted = new ArrayList<>(deduplicated.values());
			sorted.sort(Comparator.comparing(Tag::getName));
			openApi.setTags(sorted);
		};
	}
}

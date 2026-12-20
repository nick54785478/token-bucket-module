package com.example.demo;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * OpenAPI 3 規格文件與 Swagger UI 整合測試
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OpenApiIntegrationTest {

	@Autowired
	private MockMvc mockMvc;

	/**
	 * <pre>
	 * Feature: OpenAPI 3 規格文件與 Swagger UI 可用性
	 *   Scenario: 查詢 /v3/api-docs 與 /swagger-ui/index.html
	 *     Given 專案已引入 springdoc-openapi-starter-webmvc-ui 並載入 OpenApiConfig
	 *     When 發送 GET /v3/api-docs 與 GET /swagger-ui/index.html
	 *     Then /v3/api-docs 回傳 200 JSON 且包含模組標題、監控端點、動態調參管理端點與示範端點；Swagger UI 回傳 200 HTML
	 * </pre>
	 */
	@Test
	void shouldExposeOpenApiSpecAndSwaggerUi() throws Exception {
		mockMvc.perform(get("/v3/api-docs"))
				.andExpect(status().isOk())
				.andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
				.andExpect(jsonPath("$.info.title").value("Token Bucket Flow Control API"))
				.andExpect(jsonPath("$.info.version").value("v1"))
				.andExpect(jsonPath("$.tags.length()").value(5))
				.andExpect(jsonPath("$.tags[0].name").value("1. Flow Control Monitor"))
				.andExpect(jsonPath("$.tags[1].name").value("2. Token Bucket Admin"))
				.andExpect(jsonPath("$.tags[2].name").value("3. Flow Schedule Admin"))
				.andExpect(jsonPath("$.tags[3].name").value("4. Sample Flow Control - AOP (Test Only)"))
				.andExpect(jsonPath("$.tags[4].name").value("5. Sample External API - Queue-First (Test Only)"))
				.andExpect(jsonPath("$.paths['/flow-control/monitor'].get.tags[0]").value("1. Flow Control Monitor"))
				.andExpect(jsonPath("$.paths['/flow-control/buckets'].get.tags[0]").value("2. Token Bucket Admin"))
				.andExpect(jsonPath("$.paths['/flow-control/buckets'].post").exists())
				.andExpect(jsonPath("$.paths['/flow-control/buckets/{bucketName}'].delete").exists())
				.andExpect(jsonPath("$.paths['/flow-control/buckets/{bucketName}/config'].patch").exists())
				.andExpect(jsonPath("$.paths['/flow-control/buckets/{bucketName}/refill'].post").exists())
				.andExpect(jsonPath("$.paths['/flow-control/buckets/{bucketName}/clear'].post").exists())
				.andExpect(jsonPath("$.paths['/flow-control/schedules'].get.tags[0]").value("3. Flow Schedule Admin"))
				.andExpect(jsonPath("$.paths['/flow-control/schedules'].post").exists())
				.andExpect(jsonPath("$.paths['/flow-control/schedules/{jobName}'].patch").exists())
				.andExpect(jsonPath("$.paths['/flow-control/schedules/{jobName}'].delete").exists())
				.andExpect(jsonPath("$.paths['/flow-control/schedules/sync-now'].post").exists())
				.andExpect(jsonPath("$.paths['/sample/flow-control/requests'].post.tags[0]")
						.value("4. Sample Flow Control - AOP (Test Only)"))
				.andExpect(jsonPath("$.paths['/sample/flow-control/external-api/batch-enqueue'].post.tags[0]")
						.value("5. Sample External API - Queue-First (Test Only)"))
				.andExpect(jsonPath("$.paths['/sample/flow-control/external-api/consume-now'].post.tags[0]")
						.value("5. Sample External API - Queue-First (Test Only)"))
				.andExpect(jsonPath("$.paths['/sample/flow-control/external-api/logs'].get.tags[0]")
						.value("5. Sample External API - Queue-First (Test Only)"))
				.andExpect(jsonPath("$.paths['/sample/flow-control/external-api/logs'].delete.tags[0]")
						.value("5. Sample External API - Queue-First (Test Only)"));

		mockMvc.perform(get("/swagger-ui/index.html"))
				.andExpect(status().isOk())
				.andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML));
	}
}

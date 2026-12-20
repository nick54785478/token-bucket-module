package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.example.demo.application.assembler.TokenBucketAssembler;
import com.example.demo.application.port.out.PayloadSerializerPort;
import com.example.demo.application.shared.dto.queue.PagedQueuedRequestResult;
import com.example.demo.application.shared.dto.queue.QueuedRequestGottenResult;
import com.example.demo.application.shared.dto.bucket.TokenBucketGottenResult;
import com.example.demo.application.shared.dto.bucket.TokenBucketQueriedData;
import com.example.demo.infrastructure.adapter.JacksonPayloadSerializerAdapter;
import com.example.demo.util.DateTransformUtil;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 工具類、組裝器與負載序列化適配器單元測試（DateTransformUtil / TokenBucketAssembler / JacksonPayloadSerializerAdapter）
 */
class UtilClassesTest {

	/**
	 * <pre>
	 * Feature: 日期時間轉換正確性（BUG-06 / BUG-07）
	 *   Scenario: 解析 LocalDateTime 字串與輸出 24 小時制 UTC / LocalDateTime 時間
	 *     Given 下午時段時間 2026-12-09 15:30:45
	 *     When 呼叫 transformStringToLocalDateTime、format(Instant) 與 format(LocalDateTime)
	 *     Then 應正確解析且輸出 15:30:45（24 小時制），空值則安全回傳 null
	 * </pre>
	 */
	@Test
	void shouldParseAndFormat24HourJavaTimeCorrectly() {
		LocalDateTime parsed = DateTransformUtil.transformStringToLocalDateTime(
				DateTransformUtil.DEFAULT_DATE_TIME_PATTERN, "2026-12-09 15:30:45");
		assertThat(parsed).isEqualTo(LocalDateTime.of(2026, 12, 9, 15, 30, 45));
		assertThat(DateTransformUtil.format(DateTransformUtil.DEFAULT_DATE_TIME_PATTERN, parsed))
				.isEqualTo("2026-12-09 15:30:45");

		Instant afternoonUtc = Instant.parse("2026-12-09T15:30:45Z");
		assertThat(DateTransformUtil.format(DateTransformUtil.DEFAULT_DATE_TIME_PATTERN, afternoonUtc))
				.isEqualTo("2026-12-09 15:30:45");
		assertThat(DateTransformUtil.format(DateTransformUtil.DEFAULT_DATE_TIME_PATTERN, (Instant) null))
				.isNull();
		assertThat(DateTransformUtil.transformStringToLocalDateTime(DateTransformUtil.DEFAULT_DATE_TIME_PATTERN, "  "))
				.isNull();
	}

	/**
	 * <pre>
	 * Feature: 原生 Java 監控資料組裝器轉換（BUG-06）
	 *   Scenario: 將令牌桶快照與分頁佇列結果組裝為 TokenBucketQueriedData
	 *     Given 上次補發於 15:00:00Z、間隔 5 分鐘的令牌桶，以及總數 25 筆但當前頁 1 筆的分頁結果
	 *     When 呼叫 TokenBucketAssembler.assembleTokenBucketQueriedData()
	 *     Then 應正確計算下次補發為 15:05:00、requestNum 為總數 25 且完整轉換明細欄位
	 * </pre>
	 */
	@Test
	void shouldAssembleTokenBucketMonitorDataNatively() {
		TokenBucketAssembler assembler = new TokenBucketAssembler();
		Instant lastRefill = Instant.parse("2026-12-09T15:00:00Z");

		TokenBucketGottenResult bucket = new TokenBucketGottenResult(
				"b-uuid", "flow-control", "OrderService", 7, 100, 5, 10, lastRefill);
		QueuedRequestGottenResult item = new QueuedRequestGottenResult(
				"q-uuid", "flow-control", "OrderService", "create-order", "OrderPayload",
				"{\"id\":\"o-1\"}", null, "PENDING", 0, 3, null, lastRefill, lastRefill);
		PagedQueuedRequestResult paged = new PagedQueuedRequestResult(25L, List.of(item));

		TokenBucketQueriedData data = assembler.assembleTokenBucketQueriedData(bucket, paged);
		assertThat(data.getBucketName()).isEqualTo("flow-control");
		assertThat(data.getLastAddedTimePoint()).isEqualTo("2026-12-09 15:00:00");
		assertThat(data.getAddingTimepoint()).isEqualTo("2026-12-09 15:05:00");
		assertThat(data.getTokenNum()).isEqualTo(7);
		assertThat(data.getCapacity()).isEqualTo(100);
		assertThat(data.getRefillIntervalMinutes()).isEqualTo(5);
		assertThat(data.getRefillTokenNum()).isEqualTo(10);
		assertThat(data.getRequestNum()).isEqualTo(25L);
		assertThat(data.getRequestQueueContent()).hasSize(1);
		assertThat(data.getRequestQueueContent().get(0).getUuid()).isEqualTo("q-uuid");
	}

	/**
	 * <pre>
	 * Feature: PayloadSerializerPort 序列化、容錯、型別安全與宿主 ObjectMapper 隔離（BUG-09）
	 *   Scenario: 驗證 Java 8 時間往返、未知欄位容忍、classType 型別安全檢查、清單反序列化與不污染宿主 ObjectMapper
	 *     Given 一個開啟 FAIL_ON_UNKNOWN_PROPERTIES=true 的宿主 ObjectMapper 與以此建立的 JacksonPayloadSerializerAdapter
	 *     When 序列化含 Instant 物件、反序列化含多餘欄位的 JSON、依 classType 反序列化、並測試不相容型別與非法 JSON
	 *     Then 含 Instant 與多餘欄位皆正確還原，宿主 ObjectMapper 設定維持不被修改，不相容型別拋 IllegalArgumentException，非法 JSON 與未知類別拋 IllegalStateException
	 * </pre>
	 */
	@Test
	void shouldSerializeJavaTimeTolerateUnknownFieldsAndEnforceTypeSafetyWithoutMutatingHostMapper() {
		ObjectMapper hostMapper = new ObjectMapper();
		hostMapper.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
		PayloadSerializerPort serializer = new JacksonPayloadSerializerAdapter(hostMapper);

		// 驗證不污染宿主 ObjectMapper 設定
		assertThat(hostMapper.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)).isTrue();

		Instant now = Instant.parse("2026-12-09T15:45:00Z");
		TimePayload original = new TimePayload("id-1", now);

		String json = serializer.serialize(original);
		assertThat(json).contains("2026-12-09T15:45:00Z");

		TimePayload restored = serializer.deserialize(json, TimePayload.class);
		assertThat(restored).isEqualTo(original);

		// 容忍升版後多餘未知欄位
		String evolvedJson = "{\"id\":\"id-2\",\"createdAt\":\"2026-12-09T15:45:00Z\",\"extraField\":\"v2-only\"}";
		TimePayload evolved = serializer.deserialize(evolvedJson, TimePayload.class.getName(), TimePayload.class);
		assertThat(evolved.getId()).isEqualTo("id-2");
		assertThat(evolved.getCreatedAt()).isEqualTo(now);

		// 清單反序列化
		String listJson = serializer.serialize(List.of(original));
		List<TimePayload> restoredList = serializer.deserializeList(listJson, TimePayload.class);
		assertThat(restoredList).containsExactly(original);

		// 型別不相容時於反序列化前拒絕
		assertThatThrownBy(() -> serializer.deserialize("\"hello\"", String.class.getName(), TimePayload.class))
				.isInstanceOf(IllegalArgumentException.class);

		// 找不到類別或非法 JSON 拋出 IllegalStateException
		assertThatThrownBy(() -> serializer.deserialize(json, "com.example.NoSuchClass", Object.class))
				.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> serializer.deserialize("{invalid-json", TimePayload.class))
				.isInstanceOf(IllegalStateException.class);
	}

	@Data
	@NoArgsConstructor
	@AllArgsConstructor
	static class TimePayload {
		private String id;
		private Instant createdAt;
	}
}

package com.example.demo.infrastructure.adapter;

import java.util.List;

import com.example.demo.application.port.out.PayloadSerializerPort;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 基於 Jackson 的負載序列化 Outbound Adapter
 *
 * <p>
 * 實作 {@link PayloadSerializerPort}，由 {@code FlowControlAutoConfiguration} 透過
 * {@code @ConditionalOnMissingBean(PayloadSerializerPort.class)} 條件裝配註冊（不直接掛載 {@code @Component}，
 * 確保宿主子專案自訂實作時零衝突退讓）。
 * </p>
 *
 * <p>
 * 設計重點：
 * </p>
 * <ul>
 * <li>若宿主專案提供 {@link ObjectMapper}，一律透過 {@link ObjectMapper#copy()} 複製後微調，絕不污染宿主全域設定。</li>
 * <li>預設支援 Java 8 時間型別（ISO-8601 格式）並關閉 {@code FAIL_ON_UNKNOWN_PROPERTIES}，確保服務升版增減欄位後仍能相容反序列化舊佇列資料。</li>
 * <li>{@link #deserialize(String, String, Class)} 會在反序列化前先行檢核類別相容性，防範非預期類別實例化風險。</li>
 * </ul>
 */
@Slf4j
public class JacksonPayloadSerializerAdapter implements PayloadSerializerPort {

	private final ObjectMapper objectMapper;

	/**
	 * 建立 Jackson 負載序列化適配器。
	 *
	 * @param hostObjectMapper 宿主專案的 {@link ObjectMapper}（可為 {@code null}，為空時建立內建預設實例）
	 */
	public JacksonPayloadSerializerAdapter(ObjectMapper hostObjectMapper) {
		this.objectMapper = buildIsolatedMapper(hostObjectMapper);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public String serialize(Object target) {
		try {
			return objectMapper.writeValueAsString(target);
		} catch (JsonProcessingException ex) {
			log.error("[PayloadSerializer] JSON 序列化失敗，targetClass={}",
					target == null ? "null" : target.getClass().getName(), ex);
			throw new IllegalStateException("JSON 序列化失敗", ex);
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public <T> T deserialize(String payload, Class<T> targetType) {
		if (payload == null || payload.isBlank()) {
			throw new IllegalArgumentException("待反序列化的 JSON 不可為空白");
		}
		if (targetType == null) {
			throw new IllegalArgumentException("目標型別 targetType 不可為 null");
		}
		try {
			return objectMapper.readValue(payload, targetType);
		} catch (JsonProcessingException ex) {
			log.error("[PayloadSerializer] JSON 反序列化失敗，targetClass={}", targetType.getName(), ex);
			throw new IllegalStateException("JSON 反序列化失敗: " + targetType.getName(), ex);
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public <T> T deserialize(String payload, String classType, Class<T> expectedType) {
		if (payload == null || payload.isBlank()) {
			throw new IllegalArgumentException("待反序列化的 JSON 不可為空白");
		}
		if (classType == null || classType.isBlank()) {
			throw new IllegalArgumentException("目標類別名稱 classType 不可為空白");
		}
		if (expectedType == null) {
			throw new IllegalArgumentException("預期型別 expectedType 不可為 null");
		}

		Class<?> resolvedClass = resolveClass(classType.trim());
		if (!expectedType.isAssignableFrom(resolvedClass)) {
			throw new IllegalArgumentException(
					"型別不相容：預期 " + expectedType.getName() + "，實際為 " + resolvedClass.getName());
		}

		Object deserialized = deserialize(payload, resolvedClass);
		return expectedType.cast(deserialized);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	public <T> List<T> deserializeList(String payload, Class<T> elementType) {
		if (payload == null || payload.isBlank()) {
			throw new IllegalArgumentException("待反序列化的 JSON 陣列不可為空白");
		}
		if (elementType == null) {
			throw new IllegalArgumentException("清單元素型別 elementType 不可為 null");
		}
		try {
			return objectMapper.readValue(
					payload,
					objectMapper.getTypeFactory().constructCollectionType(List.class, elementType));
		} catch (JsonProcessingException ex) {
			log.error("[PayloadSerializer] JSON 陣列反序列化失敗，elementClass={}", elementType.getName(), ex);
			throw new IllegalStateException("JSON 陣列反序列化失敗: " + elementType.getName(), ex);
		}
	}

	private static ObjectMapper buildIsolatedMapper(ObjectMapper hostObjectMapper) {
		if (hostObjectMapper == null) {
			return JsonMapper.builder()
					.findAndAddModules()
					.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
					.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
					.build();
		}

		ObjectMapper cloned = hostObjectMapper.copy();
		cloned.findAndRegisterModules();
		cloned.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
		cloned.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
		return cloned;
	}

	private static Class<?> resolveClass(String className) {
		try {
			ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
			if (contextClassLoader != null) {
				return Class.forName(className, false, contextClassLoader);
			}
			return Class.forName(className);
		} catch (ClassNotFoundException ex) {
			log.error("[PayloadSerializer] 找不到目標反序列化類別 classType={}", className, ex);
			throw new IllegalStateException("找不到目標反序列化類別: " + className, ex);
		}
	}
}

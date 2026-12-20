package com.example.demo.config.autoconfigure;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.quartz.SchedulerFactoryBeanCustomizer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import com.example.demo.application.port.out.PayloadSerializerPort;
import com.example.demo.application.shared.dto.FlowControlRuntimeSettings;
import com.example.demo.config.properties.FlowControlProperties;
import com.example.demo.config.properties.FlowControlProperties.DatabaseDialectMode;
import com.example.demo.infrastructure.adapter.JacksonPayloadSerializerAdapter;
import com.example.demo.infrastructure.quartz.factory.SpringJobFactory;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 流量控制模組 Spring Boot 自動配置類別（Configuration Layer）
 *
 * <p>
 * 透過 {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports} 自動載入，
 * 作為整個模組最外層的組裝入口（The Dirtiest Layer），負責：
 * </p>
 * <ul>
 * <li>綁定外部化配置 {@link FlowControlProperties} 並轉換為內層無耦合的 {@link FlowControlRuntimeSettings}。</li>
 * <li>提供統一 UTC {@link Clock} 與基於 Jackson 的預設 {@link PayloadSerializerPort}。</li>
 * <li>掛載 {@link SpringJobFactory} 至 Quartz {@code SchedulerFactoryBean}，確保排程 Job 支援依賴注入。</li>
 * </ul>
 *
 * <p>
 * 所有 Bean 皆採 {@code @ConditionalOnMissingBean} / {@code @ConditionalOnProperty} 條件裝配，
 * 當宿主子專案自訂同名／同型別 Bean 或設定 {@code flow-control.enabled=false} 時可無縫退讓，確保嵌入零衝突。
 * </p>
 */
@AutoConfiguration
@EnableConfigurationProperties(FlowControlProperties.class)
@ConditionalOnProperty(prefix = "flow-control", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FlowControlAutoConfiguration {

	/**
	 * 由外部化配置 {@link FlowControlProperties} 組裝純資料載體 {@link FlowControlRuntimeSettings}。
	 *
	 * <p>
	 * 透過此轉換隔離 {@code config} 層與內層（{@code application}、{@code presentation}、{@code infrastructure}），
	 * 使內層僅依賴純設定載體而不反向耦合 Spring Boot {@code @ConfigurationProperties}。
	 * </p>
	 *
	 * @param properties 綁定自 {@code flow-control.*} 的外部化屬性配置
	 * @return 不可變的執行期設定載體 {@link FlowControlRuntimeSettings}
	 */
	@Bean
	@ConditionalOnMissingBean(FlowControlRuntimeSettings.class)
	public FlowControlRuntimeSettings flowControlRuntimeSettings(FlowControlProperties properties) {
		return new FlowControlRuntimeSettings(
				properties.isEnabled(),
				properties.getSchedule().getLockTtlSeconds(),
				properties.getSchedule().getProcessingTimeoutSeconds(),
				properties.getSchedule().getRefillToleranceSeconds(),
				properties.getSchedule().getExpiredLockRetentionHours(),
				properties.getDatabase().getDialectMode() == DatabaseDialectMode.MSSQL,
				properties.getAdmin().getMaxCapacityLimit(),
				properties.getSchedule().getDefaultClaimBatchSize(),
				properties.getSchedule().getMinScheduleIntervalSeconds());
	}

	/**
	 * 提供模組全域統一的 UTC 時鐘 Bean。
	 *
	 * <p>
	 * 分散式多節點環境下統一以 UTC 時間基準判斷分散式鎖過期與 Token 補發間隔，避免跨節點時區不一致；
	 * 若宿主專案或測試環境已註冊自訂 {@link Clock}（例如固定時間測試時鐘），則優先沿用宿主實作。
	 * </p>
	 *
	 * @return 系統 UTC {@link Clock}
	 */
	@Bean
	@ConditionalOnMissingBean(Clock.class)
	public Clock flowControlClock() {
		return Clock.systemUTC();
	}

	/**
	 * 建立預設的 {@link PayloadSerializerPort} 實作（{@link JacksonPayloadSerializerAdapter}）。
	 *
	 * <p>
	 * 使用 {@link ObjectProvider} 延遲取得宿主專案的 {@link ObjectMapper} 並透過 {@code copy()} 隔離配置，
	 * 確保不污染宿主全域設定；若宿主專案自訂了 {@link PayloadSerializerPort} Bean（例如改用 Gson 或加入個資加解密），
	 * 本預設實作將自動退讓。
	 * </p>
	 *
	 * @param objectMapperProvider 宿主專案之 {@link ObjectMapper} 提供者
	 * @return {@link PayloadSerializerPort} 實例
	 */
	@Bean
	@ConditionalOnMissingBean(PayloadSerializerPort.class)
	public PayloadSerializerPort payloadSerializerPort(ObjectProvider<ObjectMapper> objectMapperProvider) {
		return new JacksonPayloadSerializerAdapter(objectMapperProvider.getIfAvailable());
	}

	/**
	 * 將自訂的 {@link SpringJobFactory} 掛載至 Quartz {@code SchedulerFactoryBean}。
	 *
	 * <p>
	 * 確保 Quartz 觸發排程建立 Job 實例時，能透過 Spring 容器完成建構子注入與欄位注入。
	 * </p>
	 *
	 * @param springJobFactory 支援 Spring DI 的 Quartz JobFactory
	 * @return Quartz {@link SchedulerFactoryBeanCustomizer}
	 */
	@Bean
	@ConditionalOnBean(SpringJobFactory.class)
	public SchedulerFactoryBeanCustomizer flowControlSchedulerFactoryBeanCustomizer(SpringJobFactory springJobFactory) {
		return schedulerFactoryBean -> schedulerFactoryBean.setJobFactory(springJobFactory);
	}
}

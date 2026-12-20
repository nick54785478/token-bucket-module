package com.example.demo.infrastructure.quartz.factory;

import org.quartz.spi.TriggerFiredBundle;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.scheduling.quartz.SpringBeanJobFactory;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * 支援 Spring 建構子注入與欄位注入的 Quartz JobFactory
 *
 * <p>
 * 繼承 {@link SpringBeanJobFactory} 並委派給 {@link AutowireCapableBeanFactory} 建立或取得 Spring 管理的 Job 實例，
 * 同時相容建構子注入與 {@code @Autowired} 注入。
 * </p>
 */
@Component
@RequiredArgsConstructor
public class SpringJobFactory extends SpringBeanJobFactory {

	private final AutowireCapableBeanFactory beanFactory;

	/**
	 * 建立並完成依賴注入的 Quartz Job 實例。
	 *
	 * @param bundle 排程觸發資訊
	 * @return 完成依賴注入的 Job 實例
	 * @throws Exception 建立實例失敗時拋出
	 */
	@Override
	protected Object createJobInstance(TriggerFiredBundle bundle) throws Exception {
		Class<?> jobClass = bundle.getJobDetail().getJobClass();
		return beanFactory.createBean(jobClass);
	}
}

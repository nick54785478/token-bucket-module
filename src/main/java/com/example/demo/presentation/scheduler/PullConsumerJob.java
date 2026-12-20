package com.example.demo.presentation.scheduler;

import org.quartz.Job;

/**
 * 受管 Pull 消費排程白名單介面（Presentation Layer - Quartz Driving Adapter）
 *
 * <p>
 * 凡實作此介面並註冊為 Spring Bean 的 Pull 消費排程，皆會自動納入 {@code FlowScheduleSynchronizer}
 * 的白名單映射表；後續僅需於資料庫 {@code flow_control_schedule} 表寫入
 * {@code job_type = 'PULL_CONSUMER'} 與對應的 {@code handler_key}，即可跨節點動態啟用與調整排程，
 * 無須再為每支外部 API 手寫額外的 {@code *ScheduleRegistrar}。
 * </p>
 */
public interface PullConsumerJob extends Job {

	/**
	 * 取得本 Pull 消費排程在 {@code flow_control_schedule.handler_key} 對應的唯一白名單鍵值。
	 *
	 * @return 白名單 Handler 鍵值（例如 {@code sample-flow-consume}）
	 */
	String getHandlerKey();
}

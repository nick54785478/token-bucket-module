package com.example.demo.application.shared.dto;

/**
 * 動態排程任務類型白名單（純 Java 列舉）
 *
 * <p>
 * 用於限制資料庫 {@code flow_control_schedule.job_type} 可映射的 Quartz Job 實作類型，
 * 避免直接依任意類別名稱進行反射載入而產生安全風險。
 * </p>
 */
public enum FlowScheduleJobType {

	/** 單一令牌桶例行維護排程（對應 {@code ProcessFlowJob}：回收超時請求 + CAS 原子補發 Token） */
	BUCKET_MAINTAIN,

	/** 令牌桶 Pull 消費排程（依白名單 {@code handlerKey} 對應實作 {@code PullConsumerJob} 之 Spring Bean） */
	PULL_CONSUMER
}

package com.example.demo.application.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 宣告式令牌桶流量控制註解（應用層合約）
 *
 * <p>
 * 可套用於任何 Spring 管理的 Controller／Service（對內限流）或 Outbound Service／Adapter（對外限流）方法上；
 * 對內或對外由註解掛載的位置決定，註解本身專注於令牌桶識別與超限行為配置。
 * </p>
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface FlowControl {

	/** 預設最大失敗重試次數 */
	int DEFAULT_MAX_RETRIES = 3;

	/**
	 * 對應的令牌桶名稱（必填）。
	 */
	String bucket();

	/**
	 * 目標系統名稱（選填，未指定時預設沿用 {@link #bucket()}）。
	 */
	String system() default "";

	/**
	 * 請求事件類型（選填，未指定時預設使用被攔截的方法名稱，供 Pull 消費端識別）。
	 */
	String type() default "";

	/**
	 * Token 不足時的處理策略（預設為排隊 {@link OverflowStrategy#QUEUE}）。
	 */
	OverflowStrategy overflowStrategy() default OverflowStrategy.QUEUE;

	/**
	 * 放行後執行目標方法發生例外時，是否回補 1 個 Token（預設為 {@code true}）。
	 */
	boolean refundOnException() default true;

	/**
	 * 進入佇列後的最大失敗重試次數（達上限時轉為 {@code DEAD} 隔離）。
	 */
	int maxRetries() default DEFAULT_MAX_RETRIES;

	/**
	 * Token 不足時的超限策略
	 */
	enum OverflowStrategy {
		/** 序列化寫入資料庫佇列，等待補發 Token 後由排程拉取消化 */
		QUEUE,
		/** 立即拒絕請求並拋出 FlowControlRejectedException（對應 HTTP 429） */
		REJECT
	}
}

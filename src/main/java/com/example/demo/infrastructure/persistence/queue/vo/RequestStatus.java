package com.example.demo.infrastructure.persistence.queue.vo;

/**
 * 排隊請求處理狀態
 *
 * <ul>
 * <li>{@link #PENDING}：等待排程處理</li>
 * <li>{@link #PROCESSING}：已被單一節點認領處理中（防止跨節點重複消費）</li>
 * <li>{@link #DONE}：已成功處理完畢</li>
 * <li>{@link #ERROR}：處理失敗，尚未達重試上限，可供後續排程重試</li>
 * <li>{@link #DEAD}：已達最大重試次數，停止自動重試（死信隔離）</li>
 * </ul>
 */
public enum RequestStatus {
	PENDING,
	PROCESSING,
	DONE,
	ERROR,
	DEAD
}

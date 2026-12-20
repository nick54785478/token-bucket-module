package com.example.demo.application.shared.dto.bucket;

import java.util.List;

/**
 * 批次流量控制分流結果載體（純應用層 DTO）
 *
 * <p>
 * 供程式化批次入口 {@code TokenBucketCommandService.acquireAndEnqueueBatch(...)} 回傳：
 * 呼叫端可在脫離資料庫交易後，針對 {@link #acquiredItems} 立即呼叫目標外部 API，
 * 其餘超過當下可用配額的 {@link #queuedCount} 筆資料已由底層批次寫入 {@code queued_request}。
 * </p>
 *
 * @param acquiredItems 已成功預扣 Token、可立即執行的請求負載子清單（按原輸入順序）
 * @param queuedCount   因 Token 不足而已批次寫入佇列（{@code PENDING}）的筆數
 * @param <T>           請求負載型別
 */
public record BatchFlowControlPartitionResult<T>(
		List<T> acquiredItems,
		int queuedCount) {
}

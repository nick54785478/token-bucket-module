package com.example.demo.application.shared.dto.queue;

import java.util.List;

/**
 * 排隊請求分頁查詢結果載體（純應用層 DTO，不耦合 Spring Data {@code Page}）
 *
 * @param totalElements 符合條件的總筆數
 * @param content       當前頁明細清單
 */
public record PagedQueuedRequestResult(
		long totalElements,
		List<QueuedRequestGottenResult> content) {
}

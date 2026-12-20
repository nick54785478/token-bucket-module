package com.example.demo.application.port.out;

import java.time.Duration;
import java.util.List;

import com.example.demo.application.shared.command.CreateQueuedRequestCommand;
import com.example.demo.application.shared.dto.queue.PagedQueuedRequestResult;
import com.example.demo.application.shared.dto.queue.QueuedRequestGottenResult;

/**
 * Request Queue 管理 Outbound Port
 *
 * <p>
 * 僅接發應用層 Command 與純 DTO，嚴格隔離底層 JPA Entity 與 Spring Data 技術物件。
 * </p>
 */
public interface RequestQueueManagerPort {

	/**
	 * 從 Queue 取出最早的一筆待處理請求。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 最早待處理請求；若無則回傳 {@code null}
	 */
	QueuedRequestGottenResult dequeueRequest(String bucketName);

	/**
	 * 依桶內現有 Token 數量批次取出待處理請求。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 待處理請求清單（可能為空清單）
	 */
	List<QueuedRequestGottenResult> dequeueRequests(String bucketName);

	/**
	 * 依指定最大數量批次取出待處理請求。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param maxCount   本次最多取出的筆數
	 * @return 待處理請求清單（可能為空清單）
	 */
	List<QueuedRequestGottenResult> dequeueRequests(String bucketName, int maxCount);

	/**
	 * 將單筆請求命令寫入 Queue。
	 *
	 * @param command 建立排隊請求命令
	 */
	void enqueueRequest(CreateQueuedRequestCommand command);

	/**
	 * 將多筆請求命令批次寫入 Queue。
	 *
	 * @param commands 建立排隊請求命令清單
	 */
	void enqueueRequests(List<CreateQueuedRequestCommand> commands);

	/**
	 * 以單一交易與分塊 JDBC Batch 方式將多筆請求命令寫入 Queue，並保留原清單 FIFO 先後順序。
	 *
	 * @param commands 建立排隊請求命令清單
	 * @return 實際寫入佇列的請求筆數
	 */
	int enqueueRequestsBatch(List<CreateQueuedRequestCommand> commands);

	/**
	 * 將指定清單的請求標記為處理中（{@code PROCESSING}）並回傳更新後的快照。
	 *
	 * @param requestIds 欲認領的請求識別碼清單
	 * @return 已標記為 {@code PROCESSING} 的請求清單
	 */
	List<QueuedRequestGottenResult> markProcessing(List<String> requestIds);

	/**
	 * 將單筆請求標記為處理完成（{@code DONE}）。
	 *
	 * @param requestId 請求識別碼
	 */
	void markDone(String requestId);

	/**
	 * 將單筆請求標記為處理失敗（達重試上限時由持久化層自動轉為 {@code DEAD}）。
	 *
	 * @param requestId    請求識別碼
	 * @param errorMessage 錯誤訊息
	 */
	void markError(String requestId, String errorMessage);

	/**
	 * 分頁查詢指定令牌桶內狀態為 {@code PENDING} 的排隊請求。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param page       頁碼（從 0 開始）
	 * @param size       每頁筆數
	 * @return 分頁結果（含總筆數與當前頁明細）
	 */
	PagedQueuedRequestResult findPendingPage(String bucketName, int page, int size);

	/**
	 * 回收超過指定處理時限仍停留在 {@code PROCESSING} 狀態的請求，重置為 {@code PENDING}。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param timeout    超時門檻
	 * @return 回收筆數
	 */
	int recoverTimedOutProcessingRequests(String bucketName, Duration timeout);
}

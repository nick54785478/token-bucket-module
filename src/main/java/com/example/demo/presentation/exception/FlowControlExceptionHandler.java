package com.example.demo.presentation.exception;

import com.example.demo.presentation.rest.FlowScheduleAdminController;
import com.example.demo.presentation.rest.TokenBucketAdminController;
import com.example.demo.presentation.rest.TokenBucketController;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.example.demo.application.shared.exception.FlowControlRejectedException;
import com.example.demo.application.shared.exception.FlowScheduleAlreadyExistsException;
import com.example.demo.application.shared.exception.FlowScheduleNotFoundException;
import com.example.demo.application.shared.exception.TokenBucketAlreadyExistsException;
import com.example.demo.application.shared.exception.TokenBucketNotFoundException;
import com.example.demo.presentation.resource.out.TokenBucketQueriedResource;

import lombok.extern.slf4j.Slf4j;

/**
 * 流量控制模組統一例外處理器
 *
 * <p>
 * 僅攔截本模組專屬例外（{@link TokenBucketNotFoundException}、{@link FlowControlRejectedException}）
 * 與本模組 Controller 參數錯誤，避免干擾宿主子專案的全域例外處理策略。
 * </p>
 */
@Slf4j
@RestControllerAdvice(assignableTypes = {
		TokenBucketController.class,
		TokenBucketAdminController.class,
		FlowScheduleAdminController.class
})
public class FlowControlExceptionHandler {

	/**
	 * 處理查無令牌桶例外，回傳 HTTP 404。
	 *
	 * @param ex 查無令牌桶例外
	 * @return 404 回應載體
	 */
	@ExceptionHandler(TokenBucketNotFoundException.class)
	public ResponseEntity<TokenBucketQueriedResource> handleBucketNotFound(TokenBucketNotFoundException ex) {
		log.warn("[FlowControl] 查詢失敗: {}", ex.getMessage());
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new TokenBucketQueriedResource("404", ex.getMessage(), null));
	}

	/**
	 * 處理查無動態排程定義例外，回傳 HTTP 404。
	 *
	 * @param ex 查無排程例外
	 * @return 404 回應載體
	 */
	@ExceptionHandler(FlowScheduleNotFoundException.class)
	public ResponseEntity<TokenBucketQueriedResource> handleScheduleNotFound(FlowScheduleNotFoundException ex) {
		log.warn("[FlowControl] 查無排程 jobName={}, message={}", ex.getJobName(), ex.getMessage());
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new TokenBucketQueriedResource("404", ex.getMessage(), null));
	}

	/**
	 * 處理令牌桶重複註冊例外，回傳 HTTP 409 Conflict。
	 *
	 * @param ex 令牌桶已存在例外
	 * @return 409 回應載體
	 */
	@ExceptionHandler(TokenBucketAlreadyExistsException.class)
	public ResponseEntity<TokenBucketQueriedResource> handleBucketAlreadyExists(TokenBucketAlreadyExistsException ex) {
		log.warn("[FlowControl] 令牌桶重複註冊 bucket={}, message={}", ex.getBucketName(), ex.getMessage());
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new TokenBucketQueriedResource("409", ex.getMessage(), null));
	}

	/**
	 * 處理動態排程名稱重複例外，回傳 HTTP 409 Conflict。
	 *
	 * @param ex 排程名稱重複例外
	 * @return 409 回應載體
	 */
	@ExceptionHandler(FlowScheduleAlreadyExistsException.class)
	public ResponseEntity<TokenBucketQueriedResource> handleScheduleAlreadyExists(FlowScheduleAlreadyExistsException ex) {
		log.warn("[FlowControl] 排程名稱重複 jobName={}, message={}", ex.getJobName(), ex.getMessage());
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new TokenBucketQueriedResource("409", ex.getMessage(), null));
	}

	/**
	 * 處理流量超限拒絕例外，回傳 HTTP 429 Too Many Requests。
	 *
	 * @param ex 流量超限拒絕例外
	 * @return 429 回應載體
	 */
	@ExceptionHandler(FlowControlRejectedException.class)
	public ResponseEntity<TokenBucketQueriedResource> handleFlowControlRejected(FlowControlRejectedException ex) {
		log.warn("[FlowControl] 流量超限拒絕請求 bucket={}, message={}", ex.getBucketName(), ex.getMessage());
		return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
				.body(new TokenBucketQueriedResource("429", ex.getMessage(), null));
	}

	/**
	 * 處理非法參數例外，回傳 HTTP 400。
	 *
	 * @param ex 非法參數例外
	 * @return 400 回應載體
	 */
	@ExceptionHandler(IllegalArgumentException.class)
	public ResponseEntity<TokenBucketQueriedResource> handleIllegalArgument(IllegalArgumentException ex) {
		log.warn("[FlowControl] 請求參數錯誤: {}", ex.getMessage());
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new TokenBucketQueriedResource("400", ex.getMessage(), null));
	}

	/**
	 * 處理 JSON 格式錯誤或請求主體缺漏例外，回傳 HTTP 400。
	 *
	 * @param ex HTTP 訊息解析例外
	 * @return 400 回應載體
	 */
	@ExceptionHandler(HttpMessageNotReadableException.class)
	public ResponseEntity<TokenBucketQueriedResource> handleMessageNotReadable(HttpMessageNotReadableException ex) {
		log.warn("[FlowControl] 請求內容解析失敗: {}", ex.getMessage());
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new TokenBucketQueriedResource("400", "請求內容格式錯誤或缺少必要欄位", null));
	}
}

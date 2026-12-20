package com.example.demo.presentation.assembler;

import java.util.List;

import org.springframework.stereotype.Component;

import com.example.demo.application.shared.command.CreateTokenBucketCommand;
import com.example.demo.application.shared.command.UpdateTokenBucketConfigCommand;
import com.example.demo.application.shared.dto.bucket.TokenBucketGottenResult;
import com.example.demo.presentation.resource.in.CreateTokenBucketResource;
import com.example.demo.presentation.resource.in.UpdateTokenBucketConfigResource;
import com.example.demo.presentation.resource.out.TokenBucketCreatedResource;
import com.example.demo.presentation.resource.out.TokenBucketDeletedResource;
import com.example.demo.presentation.resource.out.TokenBucketListedResource;
import com.example.demo.presentation.resource.out.TokenBucketUpdatedResource;
import com.example.demo.presentation.resource.out.TokenBucketUpdatedResource.TokenBucketConfigData;
import com.example.demo.util.DateTransformUtil;

/**
 * 令牌桶表現層資源組裝器（Anti-Corruption Layer）
 *
 * <p>
 * 負責表現層 Request/Response Resource 與應用層 Command/Result 之間的純 Java 物件轉換，
 * 確保所有 Resource 維持純資料載體職責，不滲入任何轉換邏輯。
 * </p>
 */
@Component
public class TokenBucketResourceAssembler {

	/**
	 * 將建立新令牌桶請求載體轉換為應用層建立命令物件。
	 *
	 * @param resource 建立令牌桶請求載體
	 * @return 應用層 {@link CreateTokenBucketCommand}
	 * @throws IllegalArgumentException 當 {@code resource} 為 {@code null} 時拋出
	 */
	public CreateTokenBucketCommand toCreateCommand(CreateTokenBucketResource resource) {
		if (resource == null) {
			throw new IllegalArgumentException("請求內容不可為空");
		}
		return CreateTokenBucketCommand.builder()
				.bucketName(resource.getBucketName())
				.system(resource.getSystem())
				.tokenCount(resource.getInitialTokens())
				.capacity(resource.getCapacity())
				.refillIntervalMinutes(resource.getRefillIntervalMinutes())
				.refillAmount(resource.getRefillAmount())
				.build();
	}

	/**
	 * 將應用層建立結果轉換為表現層建立回應載體。
	 *
	 * @param code    回應狀態代碼
	 * @param message 回應說明訊息
	 * @param result  應用層令牌桶狀態結果
	 * @return 表現層 {@link TokenBucketCreatedResource}
	 */
	public TokenBucketCreatedResource toCreatedResource(
			String code,
			String message,
			TokenBucketGottenResult result) {
		return new TokenBucketCreatedResource(code, message, toConfigData(result));
	}

	/**
	 * 將更新令牌桶參數請求載體轉換為應用層命令物件。
	 *
	 * <p>
	 * 若請求未明確傳遞 {@code clampCurrentTokens} 或 {@code resetRefillWindow}，
	 * 一律套用安全預設值 {@code true}。
	 * </p>
	 *
	 * @param bucketName 目標令牌桶名稱
	 * @param resource   請求載體
	 * @return 應用層 {@link UpdateTokenBucketConfigCommand}
	 * @throws IllegalArgumentException 當 {@code resource} 為 {@code null} 時拋出
	 */
	public UpdateTokenBucketConfigCommand toUpdateConfigCommand(
			String bucketName,
			UpdateTokenBucketConfigResource resource) {
		if (resource == null) {
			throw new IllegalArgumentException("請求內容不可為空");
		}
		boolean clamp = resource.getClampCurrentTokens() == null || resource.getClampCurrentTokens();
		boolean resetWindow = resource.getResetRefillWindow() == null || resource.getResetRefillWindow();

		return UpdateTokenBucketConfigCommand.builder()
				.bucketName(bucketName)
				.capacity(resource.getCapacity())
				.refillIntervalMinutes(resource.getRefillIntervalMinutes())
				.refillAmount(resource.getRefillAmount())
				.clampCurrentTokens(clamp)
				.resetRefillWindow(resetWindow)
				.build();
	}

	/**
	 * 將應用層令牌桶查詢結果轉換為表現層更新回應載體。
	 *
	 * @param code    回應狀態代碼
	 * @param message 回應說明訊息
	 * @param result  應用層令牌桶狀態結果
	 * @return 表現層 {@link TokenBucketUpdatedResource}
	 */
	public TokenBucketUpdatedResource toUpdatedResource(
			String code,
			String message,
			TokenBucketGottenResult result) {
		return new TokenBucketUpdatedResource(code, message, toConfigData(result));
	}

	/**
	 * 將刪除結果封裝為表現層刪除回應載體。
	 *
	 * @param code       回應狀態代碼
	 * @param message    回應說明訊息
	 * @param bucketName 已刪除的令牌桶名稱
	 * @return 表現層 {@link TokenBucketDeletedResource}
	 */
	public TokenBucketDeletedResource toDeletedResource(
			String code,
			String message,
			String bucketName) {
		return new TokenBucketDeletedResource(code, message, bucketName);
	}

	private TokenBucketConfigData toConfigData(TokenBucketGottenResult result) {
		if (result == null) {
			return null;
		}
		String formattedLastRefillTime = DateTransformUtil.format(
				DateTransformUtil.DEFAULT_DATE_TIME_PATTERN,
				result.lastRefillTime());
		return new TokenBucketConfigData(
				result.bucketName(),
				result.system(),
				result.tokenCount(),
				result.capacity(),
				result.refillIntervalMinutes(),
				result.refillAmount(),
				formattedLastRefillTime);
	}

	/**
	 * 將已註冊令牌桶名稱清單封裝為表現層回應載體。
	 *
	 * @param code        回應狀態代碼
	 * @param message     回應說明訊息
	 * @param bucketNames 令牌桶名稱清單
	 * @return 表現層 {@link TokenBucketListedResource}
	 */
	public TokenBucketListedResource toListedResource(
			String code,
			String message,
			List<String> bucketNames) {
		return new TokenBucketListedResource(code, message, bucketNames);
	}
}

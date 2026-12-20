package com.example.demo.presentation.resource.out;

import com.example.demo.application.shared.dto.bucket.TokenBucketQueriedData;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 令牌桶監控查詢回應載體（Pure Data Carrier）
 *
 * @param code    回應狀態代碼（例如 {@code 200}、{@code 404}）
 * @param message 回應說明訊息
 * @param data    監控資料明細（失敗時為 {@code null}）
 */
@Schema(description = "令牌桶監控查詢統一回應載體")
public record TokenBucketQueriedResource(
		@Schema(description = "回應狀態代碼", example = "200") String code,
		@Schema(description = "回應說明訊息", example = "查詢成功") String message,
		@Schema(description = "令牌桶監控明細資料") TokenBucketQueriedData data) {

}

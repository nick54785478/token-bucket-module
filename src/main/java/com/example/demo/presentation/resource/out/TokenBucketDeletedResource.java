package com.example.demo.presentation.resource.out;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 令牌桶刪除註銷回應載體（Pure Data Carrier）
 *
 * @param code       回應狀態代碼（例如 {@code 200}）
 * @param message    回應說明訊息
 * @param bucketName 已移除的令牌桶名稱
 */
@Schema(description = "令牌桶移除註銷統一回應載體")
public record TokenBucketDeletedResource(
		@Schema(description = "回應狀態代碼", example = "200") String code,
		@Schema(description = "回應說明訊息", example = "刪除成功") String message,
		@Schema(description = "已移除的令牌桶名稱", example = "flow-control") String bucketName) {
}

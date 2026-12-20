package com.example.demo.presentation.resource.out;

import com.example.demo.presentation.resource.out.TokenBucketUpdatedResource.TokenBucketConfigData;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 令牌桶註冊建立回應載體（Pure Data Carrier）
 *
 * @param code    回應狀態代碼（例如 {@code 201}）
 * @param message 回應說明訊息
 * @param data    新建立之令牌桶設定與執行狀態明細
 */
@Schema(description = "令牌桶註冊建立統一回應載體")
public record TokenBucketCreatedResource(
		@Schema(description = "回應狀態代碼", example = "201") String code,
		@Schema(description = "回應說明訊息", example = "建立成功") String message,
		@Schema(description = "新建立的令牌桶設定與狀態") TokenBucketConfigData data) {
}

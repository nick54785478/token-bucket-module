package com.example.demo.presentation.resource.out;

import java.util.List;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 令牌桶名稱清單回應載體（Pure Data Carrier）
 *
 * <p>
 * 用於回傳目前資料庫中所有已註冊的令牌桶名稱清單。
 * </p>
 *
 * @param code    回應狀態代碼（例如 {@code 200}）
 * @param message 回應說明訊息
 * @param data    已註冊的令牌桶名稱清單
 */
@Schema(description = "已註冊令牌桶清單回應載體")
public record TokenBucketListedResource(
		@Schema(description = "回應狀態代碼", example = "200") String code,
		@Schema(description = "回應說明訊息", example = "查詢成功") String message,
		@Schema(description = "已註冊的令牌桶名稱清單（依字母排序）", example = "[\"flow-control\"]") List<String> data) {
}

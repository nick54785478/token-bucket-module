package com.example.demo.presentation.resource.in;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 手動補充令牌桶 Token 請求載體（Pure Data Carrier）
 *
 * <p>
 * 僅作為表現層 JSON 請求反序列化載體，不含任何轉換或商業邏輯。
 * </p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "手動補充令牌桶 Token 請求載體")
public class RefillTokenBucketResource {

	/** 欲補充的 Token 數量（必須大於 0，實際補發後不超過容量上限） */
	@Schema(description = "欲補充的 Token 數量（必須大於 0，實際補發後不超過容量上限）", example = "10", requiredMode = Schema.RequiredMode.REQUIRED)
	private Integer amount;
}

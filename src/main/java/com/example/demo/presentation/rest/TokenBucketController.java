package com.example.demo.presentation.rest;

import com.example.demo.application.service.TokenBucketQueryService;
import com.example.demo.application.shared.dto.bucket.TokenBucketQueriedData;
import com.example.demo.presentation.resource.out.TokenBucketQueriedResource;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 令牌桶監控查詢 REST Controller
 *
 * <p>
 * 支援透過 {@code flow-control.monitor.enabled} 開關控制，以及透過 {@code flow-control.monitor.base-path}
 * 自訂路徑前綴（預設 {@code /flow-control}），避免嵌入子專案時發生路由衝突。
 * </p>
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("${flow-control.monitor.base-path:/flow-control}")
@ConditionalOnProperty(prefix = "flow-control.monitor", name = "enabled", havingValue = "true", matchIfMissing = true)
@Tag(name = "1. Flow Control Monitor", description = "令牌桶即時水位、補發時點與排隊佇列監控查詢 API")
public class TokenBucketController {

    private final TokenBucketQueryService tokenBucketQueryService;

    /**
     * 取得指定令牌桶的監控資料。
     *
     * @param bucket 令牌桶名稱
     * @return 令牌桶監控結果載體
     */
    @Operation(summary = "查詢指定令牌桶監控狀態", description = "回傳桶內剩餘可用 Token 數、容量上限（capacity）、定時補發間隔分鐘數（refillIntervalMinutes）、每次補發量、上次／下次補發時間（24h UTC）、待處理總筆數及前 10 筆排隊明細。")
    @ApiResponse(responseCode = "200", description = "查詢成功")
    @ApiResponse(responseCode = "400", description = "參數錯誤（bucket 為空白）")
    @ApiResponse(responseCode = "404", description = "查無指定的令牌桶")
    @GetMapping("/monitor")
    public ResponseEntity<TokenBucketQueriedResource> monitor(
            @Parameter(description = "目標令牌桶名稱", example = "flow-control", required = true) @RequestParam String bucket) {
        TokenBucketQueriedData data = tokenBucketQueryService.monitor(bucket);
        return new ResponseEntity<>(new TokenBucketQueriedResource("200", "查詢成功", data), HttpStatus.OK);
    }
}

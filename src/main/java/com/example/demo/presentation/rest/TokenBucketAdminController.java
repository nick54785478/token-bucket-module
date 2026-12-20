package com.example.demo.presentation.rest;

import com.example.demo.application.service.TokenBucketCommandService;
import com.example.demo.application.shared.command.CreateTokenBucketCommand;
import com.example.demo.application.shared.command.UpdateTokenBucketConfigCommand;
import com.example.demo.application.shared.dto.bucket.TokenBucketGottenResult;
import com.example.demo.presentation.assembler.TokenBucketResourceAssembler;
import com.example.demo.presentation.resource.in.CreateTokenBucketResource;
import com.example.demo.presentation.resource.in.RefillTokenBucketResource;
import com.example.demo.presentation.resource.in.UpdateTokenBucketConfigResource;
import com.example.demo.presentation.resource.out.TokenBucketCreatedResource;
import com.example.demo.presentation.resource.out.TokenBucketDeletedResource;
import com.example.demo.presentation.resource.out.TokenBucketListedResource;
import com.example.demo.presentation.resource.out.TokenBucketUpdatedResource;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 令牌桶維運與動態調參 REST Controller
 *
 * <p>
 * 提供執行期動態調整令牌桶容量上限、補發間隔、每次補發量，以及建刪桶、手動補水、緊急清空與清單查詢等控制端點。
 * 預設啟用（可透過 {@code flow-control.admin.enabled=false} 關閉）；路徑前綴可透過
 * {@code flow-control.admin.base-path} 自訂（預設 {@code /flow-control}）。
 * </p>
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("${flow-control.admin.base-path:/flow-control}/buckets")
@ConditionalOnProperty(prefix = "flow-control.admin", name = "enabled", havingValue = "true", matchIfMissing = true)
@Tag(name = "2. Token Bucket Admin", description = "令牌桶註冊建刪、執行期動態調參（高峰縮容／離峰擴容）、手動補水與緊急清空 API")
public class TokenBucketAdminController {

    private final TokenBucketCommandService tokenBucketCommandService;
    private final TokenBucketResourceAssembler tokenBucketResourceAssembler;

    /**
     * 查詢所有已註冊的令牌桶名稱清單。
     *
     * @return 令牌桶名稱清單回應載體
     */
    @Operation(summary = "查詢已註冊令牌桶清單", description = "回傳資料庫中所有已註冊的令牌桶名稱（依字母順序排列）。")
    @ApiResponse(responseCode = "200", description = "查詢成功")
    @GetMapping
    public ResponseEntity<TokenBucketListedResource> listBuckets() {
        List<String> bucketNames = tokenBucketCommandService.listBucketNames();
        return ResponseEntity.ok(tokenBucketResourceAssembler.toListedResource("200", "查詢成功", bucketNames));
    }

    /**
     * 於資料庫註冊建立新的令牌桶，並即時啟用其專屬背景維護排程。
     *
     * @param request 建立令牌桶請求載體
     * @return 建立後的令牌桶狀態回應載體（HTTP 201）
     */
    @Operation(summary = "註冊建立新的令牌桶", description = "將令牌桶設定寫入資料庫 token_bucket 表作為唯一真相來源，並即時為本節點註冊獨立背景維護排程。")
    @ApiResponse(responseCode = "201", description = "建立成功")
    @ApiResponse(responseCode = "400", description = "參數缺漏、不合法或超過 maxCapacityLimit 安全護欄")
    @ApiResponse(responseCode = "409", description = "同名令牌桶已存在，不可重複註冊")
    @PostMapping
    public ResponseEntity<TokenBucketCreatedResource> createBucket(
            @RequestBody CreateTokenBucketResource request) {
        CreateTokenBucketCommand command = tokenBucketResourceAssembler.toCreateCommand(request);
        TokenBucketGottenResult created = tokenBucketCommandService.createBucket(command);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(tokenBucketResourceAssembler.toCreatedResource("201", "建立成功", created));
    }

    /**
     * 從資料庫移除指定令牌桶並註銷對應的獨立背景維護排程。
     *
     * @param bucketName 目標令牌桶名稱
     * @return 刪除結果回應載體
     */
    @Operation(summary = "移除並註銷指定令牌桶", description = "自資料庫刪除令牌桶紀錄，並同步移除本地 Quartz 對應的維護排程。")
    @ApiResponse(responseCode = "200", description = "刪除成功")
    @ApiResponse(responseCode = "404", description = "查無指定的令牌桶")
    @DeleteMapping("/{bucketName}")
    public ResponseEntity<TokenBucketDeletedResource> deleteBucket(
            @Parameter(description = "目標令牌桶名稱", example = "flow-control", required = true) @PathVariable String bucketName) {
        tokenBucketCommandService.deleteBucket(bucketName);
        return ResponseEntity.ok(tokenBucketResourceAssembler.toDeletedResource("200", "刪除成功", bucketName.trim()));
    }

    /**
     * 動態調整指定令牌桶的核心參數（容量上限、補發間隔分鐘數、每次補發量）。
     *
     * @param bucketName 目標令牌桶名稱
     * @param request    更新參數請求載體
     * @return 更新後的令牌桶狀態回應載體
     */
    @Operation(summary = "動態調整令牌桶參數", description = "以單一資料庫原子 UPDATE 更新 capacity、refillIntervalMinutes 與 refillAmount，支援硬／軟縮容裁切與防暴衝重設補發基準，免重啟跨節點生效。")
    @ApiResponse(responseCode = "200", description = "更新成功")
    @ApiResponse(responseCode = "400", description = "參數不合法或超過 maxCapacityLimit 安全護欄")
    @ApiResponse(responseCode = "404", description = "查無指定的令牌桶")
    @PatchMapping("/{bucketName}/config")
    public ResponseEntity<TokenBucketUpdatedResource> updateConfig(
            @Parameter(description = "目標令牌桶名稱", example = "flow-control", required = true) @PathVariable String bucketName,
            @RequestBody UpdateTokenBucketConfigResource request) {
        UpdateTokenBucketConfigCommand command = tokenBucketResourceAssembler.toUpdateConfigCommand(bucketName, request);
        TokenBucketGottenResult result = tokenBucketCommandService.updateBucketConfig(command);
        return ResponseEntity.ok(tokenBucketResourceAssembler.toUpdatedResource("200", "更新成功", result));
    }

    /**
     * 手動為指定令牌桶補充指定數量的 Token（不超過容量上限）。
     *
     * @param bucketName 目標令牌桶名稱
     * @param request    補發數量請求載體
     * @return 補發後的令牌桶狀態回應載體
     */
    @Operation(summary = "手動補充令牌桶 Token", description = "以原子方式為指定令牌桶補充指定數量 Token（不超過容量上限）並更新上次補發時間。")
    @ApiResponse(responseCode = "200", description = "補發成功")
    @ApiResponse(responseCode = "400", description = "補充數量 amount 為空或小於等於 0")
    @ApiResponse(responseCode = "404", description = "查無指定的令牌桶")
    @PostMapping("/{bucketName}/refill")
    public ResponseEntity<TokenBucketUpdatedResource> refill(
            @Parameter(description = "目標令牌桶名稱", example = "flow-control", required = true) @PathVariable String bucketName,
            @RequestBody RefillTokenBucketResource request) {
        if (request == null || request.getAmount() == null) {
            throw new IllegalArgumentException("補充數量 amount 不可為空");
        }
        TokenBucketGottenResult result = tokenBucketCommandService.fillBucketTokens(bucketName, request.getAmount());
        return ResponseEntity.ok(tokenBucketResourceAssembler.toUpdatedResource("200", "補發成功", result));
    }

    /**
     * 手動清空指定令牌桶內所有可用 Token（緊急限流熔斷用）。
     *
     * @param bucketName 目標令牌桶名稱
     * @return 清空後的令牌桶狀態回應載體
     */
    @Operation(summary = "手動清空令牌桶 Token（緊急熔斷）", description = "以原子方式將指定令牌桶內所有剩餘 Token 歸零，不影響其他設定欄位。")
    @ApiResponse(responseCode = "200", description = "清空成功")
    @ApiResponse(responseCode = "404", description = "查無指定的令牌桶")
    @PostMapping("/{bucketName}/clear")
    public ResponseEntity<TokenBucketUpdatedResource> clear(
            @Parameter(description = "目標令牌桶名稱", example = "flow-control", required = true) @PathVariable String bucketName) {
        TokenBucketGottenResult result = tokenBucketCommandService.clearBucketTokens(bucketName);
        return ResponseEntity.ok(tokenBucketResourceAssembler.toUpdatedResource("200", "清空成功", result));
    }
}

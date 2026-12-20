package com.example.demo.presentation.rest;

import com.example.demo.application.port.out.TokenBucketManagerPort;
import com.example.demo.application.service.SampleExternalApiApplicationService;
import com.example.demo.application.service.SampleFlowService;
import com.example.demo.application.shared.dto.sample.SampleExternalApiRequest;
import com.example.demo.application.shared.dto.sample.SampleFlowPayload;
import com.example.demo.presentation.scheduler.SampleExternalApiConsumeJob;
import com.example.demo.presentation.scheduler.SampleFlowConsumeJob;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 流量控制手動測試用 REST API（僅在 {@code flow-control.sample.enabled=true} 時啟用）
 *
 * <p>
 * 提供兩組獨立 OpenAPI Tag 分組的示範驗證端點：
 * </p>
 * <ul>
 * <li><strong>4. Sample Flow Control - AOP (Test Only)</strong>：驗證單筆 {@code @FlowControl} 放行、入隊、異常自動回補與 Pull 重播。</li>
 * <li><strong>5. Sample External API - Queue-First (Test Only)</strong>：驗證外部 API 純入隊削峰批次送件（不觸碰 {@code token_bucket}）與 FIFO 模擬外呼。</li>
 * </ul>
 * <p>
 * 桶水位與排程操作（建刪桶、補發、清空、調參、動態排程 CRUD）統一委由標準管理 API 提供，避免重複端點。
 * </p>
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/sample/flow-control")
@ConditionalOnProperty(prefix = "flow-control.sample", name = "enabled", havingValue = "true")
public class SampleFlowControlController {

    private static final String TAG_SAMPLE_AOP = "4. Sample Flow Control - AOP (Test Only)";
    private static final String TAG_SAMPLE_EXTERNAL_API = "5. Sample External API - Queue-First (Test Only)";

    private final SampleFlowService sampleFlowService;
    private final SampleFlowConsumeJob sampleFlowConsumeJob;
    private final SampleExternalApiApplicationService sampleExternalApiApplicationService;
    private final SampleExternalApiConsumeJob sampleExternalApiConsumeJob;
    private final TokenBucketManagerPort tokenBucketManagerPort;

    /**
     * 送出測試請求（有 Token 立即放行回傳 200；Token 不足入隊回傳 202；simulateFailure=true 拋錯並自動回補 Token 回傳 500）。
     *
     * @param payload 測試請求載體
     * @return 執行結果或排隊受理回應
     */
    @Tag(name = TAG_SAMPLE_AOP)
    @Operation(summary = "送出限流測試請求", description = "有 Token 立即執行回傳 200；Token 不足寫入佇列回傳 202；simulateFailure=true 時拋錯並自動回補 1 個 Token 回傳 500。")
    @ApiResponse(responseCode = "200", description = "有 Token 立即放行並執行完成")
    @ApiResponse(responseCode = "202", description = "Token 不足，已寫入佇列等待 Pull 排程消化")
    @ApiResponse(responseCode = "500", description = "模擬執行失敗並自動回補 1 枚 Token")
    @PostMapping("/requests")
    public ResponseEntity<Map<String, Object>> sendRequest(@RequestBody SampleFlowPayload payload) {
        String result = sampleFlowService.sendRequest(payload);
        int remaining = tokenBucketManagerPort.getAvailableTokenCount(SampleFlowService.DEFAULT_BUCKET);
        if (result == null) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                    "status", "QUEUED",
                    "message", "Token 不足，請求已寫入佇列等待排程消化",
                    "bucket", SampleFlowService.DEFAULT_BUCKET,
                    "remainingTokens", remaining));
        }
        return ResponseEntity.ok(Map.of(
                "status", "EXECUTED",
                "detail", result,
                "bucket", SampleFlowService.DEFAULT_BUCKET,
                "remainingTokens", remaining));
    }

    /**
     * 手動立即觸發一次 {@link SampleFlowConsumeJob} Pull 拉取消化（無需等待 30 秒 Cron 週期）。
     *
     * @return 本輪認領並處理的筆數與剩餘 Token 數
     */
    @Tag(name = TAG_SAMPLE_AOP)
    @Operation(summary = "手動立即觸發 Pull 排程消化", description = "立即執行一輪 SampleFlowConsumeJob Pull 拉取與重播，無需等待排程 Cron。")
    @ApiResponse(responseCode = "200", description = "拉取與重播完成")
    @PostMapping("/consume-now")
    public ResponseEntity<Map<String, Object>> consumeNow() {
        int processedCount = sampleFlowConsumeJob.consumeOnce();
        int remaining = tokenBucketManagerPort.getAvailableTokenCount(SampleFlowService.DEFAULT_BUCKET);
        return ResponseEntity.ok(Map.of(
                "status", "CONSUMED",
                "processedCount", processedCount,
                "bucket", SampleFlowService.DEFAULT_BUCKET,
                "remainingTokens", remaining));
    }

    /**
     * 查詢示範服務的即時放行與排程重播執行歷程。
     *
     * @return 執行歷程清單與總數
     */
    @Tag(name = TAG_SAMPLE_AOP)
    @Operation(summary = "查詢示範執行歷程", description = "查看即時放行與 Pull 重播的執行紀錄。")
    @ApiResponse(responseCode = "200", description = "查詢成功")
    @GetMapping("/logs")
    public ResponseEntity<Map<String, Object>> getExecutionLogs() {
        List<String> logs = sampleFlowService.getExecutionLogs();
        return ResponseEntity.ok(Map.of(
                "count", logs.size(),
                "logs", logs));
    }

    /**
     * 清空示範服務執行歷程。
     *
     * @return 清空結果
     */
    @Tag(name = TAG_SAMPLE_AOP)
    @Operation(summary = "清空示範執行歷程", description = "清除記憶體中的示範執行紀錄。")
    @ApiResponse(responseCode = "200", description = "清空成功")
    @DeleteMapping("/logs")
    public ResponseEntity<Map<String, Object>> clearExecutionLogs() {
        sampleFlowService.clearExecutionLogs();
        return ResponseEntity.ok(Map.of("status", "CLEARED"));
    }

    /**
     * 測試純入隊削峰（Queue-First）：將整批外部 API 請求直接批次入隊，完全不觸碰 {@code token_bucket} 熱點列。
     *
     * @param requests 批次外部 API 請求清單
     * @return 202 Accepted 與實際入隊筆數
     */
    @Tag(name = TAG_SAMPLE_EXTERNAL_API)
    @Operation(summary = "外部 API 純入隊削峰批次送件（Queue-First）", description = "將整批請求以 JDBC Batch 寫入 queued_request（完全不搶佔 token_bucket 行鎖），由已註冊的 Pull 排程依水位平穩呼叫外部 API。")
    @ApiResponse(responseCode = "202", description = "整批請求已寫入佇列等待 Pull 排程依水位消化")
    @PostMapping("/external-api/batch-enqueue")
    public ResponseEntity<Map<String, Object>> batchEnqueueExternalApi(
            @RequestBody List<SampleExternalApiRequest> requests) {
        int queuedCount = sampleExternalApiApplicationService.submitBatchQueueFirst(requests);
        int remaining = tokenBucketManagerPort
                .getAvailableTokenCount(SampleExternalApiApplicationService.EXTERNAL_API_BUCKET);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                "status", "BATCH_QUEUED",
                "bucket", SampleExternalApiApplicationService.EXTERNAL_API_BUCKET,
                "queuedCount", queuedCount,
                "remainingTokens", remaining));
    }

    /**
     * 手動立即觸發一輪 {@link SampleExternalApiConsumeJob} Pull 消費（以 Mock {@code System.out.println} 模擬外呼）。
     *
     * @return 本輪處理筆數與剩餘 Token 數
     */
    @Tag(name = TAG_SAMPLE_EXTERNAL_API)
    @Operation(summary = "手動觸發外部 API Pull 消費消化", description = "立即執行一輪 SampleExternalApiConsumeJob，依桶內剩餘 Token 拉取並以 Mock System.out.println 模擬呼叫外部 API。")
    @ApiResponse(responseCode = "200", description = "本輪拉取與模擬外呼完成")
    @PostMapping("/external-api/consume-now")
    public ResponseEntity<Map<String, Object>> consumeExternalApiNow() {
        int processedCount = sampleExternalApiConsumeJob.consumeOnce();
        int remaining = tokenBucketManagerPort
                .getAvailableTokenCount(SampleExternalApiApplicationService.EXTERNAL_API_BUCKET);
        return ResponseEntity.ok(Map.of(
                "status", "CONSUMED",
                "bucket", SampleExternalApiApplicationService.EXTERNAL_API_BUCKET,
                "processedCount", processedCount,
                "remainingTokens", remaining));
    }

    /**
     * 查詢模擬外部 API 已送出的呼叫歷程。
     *
     * @return 外呼歷程清單與總筆數
     */
    @Tag(name = TAG_SAMPLE_EXTERNAL_API)
    @Operation(summary = "查詢外部 API 模擬外呼歷程", description = "查看由 Pull 排程消化並模擬外呼（System.out.println）的執行紀錄。")
    @ApiResponse(responseCode = "200", description = "查詢成功")
    @GetMapping("/external-api/logs")
    public ResponseEntity<Map<String, Object>> getExternalApiLogs() {
        List<String> logs = sampleExternalApiApplicationService.getDispatchedLogs();
        return ResponseEntity.ok(Map.of(
                "count", logs.size(),
                "logs", logs));
    }

    /**
     * 清空模擬外部 API 呼叫歷程。
     *
     * @return 清空結果
     */
    @Tag(name = TAG_SAMPLE_EXTERNAL_API)
    @Operation(summary = "清空外部 API 模擬外呼歷程", description = "清除記憶體中的模擬外呼紀錄。")
    @ApiResponse(responseCode = "200", description = "清空成功")
    @DeleteMapping("/external-api/logs")
    public ResponseEntity<Map<String, Object>> clearExternalApiLogs() {
        sampleExternalApiApplicationService.clearDispatchedLogs();
        return ResponseEntity.ok(Map.of("status", "CLEARED"));
    }

    /**
     * 處理模擬業務失敗例外，回傳 HTTP 500 並便於檢視 Token 是否已自動回補。
     *
     * @param ex 模擬執行失敗例外
     * @return 500 錯誤回應
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> handleSimulatedFailure(IllegalStateException ex) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                "status", "ERROR",
                "code", "500",
                "message", ex.getMessage()));
    }
}

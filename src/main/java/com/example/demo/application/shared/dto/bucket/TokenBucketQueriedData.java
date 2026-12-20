package com.example.demo.application.shared.dto.bucket;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;

/**
 * 令牌桶監控查詢結果 DTO
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class TokenBucketQueriedData {

    /**
     * 令牌桶名稱
     */
    private String bucketName;

    /**
     * 上次補充 Token 時點（UTC，yyyy-MM-dd HH:mm:ss）
     */
    private String lastAddedTimePoint;

    /**
     * 下次預計補充 Token 時點（UTC，yyyy-MM-dd HH:mm:ss）
     */
    private String addingTimepoint;

    /**
     * 桶中目前剩餘 Token 數量
     */
    private Integer tokenNum;

    /**
     * 令牌桶最大容量上限
     */
    private Integer capacity;

    /**
     * 定時補充 Token 的時間間隔（單位：分鐘）
     */
    private Integer refillIntervalMinutes;

    /**
     * 每次補充的 Token 數量
     */
    private Integer refillTokenNum;

    /**
     * 目前排隊中（PENDING）的請求總數
     */
    private Long requestNum;

    /**
     * 當前分頁內排隊請求明細
     */
    private List<QueueRequestQueriedData> requestQueueContent;

    /**
     * 排隊請求查詢明細 DTO
     */
    @Data
    @AllArgsConstructor
    @NoArgsConstructor
    public static class QueueRequestQueriedData {

        private String uuid;

        private String bucketName;

        private String system;

        private String type;

        private String classType;

        private String content;

        private String errorMessage;

        private String status;

        private Integer retryCount;

        private Integer maxRetries;

        private Instant createdDate;

        private Instant lastUpdatedDate;
    }
}

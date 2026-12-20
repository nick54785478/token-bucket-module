package com.example.demo.application.shared.command;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CreateTokenBucketCommand {

  private String bucketName; // 桶名

  private String system; // 目標系統名稱

  private Integer tokenCount; // 桶中的令牌數量 (T, T, T, T)

  private Integer capacity;  // 桶容量(上限)

  private Integer refillIntervalMinutes;  // 每次補充時間間隔（分鐘）

  private Integer refillAmount;  // 每次補充數量
}

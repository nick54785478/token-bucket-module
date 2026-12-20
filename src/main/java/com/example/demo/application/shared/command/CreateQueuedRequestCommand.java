package com.example.demo.application.shared.command;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 建立請求佇列命令物件
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CreateQueuedRequestCommand {

	private String bucketName;

	private String system;

	private String type;

	private String classType;

	private String content;

	private Integer maxRetries;

}

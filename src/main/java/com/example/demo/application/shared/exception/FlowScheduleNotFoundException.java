package com.example.demo.application.shared.exception;

/**
 * 查無動態排程定義例外（對應 REST HTTP 404 Not Found）
 */
public class FlowScheduleNotFoundException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final String jobName;

	/**
	 * 建立查無排程定義例外。
	 *
	 * @param jobName 查詢不到的排程名稱
	 */
	public FlowScheduleNotFoundException(String jobName) {
		super("查無指定的流量控制排程: " + jobName);
		this.jobName = jobName;
	}

	/**
	 * 取得目標排程名稱。
	 *
	 * @return 排程名稱
	 */
	public String getJobName() {
		return jobName;
	}
}

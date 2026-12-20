package com.example.demo.application.shared.exception;

/**
 * 動態排程名稱重複例外（對應 REST HTTP 409 Conflict）
 */
public class FlowScheduleAlreadyExistsException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final String jobName;

	/**
	 * 建立排程名稱重複例外。
	 *
	 * @param jobName 已存在的排程名稱
	 */
	public FlowScheduleAlreadyExistsException(String jobName) {
		super("流量控制排程名稱已存在，不可重複建立: " + jobName);
		this.jobName = jobName;
	}

	/**
	 * 取得重複的排程名稱。
	 *
	 * @return 排程名稱
	 */
	public String getJobName() {
		return jobName;
	}
}

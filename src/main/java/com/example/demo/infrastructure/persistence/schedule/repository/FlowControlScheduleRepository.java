package com.example.demo.infrastructure.persistence.schedule.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.example.demo.infrastructure.persistence.schedule.entity.FlowControlSchedule;

/**
 * 流量控制動態排程定義資料存取介面
 */
@Repository
public interface FlowControlScheduleRepository extends JpaRepository<FlowControlSchedule, String> {

	/**
	 * 查詢全部排程定義，依 {@code jobName} 字母順序排列。
	 *
	 * @return 排程定義清單
	 */
	List<FlowControlSchedule> findAllByOrderByJobNameAsc();

	/**
	 * 依排程唯一名稱查詢。
	 *
	 * @param jobName 排程唯一名稱
	 * @return 排程定義（不存在時為空）
	 */
	Optional<FlowControlSchedule> findByJobName(String jobName);

	/**
	 * 依綁定令牌桶名稱刪除所有關聯排程定義。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 刪除筆數
	 */
	int deleteByBucketName(String bucketName);
}

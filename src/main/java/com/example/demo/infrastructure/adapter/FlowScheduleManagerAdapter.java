package com.example.demo.infrastructure.adapter;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.example.demo.application.port.out.FlowScheduleManagerPort;
import com.example.demo.application.shared.command.CreateFlowScheduleCommand;
import com.example.demo.application.shared.command.UpdateFlowScheduleCommand;
import com.example.demo.application.shared.dto.schedule.FlowScheduleGottenResult;
import com.example.demo.application.shared.exception.FlowScheduleAlreadyExistsException;
import com.example.demo.infrastructure.persistence.schedule.entity.FlowControlSchedule;
import com.example.demo.infrastructure.persistence.schedule.repository.FlowControlScheduleRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 流量控制動態排程定義管理適配器（Outbound Adapter）
 *
 * <p>
 * 實作 {@link FlowScheduleManagerPort}，負責於基礎設施層轉換 JPA {@link FlowControlSchedule} 實體與
 * 純應用層載體 {@link FlowScheduleGottenResult}。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FlowScheduleManagerAdapter implements FlowScheduleManagerPort {

	private final FlowControlScheduleRepository flowControlScheduleRepository;
	private final Clock clock;

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional(readOnly = true)
	public List<FlowScheduleGottenResult> findAllSchedules() {
		return flowControlScheduleRepository.findAllByOrderByJobNameAsc().stream()
				.map(this::toResult)
				.toList();
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional(readOnly = true)
	public Optional<FlowScheduleGottenResult> findByJobName(String jobName) {
		if (jobName == null || jobName.isBlank()) {
			return Optional.empty();
		}
		return flowControlScheduleRepository.findByJobName(jobName.trim()).map(this::toResult);
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public FlowScheduleGottenResult createSchedule(CreateFlowScheduleCommand command) {
		if (command == null || command.getJobName() == null || command.getJobName().isBlank()) {
			throw new IllegalArgumentException("jobName 不可為空白");
		}
		String trimmedJobName = command.getJobName().trim();
		if (flowControlScheduleRepository.findByJobName(trimmedJobName).isPresent()) {
			throw new FlowScheduleAlreadyExistsException(trimmedJobName);
		}

		FlowControlSchedule entity = new FlowControlSchedule();
		entity.create(command, Instant.now(clock));

		try {
			FlowControlSchedule saved = flowControlScheduleRepository.saveAndFlush(entity);
			log.info("[FlowSchedule] 已於資料庫建立排程定義 jobName={}, bucketName={}, jobType={}, cron={}, enabled={}",
					saved.getJobName(), saved.getBucketName(), saved.getJobType(),
					saved.getCronExpression(), saved.getEnabled());
			return toResult(saved);
		} catch (DataIntegrityViolationException ex) {
			throw new FlowScheduleAlreadyExistsException(trimmedJobName);
		}
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public Optional<FlowScheduleGottenResult> updateSchedule(UpdateFlowScheduleCommand command) {
		if (command == null || command.getJobName() == null || command.getJobName().isBlank()) {
			throw new IllegalArgumentException("jobName 不可為空白");
		}
		String trimmedJobName = command.getJobName().trim();
		Optional<FlowControlSchedule> existingOpt = flowControlScheduleRepository.findByJobName(trimmedJobName);
		if (existingOpt.isEmpty()) {
			return Optional.empty();
		}

		FlowControlSchedule entity = existingOpt.get();
		String prevCron = entity.getCronExpression();
		Boolean prevEnabled = entity.getEnabled();

		entity.update(command, Instant.now(clock));
		FlowControlSchedule saved = flowControlScheduleRepository.saveAndFlush(entity);
		log.info("[FlowSchedule] 已更新排程定義 jobName={}, cron: {} -> {}, enabled: {} -> {}",
				saved.getJobName(), prevCron, saved.getCronExpression(), prevEnabled, saved.getEnabled());
		return Optional.of(toResult(saved));
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public boolean deleteSchedule(String jobName) {
		if (jobName == null || jobName.isBlank()) {
			return false;
		}
		String trimmedJobName = jobName.trim();
		Optional<FlowControlSchedule> existing = flowControlScheduleRepository.findByJobName(trimmedJobName);
		if (existing.isEmpty()) {
			return false;
		}
		flowControlScheduleRepository.delete(existing.get());
		flowControlScheduleRepository.flush();
		log.info("[FlowSchedule] 已自資料庫刪除排程定義 jobName={}", trimmedJobName);
		return true;
	}

	/**
	 * {@inheritDoc}
	 */
	@Override
	@Transactional
	public int deleteSchedulesByBucketName(String bucketName) {
		if (bucketName == null || bucketName.isBlank()) {
			return 0;
		}
		int deleted = flowControlScheduleRepository.deleteByBucketName(bucketName.trim());
		if (deleted > 0) {
			flowControlScheduleRepository.flush();
			log.info("[FlowSchedule] 已隨令牌桶刪除一併清理 {} 筆關聯排程定義 bucketName={}", deleted, bucketName.trim());
		}
		return deleted;
	}

	private FlowScheduleGottenResult toResult(FlowControlSchedule entity) {
		return new FlowScheduleGottenResult(
				entity.getUuid(),
				entity.getJobName(),
				entity.getBucketName(),
				entity.getJobType(),
				entity.getHandlerKey(),
				entity.getCronExpression(),
				Boolean.TRUE.equals(entity.getEnabled()),
				entity.getDescription(),
				entity.getCreatedAt(),
				entity.getUpdatedAt());
	}
}

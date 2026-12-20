package com.example.demo.application.port.out;

import java.time.Duration;

/**
 * 分散式鎖管理 Outbound Port
 */
public interface DistributeLockManagerPort {

	/**
	 * 取得鎖定鍵值。
	 *
	 * @param key 鍵值（通常為桶名或任務名稱）
	 * @return 帶前綴之鎖鍵值
	 */
	default String getLockKey(String key) {
		return "lock:" + key;
	}

	/**
	 * 嘗試取得分散式鎖（若既有鎖已過期則立即搶佔）。
	 *
	 * @param event   任務或令牌桶名稱
	 * @param ownerId 持有者唯一識別碼
	 * @param ttl     鎖存活時間
	 * @return 成功取得鎖回傳 {@code true}，否則回傳 {@code false}
	 */
	boolean acquireLock(String event, String ownerId, Duration ttl);

	/**
	 * 釋放屬於指定持有者的分散式鎖。
	 *
	 * @param key     任務或令牌桶名稱
	 * @param ownerId 持有者唯一識別碼
	 */
	void releaseLock(String key, String ownerId);

	/**
	 * 清除所有超過保留門檻的已過期鎖紀錄。
	 *
	 * @return 清除的筆數
	 */
	int clearAllExpiredLocks();
}

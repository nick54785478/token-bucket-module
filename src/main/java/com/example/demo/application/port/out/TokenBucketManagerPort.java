package com.example.demo.application.port.out;

import java.util.List;
import java.util.Optional;

import com.example.demo.application.shared.command.CreateTokenBucketCommand;
import com.example.demo.application.shared.command.UpdateTokenBucketConfigCommand;
import com.example.demo.application.shared.dto.bucket.TokenBucketGottenResult;

/**
 * Token Bucket 管理 Outbound Port
 *
 * <p>
 * 僅透過純應用層 DTO 與基本型別溝通，不暴露任何 ORM 實體或資料庫技術物件。
 * </p>
 */
public interface TokenBucketManagerPort {

	/**
	 * 建立 Token Bucket（若同名桶已存在則安全略過，具備多節點併發啟動冪等性）。
	 *
	 * @param bucketName            令牌桶名稱
	 * @param system                目標系統名稱
	 * @param tokenCount            初始 Token 數量
	 * @param capacity              Token 容量上限
	 * @param refillIntervalMinutes 補充時間間隔（分鐘）
	 * @param refillAmount          每次補充 Token 數量
	 */
	void generateTokenBucket(String bucketName, String system, Integer tokenCount, Integer capacity,
			Integer refillIntervalMinutes, Integer refillAmount);

	/**
	 * 註冊並建立新的 Token Bucket（若同名桶已存在則明確拋出 {@code TokenBucketAlreadyExistsException}）。
	 *
	 * @param command 建立令牌桶命令物件
	 * @return 新建立完成的令牌桶狀態快照
	 */
	TokenBucketGottenResult createBucket(CreateTokenBucketCommand command);

	/**
	 * 刪除指定名稱的 Token Bucket。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 成功刪除回傳 {@code true}；查無該令牌桶回傳 {@code false}
	 */
	boolean deleteBucket(String bucketName);

	/**
	 * 依名稱查詢令牌桶狀態快照。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 令牌桶查詢結果（若不存在則為空）
	 */
	Optional<TokenBucketGottenResult> findByBucketName(String bucketName);

	/**
	 * 以原子方式消耗單一 Token。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 成功取得 Token 回傳 {@code true}，否則回傳 {@code false}
	 */
	boolean acquireToken(String bucketName);

	/**
	 * 以原子方式批次消耗最多 {@code acquiredCount} 個 Token。
	 *
	 * @param bucketName    令牌桶名稱
	 * @param acquiredCount 欲消耗的 Token 數
	 * @return 實際成功扣除的 Token 數量（可能小於 {@code acquiredCount}）
	 */
	int acquireTokens(String bucketName, int acquiredCount);

	/**
	 * 直接補充指定數量的 Token（並更新上次補發時間，不超過容量上限）。
	 *
	 * @param bucketName 令牌桶名稱
	 * @param fillAmount 補充數量
	 */
	void fillTokens(String bucketName, Integer fillAmount);

	/**
	 * 回補 Token（例如目標方法執行失敗時退還，不變更上次定時補發時間且不超過容量上限）。
	 *
	 * @param bucketName    令牌桶名稱
	 * @param restoreAmount 回補數量
	 */
	void restoreTokens(String bucketName, int restoreAmount);

	/**
	 * 清空桶內所有 Token。
	 *
	 * @param bucketName 令牌桶名稱
	 */
	void clearTokens(String bucketName);

	/**
	 * 依照 {@code refillIntervalMinutes} 計算經過區間並定時補充 Token。
	 *
	 * @param bucketName 令牌桶名稱
	 */
	void fillTokensByInterval(String bucketName);

	/**
	 * 查詢指定令牌桶目前剩餘可用 Token 數量。
	 *
	 * @param bucketName 令牌桶名稱
	 * @return 可用 Token 數；若桶不存在則回傳 {@code 0}
	 */
	int getAvailableTokenCount(String bucketName);

	/**
	 * 以資料庫原子方式動態更新令牌桶核心參數（容量上限、補發間隔、每次補發量），
	 * 並依選項決定是否立即裁切既有 Token 或重設補發時間基準。
	 *
	 * @param command 動態更新令牌桶參數命令物件
	 * @return 更新後的令牌桶狀態快照；若查無對應令牌桶則回傳空
	 */
	Optional<TokenBucketGottenResult> updateBucketConfig(UpdateTokenBucketConfigCommand command);

	/**
	 * 查詢所有已註冊的令牌桶名稱清單。
	 *
	 * @return 令牌桶名稱清單
	 */
	List<String> findAllBucketNames();
}

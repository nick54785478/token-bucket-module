package com.example.demo.application.port.out;

import java.util.List;

/**
 * 請求負載序列化與反序列化 Outbound Port
 *
 * <p>
 * 屬於 Application Layer 的對外技術合約（命名遵循 {@code N + Ver + Port}），將 JSON 序列化框架
 * （如 Jackson、Gson）或客製化加解密實作完全隔離於基礎設施層。宿主子專案可透過自訂
 * {@code PayloadSerializerPort} Bean 無縫覆寫預設實作。
 * </p>
 */
public interface PayloadSerializerPort {

	/**
	 * 將目標物件序列化為字串負載（通常為 JSON 格式）。
	 *
	 * @param target 欲序列化的目標物件
	 * @return 序列化後的字串
	 * @throws IllegalStateException 當序列化過程發生錯誤時拋出
	 */
	String serialize(Object target);

	/**
	 * 將字串負載反序列化為指定型別物件。
	 *
	 * @param payload    序列化的字串負載（不可為空白）
	 * @param targetType 目標反序列化型別（不可為 {@code null}）
	 * @param <T>        目標型別參數
	 * @return 反序列化後的物件實例
	 * @throws IllegalArgumentException 當 {@code payload} 為空白或 {@code targetType} 為 {@code null} 時拋出
	 * @throws IllegalStateException    當負載格式錯誤或無法反序列化為目標型別時拋出
	 */
	<T> T deserialize(String payload, Class<T> targetType);

	/**
	 * 依據佇列中儲存的 {@code classType} 全限定類別名稱安全反序列化並驗證型別相容性。
	 *
	 * <p>
	 * 實作須於反序列化<strong>之前</strong>驗證解析出的類別可指派給 {@code expectedType}，
	 * 避免不相容類別被意外實例化，並減少 Pull 消費者撰寫重複的 {@code Class.forName} 與轉型樣板程式碼。
	 * </p>
	 *
	 * @param payload      序列化的字串負載（不可為空白）
	 * @param classType    完整類別名稱（例如 {@code QueuedRequestGottenResult.classType()}）
	 * @param expectedType 呼叫端預期的目標父型別或具體型別（不可為 {@code null}）
	 * @param <T>          預期型別參數
	 * @return 已通過型別驗證並轉型完成的物件實例
	 * @throws IllegalArgumentException 當參數為空白／{@code null}，或 {@code classType} 與 {@code expectedType} 型別不相容時拋出
	 * @throws IllegalStateException    當找不到對應類別或反序列化失敗時拋出
	 */
	<T> T deserialize(String payload, String classType, Class<T> expectedType);

	/**
	 * 將陣列格式字串負載反序列化為指定元素型別的清單。
	 *
	 * @param payload     序列化的陣列字串負載（不可為空白）
	 * @param elementType 清單元素型別（不可為 {@code null}）
	 * @param <T>         元素型別參數
	 * @return 反序列化後的物件清單
	 * @throws IllegalArgumentException 當 {@code payload} 為空白或 {@code elementType} 為 {@code null} 時拋出
	 * @throws IllegalStateException    當陣列格式錯誤或無法反序列化時拋出
	 */
	<T> List<T> deserializeList(String payload, Class<T> elementType);
}

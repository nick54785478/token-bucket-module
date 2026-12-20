package com.example.demo.util;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

import org.apache.commons.lang3.StringUtils;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * 日期時間轉換工具類（純 {@code java.time} 無狀態靜態工具）
 *
 * <p>
 * 全面採用執行緒安全的 {@link DateTimeFormatter} 進行 UTC {@link Instant} 與 {@link LocalDateTime} 格式化與解析，
 * 不依賴非執行緒安全的舊式 {@code Date} / {@code Calendar} / {@code SimpleDateFormat}。
 * </p>
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class DateTransformUtil {

	/** 預設 24 小時制日期時間格式 */
	public static final String DEFAULT_DATE_TIME_PATTERN = "yyyy-MM-dd HH:mm:ss";

	/**
	 * 將 {@link Instant} 依指定格式與時區格式化為字串。
	 *
	 * @param pattern 格式樣板（例如 {@code yyyy-MM-dd HH:mm:ss}）
	 * @param instant 時間點（UTC）
	 * @param zoneId  目標時區（為 {@code null} 時預設 {@link ZoneOffset#UTC}）
	 * @return 格式化字串；若 {@code instant} 為 {@code null} 則回傳 {@code null}
	 */
	public static String format(String pattern, Instant instant, ZoneId zoneId) {
		if (instant == null) {
			return null;
		}
		ZoneId effectiveZone = zoneId == null ? ZoneOffset.UTC : zoneId;
		return DateTimeFormatter.ofPattern(pattern).withZone(effectiveZone).format(instant);
	}

	/**
	 * 將 {@link Instant} 依 UTC 時區格式化為字串。
	 *
	 * @param pattern 格式樣板
	 * @param instant 時間點（UTC）
	 * @return 格式化字串；若 {@code instant} 為 {@code null} 則回傳 {@code null}
	 */
	public static String format(String pattern, Instant instant) {
		return format(pattern, instant, ZoneOffset.UTC);
	}

	/**
	 * 將 {@link LocalDateTime} 轉換為字串。
	 *
	 * @param pattern       格式樣板
	 * @param localDateTime 本地日期時間
	 * @return 格式化字串；若 {@code localDateTime} 為 {@code null} 則回傳 {@code null}
	 */
	public static String format(String pattern, LocalDateTime localDateTime) {
		if (localDateTime == null) {
			return null;
		}
		return localDateTime.format(DateTimeFormatter.ofPattern(pattern));
	}

	/**
	 * 將日期時間字串依指定格式解析為 {@link LocalDateTime}。
	 *
	 * @param pattern 格式樣板
	 * @param date    日期時間字串
	 * @return 解析後的 {@link LocalDateTime}；若字串為空白則回傳 {@code null}
	 */
	public static LocalDateTime transformStringToLocalDateTime(String pattern, String date) {
		if (StringUtils.isBlank(date)) {
			return null;
		}
		return LocalDateTime.parse(date, DateTimeFormatter.ofPattern(pattern));
	}
}

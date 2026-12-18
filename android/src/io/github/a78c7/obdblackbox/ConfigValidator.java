package io.github.a78c7.obdblackbox;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 纯 Java 配置与路径校验工具（无 Android 依赖，便于直接执行 JVM 单元测试）。
 */
public final class ConfigValidator {

    private static final Pattern MAC_PATTERN = Pattern.compile("^([0-9A-F]{2}:){5}[0-9A-F]{2}$");
    private static final Pattern SAFE_FILE_PATTERN = Pattern.compile("^[0-9A-Za-z._-]{1,96}$");

    private ConfigValidator() {
    }

    /** 规范化蓝牙 MAC 地址（自动转大写、去除首尾空格）；非法时返回空串。 */
    public static String normalizeMac(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim().toUpperCase(Locale.US).replace('-', ':');
        return MAC_PATTERN.matcher(cleaned).matches() ? cleaned : "";
    }

    public static boolean isValidMac(String raw) {
        return !normalizeMac(raw).isEmpty();
    }

    /** 规范化 HTTPS 服务器根地址（去除末尾多余斜杠）；仅放行合法 https:// 地址。 */
    public static String normalizeHttpsUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.length() <= "https://".length()) return "";
        String low = s.toLowerCase(Locale.US);
        if (!low.startsWith("https://")) return "";
        String hostPart = s.substring("https://".length());
        if (hostPart.isEmpty() || hostPart.startsWith("/") || hostPart.contains(" ")) {
            return "";
        }
        return s;
    }

    public static boolean isValidHttpsUrl(String raw) {
        return !normalizeHttpsUrl(raw).isEmpty();
    }

    /** 校验导出/分享文件名，严防路径穿越（拒绝 ..、斜杠或非法扩展名）。 */
    public static boolean isSafeExportFileName(String name) {
        if (name == null || name.isEmpty()) return false;
        if (name.contains("..") || name.contains("/") || name.contains("\\")) return false;
        if (!SAFE_FILE_PATTERN.matcher(name).matches()) return false;
        String low = name.toLowerCase(Locale.US);
        return low.endsWith(".csv") || low.endsWith(".json");
    }

    /** 校验打包导出归档文件名（仅允许 cache/exports 下的安全 .zip 文件名）。 */
    public static boolean isSafeArchiveFileName(String name) {
        if (name == null || name.isEmpty()) return false;
        if (name.contains("..") || name.contains("/") || name.contains("\\")) return false;
        if (!SAFE_FILE_PATTERN.matcher(name).matches()) return false;
        return name.toLowerCase(Locale.US).endsWith(".zip");
    }

    /** 清理设备标识头（X-Device），仅保留可见 ASCII 安全字符。 */
    public static String sanitizeDeviceTag(String raw, String fallback) {
        if (raw == null) return fallback;
        String cleaned = raw.trim().replaceAll("[^0-9A-Za-z._-]", "_");
        if (cleaned.length() > 48) cleaned = cleaned.substring(0, 48);
        return cleaned.isEmpty() ? fallback : cleaned;
    }
}

package io.github.a78c7.obdblackbox;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * 运行期用户配置中心（零编译期写死 URL/Token/MAC）：
 * 默认以「纯本地模式」开箱即用，用户可在 App 内自由绑定 BLE/SPP 适配器，
 * 或按需配置自己的私有 HTTPS 接收服务器地址与鉴权 Token。
 */
public final class AppConfig {

    public static final String PREFS_NAME = "obd_blackbox_prefs";

    public static final String TRANSPORT_AUTO = "auto";
    public static final String TRANSPORT_BLE = "ble";
    public static final String TRANSPORT_SPP = "spp";

    private static final String KEY_ADAPTER_MAC = "adapter_mac";
    private static final String KEY_ADAPTER_NAME = "adapter_name";
    private static final String KEY_ADAPTER_SVC_UUID = "adapter_svc_uuid";
    private static final String KEY_TRANSPORT_MODE = "transport_mode";

    private static final String KEY_CLOUD_ENABLED = "cloud_enabled";
    private static final String KEY_SERVER_URL = "server_url";
    private static final String KEY_AUTH_TOKEN = "auth_token";
    private static final String KEY_DEVICE_TAG = "device_tag";

    private static final String KEY_AUTO_WAKE = "auto_wake_enabled";
    private static final String KEY_BURST_MODE = "burst_mode_enabled";
    private static final String KEY_LAST_TRIP_SUMMARY = "last_trip_summary";

    private AppConfig() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static String getAdapterMac(Context ctx) {
        return ConfigValidator.normalizeMac(prefs(ctx).getString(KEY_ADAPTER_MAC, ""));
    }

    public static String getAdapterName(Context ctx) {
        String name = prefs(ctx).getString(KEY_ADAPTER_NAME, "");
        return name == null ? "" : name.trim();
    }

    public static String getAdapterServiceUuid(Context ctx) {
        String u = prefs(ctx).getString(KEY_ADAPTER_SVC_UUID, "");
        return u == null ? "" : u.trim();
    }

    public static boolean hasBoundAdapter(Context ctx) {
        return !getAdapterMac(ctx).isEmpty();
    }

    public static void saveBoundAdapter(Context ctx, String mac, String name, String serviceUuid) {
        String norm = ConfigValidator.normalizeMac(mac);
        if (norm.isEmpty()) return;
        prefs(ctx).edit()
                .putString(KEY_ADAPTER_MAC, norm)
                .putString(KEY_ADAPTER_NAME, name == null ? "" : name.trim())
                .putString(KEY_ADAPTER_SVC_UUID, serviceUuid == null ? "" : serviceUuid.trim())
                .apply();
    }

    public static void clearBoundAdapter(Context ctx) {
        prefs(ctx).edit()
                .remove(KEY_ADAPTER_MAC)
                .remove(KEY_ADAPTER_NAME)
                .remove(KEY_ADAPTER_SVC_UUID)
                .apply();
    }

    public static String getTransportMode(Context ctx) {
        String m = prefs(ctx).getString(KEY_TRANSPORT_MODE, TRANSPORT_AUTO);
        if (TRANSPORT_BLE.equals(m) || TRANSPORT_SPP.equals(m)) return m;
        return TRANSPORT_AUTO;
    }

    public static void setTransportMode(Context ctx, String mode) {
        if (!TRANSPORT_BLE.equals(mode) && !TRANSPORT_SPP.equals(mode)) {
            mode = TRANSPORT_AUTO;
        }
        prefs(ctx).edit().putString(KEY_TRANSPORT_MODE, mode).apply();
    }

    public static boolean isCloudEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_CLOUD_ENABLED, false);
    }

    public static void setCloudEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_CLOUD_ENABLED, enabled).apply();
    }

    public static String getServerUrl(Context ctx) {
        return ConfigValidator.normalizeHttpsUrl(prefs(ctx).getString(KEY_SERVER_URL, ""));
    }

    public static void setServerUrl(Context ctx, String url) {
        prefs(ctx).edit().putString(KEY_SERVER_URL, ConfigValidator.normalizeHttpsUrl(url)).apply();
    }

    public static String getAuthToken(Context ctx) {
        String t = prefs(ctx).getString(KEY_AUTH_TOKEN, "");
        return t == null ? "" : t.trim();
    }

    public static void setAuthToken(Context ctx, String token) {
        prefs(ctx).edit().putString(KEY_AUTH_TOKEN, token == null ? "" : token.trim()).apply();
    }

    public static String getDeviceTag(Context ctx) {
        String fallback = ConfigValidator.sanitizeDeviceTag("Android_" + Build.MODEL, "Android_OBD");
        return ConfigValidator.sanitizeDeviceTag(prefs(ctx).getString(KEY_DEVICE_TAG, ""), fallback);
    }

    public static void setDeviceTag(Context ctx, String tag) {
        String cleaned = tag == null ? "" : tag.trim();
        prefs(ctx).edit().putString(KEY_DEVICE_TAG, cleaned).apply();
    }

    /** 仅当用户开启云端同步且已填妥合法 HTTPS 地址与 Token 时返回 true；否则工作在纯本地模式。 */
    public static boolean isCloudReady(Context ctx) {
        return isCloudEnabled(ctx)
                && !getServerUrl(ctx).isEmpty()
                && !getAuthToken(ctx).isEmpty();
    }

    public static boolean isAutoWakeEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO_WAKE, true);
    }

    public static void setAutoWakeEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_AUTO_WAKE, enabled).apply();
    }

    public static boolean isBurstModeEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_BURST_MODE, true);
    }

    public static void setBurstModeEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_BURST_MODE, enabled).apply();
    }

    public static String getLastTripSummary(Context ctx) {
        String s = prefs(ctx).getString(KEY_LAST_TRIP_SUMMARY, "");
        return s == null ? "" : s.trim();
    }

    public static void saveLastTripSummary(Context ctx, String summary) {
        prefs(ctx).edit().putString(KEY_LAST_TRIP_SUMMARY, summary == null ? "" : summary.trim()).apply();
    }
}

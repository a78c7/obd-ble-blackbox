package io.github.a78c7.obdblackbox;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 私有云 HTTPS 同步组件（纯标准 HttpURLConnection，零第三方依赖）：
 * - 在「纯本地模式」(!AppConfig.isCloudReady) 下完全静默跳过网络请求；
 * - 全程加锁防止定时上传、熄火上传与 JobScheduler 并发重复上传；
 * - 严格校验远端下发的 uds_channels (id 与 4 位 Hex DID)，防止非法通道注入；
 * - 遇到断网连接超时立即快速退出交由 JobScheduler 补传，不串行卡顿。
 */
public final class Uploader {

    private static final String KEY_UDS_JSON = "uds_channels_json";
    private static final String KEY_COUNTED_TRIPS = "counted_uploaded_trips";
    private static final int MAX_SYNCED_LOCAL_CACHE = 50;
    private static final Object UPLOAD_LOCK = new Object();

    private Uploader() {
    }

    public static String checkHealth(Context ctx) {
        if (!AppConfig.isCloudEnabled(ctx)) {
            return "纯本地模式（未启用云端上传）";
        }
        if (!AppConfig.isCloudReady(ctx)) {
            return "配置不完整：请检查 HTTPS 地址与 Token";
        }
        HttpURLConnection conn = null;
        try {
            conn = openConn(ctx, "/health", "GET");
            int code = conn.getResponseCode();
            String body = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
            return "HTTP " + code + (body.isEmpty() ? "" : " " + body);
        } catch (Exception e) {
            return "连接失败: " + e.getMessage();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 拉取远端 channels.json 中的 uds_channels 列表并缓存至本地；纯本地模式下返回本地缓存（默认空）。 */
    public static List<ObdProtocol.UdsChannel> syncUdsConfig(Context ctx) {
        if (AppConfig.isCloudReady(ctx)) {
            HttpURLConnection conn = null;
            try {
                conn = openConn(ctx, "/config", "GET");
                if (conn.getResponseCode() == 200) {
                    String body = readStream(conn.getInputStream());
                    JSONObject root = new JSONObject(body);
                    JSONArray uds = root.optJSONArray("uds_channels");
                    if (uds != null) {
                        ctx.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE)
                                .edit().putString(KEY_UDS_JSON, uds.toString()).apply();
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return loadCachedUds(ctx);
    }

    public static List<ObdProtocol.UdsChannel> loadCachedUds(Context ctx) {
        List<ObdProtocol.UdsChannel> list = new ArrayList<>();
        SharedPreferences sp = ctx.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_UDS_JSON, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String id = o.optString("id", "").trim();
                String did = o.optString("did", "").trim();
                String tx = o.optString("tx", "7E0").trim();
                String rx = o.optString("rx", "7E8").trim();
                int byteOffset = o.optInt("byte_offset", 0);
                int byteLen = o.optInt("byte_len", 0);
                if (id.matches("^[0-9A-Za-z_]{1,48}$") && did.matches("^[0-9A-Fa-f]{4}$")) {
                    try {
                        list.add(new ObdProtocol.UdsChannel(
                                id,
                                did,
                                o.optDouble("scale", 1.0),
                                o.optDouble("offset", 0.0),
                                o.optBoolean("signed", false),
                                tx,
                                rx,
                                byteOffset,
                                byteLen
                        ));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static boolean uploadProbe(Context ctx, String probeId, String jsonBody) {
        if (!AppConfig.isCloudReady(ctx)) return false;
        HttpURLConnection conn = null;
        try {
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn = openConn(ctx, "/probe", "POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("X-Probe-Id", probeId);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 线程安全上传所有未同步或已更新的行程 CSV，返回本次成功上传的趟数。
     * 纯本地模式直接返回 0；遇到首个网络超时立刻快速终止交由 JobScheduler 重试。
     */
    public static int uploadPendingTrips(Context ctx, File tripsDir, String activeTripName) {
        synchronized (UPLOAD_LOCK) {
            if (!AppConfig.isCloudReady(ctx)) return 0;
            if (tripsDir == null || !tripsDir.exists()) return 0;
            File[] files = tripsDir.listFiles((dir, name) -> name.endsWith(".csv"));
            if (files == null || files.length == 0) return 0;
            Arrays.sort(files);

            SharedPreferences sp = ctx.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE);
            Set<String> counted = new HashSet<>(sp.getStringSet(KEY_COUNTED_TRIPS, new HashSet<>()));
            boolean countedChanged = false;

            int okCount = 0;
            for (File csv : files) {
                if (csv.length() < 60) continue;
                boolean isActive = csv.getName().equals(activeTripName);
                File marker = new File(tripsDir, csv.getName() + ".synced");
                // 将 active/final 状态纳入签名，确保熄火封存终版必发一次 final 同步（触发服务端终版摘要 Webhook）
                String sig = csv.length() + "_" + csv.lastModified() + "_" + (isActive ? "active" : "final");
                boolean alreadySynced = marker.exists() && sig.equals(readSmallFile(marker));

                if (!alreadySynced) {
                    int rc = uploadCsvFile(ctx, csv, isActive);
                    if (rc == 200) {
                        okCount++;
                        writeSmallFile(marker, sig);
                        alreadySynced = true;
                    } else if (rc < 0) {
                        // 断网/超时，立刻快速退出循环交由 JobScheduler 稍后补传
                        break;
                    }
                }

                // 只要行程已封存（非 active）且已同步，确保精确计入 uploadedTrips 一次，绝不因提前增量同步而漏计
                if (alreadySynced && !isActive && !counted.contains(csv.getName())) {
                    counted.add(csv.getName());
                    countedChanged = true;
                }
            }

            if (countedChanged) {
                sp.edit().putStringSet(KEY_COUNTED_TRIPS, counted).apply();
            }
            pruneOldSyncedCache(tripsDir, activeTripName);
            return okCount;
        }
    }

    public static boolean hasPendingTrips(Context ctx, File tripsDir) {
        if (!AppConfig.isCloudReady(ctx)) return false;
        if (tripsDir == null || !tripsDir.exists()) return false;
        File[] files = tripsDir.listFiles((dir, name) -> name.endsWith(".csv"));
        if (files == null) return false;
        for (File csv : files) {
            if (csv.length() < 60) continue;
            File marker = new File(tripsDir, csv.getName() + ".synced");
            String sig = csv.length() + "_" + csv.lastModified() + "_final";
            if (!marker.exists() || !sig.equals(readSmallFile(marker))) {
                return true;
            }
        }
        return false;
    }

    public static int getUploadedCount(Context ctx) {
        Set<String> s = ctx.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE)
                .getStringSet(KEY_COUNTED_TRIPS, null);
        return s == null ? 0 : s.size();
    }

    /** 仅在云端同步模式下清理超过上限的最旧已同步本地副本，纯本地模式绝不自动删文件。 */
    private static void pruneOldSyncedCache(File tripsDir, String activeTripName) {
        File[] files = tripsDir.listFiles((dir, name) -> name.endsWith(".csv"));
        if (files == null || files.length <= MAX_SYNCED_LOCAL_CACHE) return;
        Arrays.sort(files);
        int toRemove = files.length - MAX_SYNCED_LOCAL_CACHE;
        for (File csv : files) {
            if (toRemove <= 0) break;
            if (csv.getName().equals(activeTripName)) continue;
            File marker = new File(tripsDir, csv.getName() + ".synced");
            if (marker.exists()) {
                //noinspection ResultOfMethodCallIgnored
                csv.delete();
                //noinspection ResultOfMethodCallIgnored
                marker.delete();
                toRemove--;
            }
        }
    }

    /** 流式上传行程 CSV（恒定 8 KB 内存占用，避免长途大文件 OOM）；网络不可达/超时返回 -1。 */
    private static int uploadCsvFile(Context ctx, File csv, boolean isActive) {
        HttpURLConnection conn = null;
        try {
            long snapLen = csv.length();
            if (snapLen <= 0) return -1;
            String tripId = csv.getName().replace(".csv", "");
            conn = openConn(ctx, "/upload", "POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "text/csv; charset=utf-8");
            conn.setRequestProperty("X-Trip-Id", tripId);
            conn.setRequestProperty("X-Upload-Mode", "replace");
            conn.setRequestProperty("X-Trip-State", isActive ? "active" : "final");
            conn.setFixedLengthStreamingMode(snapLen);
            try (FileInputStream fis = new FileInputStream(csv);
                 OutputStream os = conn.getOutputStream()) {
                byte[] buf = new byte[8192];
                long remaining = snapLen;
                while (remaining > 0) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    int n = fis.read(buf, 0, toRead);
                    if (n < 0) {
                        throw new java.io.EOFException("CSV truncated during upload");
                    }
                    os.write(buf, 0, n);
                    remaining -= n;
                }
                os.flush();
            }
            return conn.getResponseCode();
        } catch (Exception e) {
            return -1;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static HttpURLConnection openConn(Context ctx, String suffix, String method) throws Exception {
        String baseUrl = AppConfig.getServerUrl(ctx);
        if (baseUrl.isEmpty()) {
            throw new IllegalStateException("Server URL not configured");
        }
        URL url = new URL(baseUrl + suffix);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("X-OBD-Token", AppConfig.getAuthToken(ctx));
        conn.setRequestProperty("X-Device", AppConfig.getDeviceTag(ctx));
        return conn;
    }

    private static String readStream(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toString("UTF-8");
    }

    private static byte[] readFileBytes(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(f.length(), 1024 * 1024));
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static String readSmallFile(File f) {
        try {
            return new String(readFileBytes(f), StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static void writeSmallFile(File f, String content) {
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(content.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }
}

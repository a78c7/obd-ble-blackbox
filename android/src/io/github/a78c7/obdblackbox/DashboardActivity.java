package io.github.a78c7.obdblackbox;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 零耗电离线行车档案看板（纯本机 WebView + 严格只读 JS 桥）：
 * - 直接加载打包在 APK 内的 viewer.html（无外网依赖、不开局域网端口、退出即销毁）；
 * - 仅允许按严格白名单文件名只读访问本应用私有目录 trips/*.csv 与 probes/*.json。
 */
public class DashboardActivity extends Activity {

    private static final String ASSET_URL = "file:///android_asset/viewer.html";
    private static final Pattern SAFE_CSV = Pattern.compile("^[0-9A-Za-z._-]{1,80}\\.csv$");
    private static final Pattern SAFE_JSON = Pattern.compile("^[0-9A-Za-z._-]{1,80}\\.json$");
    private static final int MAX_TRIP_BYTES = 6 * 1024 * 1024;
    private static final int MAX_PROBE_BYTES = 512 * 1024;

    private WebView webView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#F4F7FB"));

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String u = request != null && request.getUrl() != null ? request.getUrl().toString() : "";
                return !ASSET_URL.equals(u);
            }
        });

        webView.addJavascriptInterface(new OfflineBridge(), "AndroidOBD");
        setContentView(webView);
        webView.loadUrl(ASSET_URL);
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.removeJavascriptInterface("AndroidOBD");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    private final class OfflineBridge {
        @JavascriptInterface
        public String listFiles() {
            JSONObject out = new JSONObject();
            try {
                out.put("trips", listNames(new File(getFilesDir(), "trips"), ".csv"));
                out.put("probes", listNames(new File(getFilesDir(), "probes"), ".json"));
            } catch (Exception ignored) {
            }
            return out.toString();
        }

        @JavascriptInterface
        public String readTrip(String name) {
            if (name == null || !SAFE_CSV.matcher(name).matches() || name.contains("..")) return "";
            return readBoundedUtf8(new File(new File(getFilesDir(), "trips"), name), MAX_TRIP_BYTES);
        }

        @JavascriptInterface
        public String readProbe(String name) {
            if (name == null || !SAFE_JSON.matcher(name).matches() || name.contains("..")) return "";
            return readBoundedUtf8(new File(new File(getFilesDir(), "probes"), name), MAX_PROBE_BYTES);
        }

        @JavascriptInterface
        public String getLocale() {
            return Locale.getDefault().getLanguage();
        }

        @JavascriptInterface
        public void close() {
            runOnUiThread(DashboardActivity.this::finish);
        }
    }

    private static JSONArray listNames(File dir, String suffix) {
        JSONArray arr = new JSONArray();
        if (!dir.isDirectory()) return arr;
        File[] files = dir.listFiles((d, n) -> n.endsWith(suffix));
        if (files == null || files.length == 0) return arr;
        Arrays.sort(files, Collections.reverseOrder());
        int limit = Math.min(files.length, 60);
        for (int i = 0; i < limit; i++) {
            arr.put(files[i].getName());
        }
        return arr;
    }

    private static String readBoundedUtf8(File file, int maxBytes) {
        if (!file.isFile()) return "";
        long len = file.length();
        if (len <= 0 || len > maxBytes) return "";
        byte[] buf = new byte[(int) len];
        try (FileInputStream fis = new FileInputStream(file)) {
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r <= 0) break;
                off += r;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}

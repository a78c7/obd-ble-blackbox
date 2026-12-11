package io.github.a78c7.obdblackbox;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 明亮浅色高明度极简黑匣子主看板：
 * - 支持开箱即用的「纯本地模式」（录 CSV / 摸底 JSON 并一键系统分享导出）及可选「私有云自动上传」；
 * - 严格遵守 Android 14/15 蓝牙运行时权限前置要求，授权后自动拉起黑匣子并注册硬件过滤。
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMISSIONS = 101;

    private TextView tvStatus;
    private TextView tvSync;
    private TextView tvAdapterBanner;
    private TextView tvLastTrip;
    private TextView tvRpm, tvBoost, tvTiming, tvIat, tvCoolant, tvLambda;
    private TextView tvLogs;
    private Button btnTestCloud;
    private Button btnBatteryHint;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            ObdBlackboxService.LiveState st = ObdBlackboxService.LIVE;
            String burstBadge = st.burstActive ? " [加速提频]" : "";
            tvStatus.setText(st.statusText + (st.recording ? (" (" + st.currentRows + "行" + burstBadge + ")") : ""));

            boolean cloudReady = AppConfig.isCloudReady(MainActivity.this);
            int localTrips = countLocalFiles("trips", ".csv");
            if (cloudReady) {
                tvSync.setText(getString(R.string.sync_cloud_fmt, st.syncStatus, localTrips, st.uploadedTrips));
                btnTestCloud.setVisibility(View.VISIBLE);
            } else {
                tvSync.setText(getString(R.string.sync_local_fmt, localTrips));
                btnTestCloud.setVisibility(View.GONE);
            }

            if (AppConfig.hasBoundAdapter(MainActivity.this)) {
                String name = AppConfig.getAdapterName(MainActivity.this);
                String mac = AppConfig.getAdapterMac(MainActivity.this);
                String devLabel = name.isEmpty() ? mac : (name + " (" + mac + ")");
                tvAdapterBanner.setText(getString(R.string.banner_bound_fmt, devLabel));
                tvAdapterBanner.setTextColor(Color.parseColor("#0F766E"));
            } else {
                tvAdapterBanner.setText(getString(R.string.banner_unbound));
                tvAdapterBanner.setTextColor(Color.parseColor("#B45309"));
            }

            String lastSummary = AppConfig.getLastTripSummary(MainActivity.this);
            tvLastTrip.setText(lastSummary.isEmpty() ? getString(R.string.last_trip_empty) : lastSummary);

            updateBatteryHintVisibility();

            tvRpm.setText(st.rpm);
            tvBoost.setText(st.boost);
            tvTiming.setText(st.timing);
            tvIat.setText(st.iat);
            tvCoolant.setText(st.coolant);
            tvLambda.setText(st.lambda);
            tvLogs.setText(st.dumpLogs());
            uiHandler.postDelayed(this, 600);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        requestMissingPermissions();
        if (!AppConfig.hasBoundAdapter(this)) {
            ObdBlackboxService.LIVE.statusText = "请先在「设置与设备」中扫描绑定 BLE OBD 适配器";
        } else if (BleWakeManager.hasBluetoothPermissions(this)) {
            BleWakeManager.clearWakeCooldown(this);
            startBlackboxService(ObdBlackboxService.ACTION_START);
        } else {
            ObdBlackboxService.LIVE.statusText = "请先授予「附近蓝牙设备」权限以启用自动连车";
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS && BleWakeManager.hasBluetoothPermissions(this)) {
            if (AppConfig.hasBoundAdapter(this)) {
                BleWakeManager.clearWakeCooldown(this);
                startBlackboxService(ObdBlackboxService.ACTION_START);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        uiHandler.post(refreshTask);
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(refreshTask);
        super.onPause();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#F4F7FB"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, dp(40), pad, dp(24));
        scroll.addView(root);

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(headerRow);

        TextView title = new TextView(this);
        title.setText(getString(R.string.app_name));
        title.setTextSize(23);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.parseColor("#0F172A"));
        headerRow.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button btnSettings = makeButton(getString(R.string.btn_settings), "#1E293B");
        btnSettings.setPadding(dp(14), dp(6), dp(14), dp(6));
        btnSettings.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        headerRow.addView(btnSettings, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)));

        tvAdapterBanner = new TextView(this);
        tvAdapterBanner.setTextSize(12);
        tvAdapterBanner.setPadding(dp(12), dp(8), dp(12), dp(8));
        tvAdapterBanner.setBackground(roundBox("#FFFFFF", "#E2E8F0", 10));
        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bannerLp.topMargin = dp(10);
        root.addView(tvAdapterBanner, bannerLp);

        tvStatus = new TextView(this);
        tvStatus.setTextSize(15);
        tvStatus.setTypeface(Typeface.DEFAULT_BOLD);
        tvStatus.setTextColor(Color.parseColor("#0369A1"));
        tvStatus.setPadding(0, dp(10), 0, dp(2));
        root.addView(tvStatus);

        tvSync = new TextView(this);
        tvSync.setTextSize(13);
        tvSync.setTextColor(Color.parseColor("#475569"));
        tvSync.setPadding(0, 0, 0, dp(10));
        root.addView(tvSync);

        btnBatteryHint = makeButton(getString(R.string.btn_battery_hint), "#D97706");
        btnBatteryHint.setTextSize(12);
        btnBatteryHint.setOnClickListener(v -> openBatteryOptimizationSettings());
        LinearLayout.LayoutParams batLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40));
        batLp.bottomMargin = dp(10);
        btnBatteryHint.setVisibility(View.GONE);
        root.addView(btnBatteryHint, batLp);

        GridLayout grid = new GridLayout(this);
        grid.setColumnCount(2);
        grid.setRowCount(3);
        root.addView(grid);

        tvRpm = addMetricCard(grid, getString(R.string.metric_rpm), "rpm");
        tvBoost = addMetricCard(grid, getString(R.string.metric_boost), "bar");
        tvTiming = addMetricCard(grid, getString(R.string.metric_timing), "°");
        tvIat = addMetricCard(grid, getString(R.string.metric_iat), "°C");
        tvCoolant = addMetricCard(grid, getString(R.string.metric_coolant), "°C");
        tvLambda = addMetricCard(grid, getString(R.string.metric_lambda), "λ");

        // 上趟行程本机速览卡（纯本地模式不开电脑也能一眼看懂核心极值）
        LinearLayout lastCard = new LinearLayout(this);
        lastCard.setOrientation(LinearLayout.VERTICAL);
        lastCard.setPadding(dp(12), dp(10), dp(12), dp(10));
        lastCard.setBackground(roundBox("#FFFFFF", "#E2E8F0", 12));
        LinearLayout.LayoutParams lastLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lastLp.topMargin = dp(10);
        root.addView(lastCard, lastLp);

        TextView tvLastTitle = new TextView(this);
        tvLastTitle.setText(getString(R.string.last_trip_header));
        tvLastTitle.setTextSize(12);
        tvLastTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvLastTitle.setTextColor(Color.parseColor("#475569"));
        lastCard.addView(tvLastTitle);

        tvLastTrip = new TextView(this);
        tvLastTrip.setTextSize(12);
        tvLastTrip.setTextColor(Color.parseColor("#0F172A"));
        tvLastTrip.setPadding(0, dp(3), 0, 0);
        lastCard.addView(tvLastTrip);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(12), 0, dp(8));
        root.addView(btnRow);

        Button btnWake = makeButton(getString(R.string.btn_connect_now), "#0D9488");
        btnWake.setOnClickListener(v -> {
            if (!AppConfig.hasBoundAdapter(this)) {
                Toast.makeText(this, "请先在「设置与设备」扫描绑定适配器", Toast.LENGTH_SHORT).show();
                startActivity(new Intent(this, SettingsActivity.class));
                return;
            }
            if (!BleWakeManager.hasBluetoothPermissions(this)) {
                Toast.makeText(this, "请先允许蓝牙权限", Toast.LENGTH_SHORT).show();
                requestMissingPermissions();
                return;
            }
            BleWakeManager.clearWakeCooldown(this);
            startBlackboxService(ObdBlackboxService.ACTION_WAKE_CONNECT);
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        lp1.rightMargin = dp(8);
        btnRow.addView(btnWake, lp1);

        Button btnExport = makeButton(getString(R.string.btn_export_local), "#0284C7");
        btnExport.setOnClickListener(v -> showLocalExportDialog());
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        btnRow.addView(btnExport, lp2);

        btnTestCloud = makeButton(getString(R.string.btn_test_cloud), "#2563EB");
        btnTestCloud.setOnClickListener(v -> runCloudCheckInline());
        LinearLayout.LayoutParams lpCloud = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        lpCloud.bottomMargin = dp(10);
        btnTestCloud.setVisibility(View.GONE);
        root.addView(btnTestCloud, lpCloud);

        TextView logHeader = new TextView(this);
        logHeader.setText(getString(R.string.log_header));
        logHeader.setTextSize(14);
        logHeader.setTypeface(Typeface.DEFAULT_BOLD);
        logHeader.setTextColor(Color.parseColor("#334155"));
        logHeader.setPadding(0, dp(6), 0, dp(6));
        root.addView(logHeader);

        tvLogs = new TextView(this);
        tvLogs.setTextSize(12);
        tvLogs.setTypeface(Typeface.MONOSPACE);
        tvLogs.setTextColor(Color.parseColor("#1E293B"));
        tvLogs.setPadding(dp(12), dp(12), dp(12), dp(12));
        tvLogs.setBackground(roundBox("#FFFFFF", "#CBD5E1", 12));
        tvLogs.setMinLines(10);
        root.addView(tvLogs);

        setContentView(scroll);
    }

    /** 在后台线程直接执行云端连通测试与历史补传，不启动 connectedDevice 前台服务，杜绝无蓝牙权限闪退。 */
    private void runCloudCheckInline() {
        ObdBlackboxService.LIVE.addLog("正在检测私有云连通性...");
        new Thread(() -> {
            String res = Uploader.checkHealth(this);
            ObdBlackboxService.LIVE.syncStatus = res.startsWith("HTTP 200") ? "私有云已连通" : res;
            ObdBlackboxService.LIVE.addLog("云端检测: " + res);
            File tripsDir = new File(getFilesDir(), "trips");
            int up = Uploader.uploadPendingTrips(this, tripsDir, "");
            if (up > 0) {
                ObdBlackboxService.LIVE.uploadedTrips = Uploader.getUploadedCount(this);
                ObdBlackboxService.LIVE.addLog("补传历史行程成功: " + up + " 趟");
            }
        }, "InlineCloudCheck").start();
    }

    private void showLocalExportDialog() {
        List<File> all = new ArrayList<>();
        List<Boolean> isProbe = new ArrayList<>();
        File tripsDir = new File(getFilesDir(), "trips");
        File probesDir = new File(getFilesDir(), "probes");

        File[] csvs = tripsDir.exists() ? tripsDir.listFiles((d, n) -> n.endsWith(".csv")) : null;
        if (csvs != null) {
            Arrays.sort(csvs, Collections.reverseOrder());
            for (File f : csvs) {
                all.add(f);
                isProbe.add(false);
            }
        }
        File[] probes = probesDir.exists() ? probesDir.listFiles((d, n) -> n.endsWith(".json")) : null;
        if (probes != null) {
            Arrays.sort(probes, Collections.reverseOrder());
            for (File f : probes) {
                all.add(f);
                isProbe.add(true);
            }
        }

        if (all.isEmpty()) {
            Toast.makeText(this, "暂无本地行程 CSV 或摸底报告，着车录数后将自动保存于此", Toast.LENGTH_SHORT).show();
            return;
        }

        String[] items = new String[all.size()];
        for (int i = 0; i < all.size(); i++) {
            File f = all.get(i);
            double kb = f.length() / 1024.0;
            if (isProbe.get(i)) {
                items[i] = String.format(Locale.US, "[ECU 摸底] %s  (%.1f KB)", f.getName(), kb);
            } else {
                boolean synced = new File(tripsDir, f.getName() + ".synced").exists();
                items[i] = String.format(Locale.US, "[行程 CSV] %s  (%.1f KB%s)",
                        f.getName(), kb, synced ? " · 已上传" : "");
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("本地文件导出（点击分享）")
                .setItems(items, (dialog, which) -> shareExportFile(all.get(which), isProbe.get(which)))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void shareExportFile(File file, boolean probeJson) {
        try {
            Uri uri = probeJson
                    ? TripExportProvider.buildProbeUri(file.getName())
                    : TripExportProvider.buildTripUri(file.getName());
            String mime = probeJson ? "application/json" : "text/csv";
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType(mime);
            share.putExtra(Intent.EXTRA_STREAM, uri);
            share.putExtra(Intent.EXTRA_SUBJECT, file.getName());
            // 附加 ClipData 与 Chooser 权限标志，确保 Android 10-15 第三方接收应用稳定获得读权限
            share.setClipData(ClipData.newRawUri(file.getName(), uri));
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(share, "分享或导出 " + file.getName());
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(chooser);
        } catch (Exception e) {
            Toast.makeText(this, "导出失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private int countLocalFiles(String folder, String suffix) {
        File dir = new File(getFilesDir(), folder);
        File[] files = dir.exists() ? dir.listFiles((d, n) -> n.endsWith(suffix)) : null;
        return files == null ? 0 : files.length;
    }

    private void updateBatteryHintVisibility() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean ignored = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        btnBatteryHint.setVisibility(ignored ? View.GONE : View.VISIBLE);
    }

    private void openBatteryOptimizationSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    private TextView addMetricCard(GridLayout grid, String label, String unit) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(roundBox("#FFFFFF", "#E2E8F0", 14));

        TextView tvLabel = new TextView(this);
        tvLabel.setText(label + " (" + unit + ")");
        tvLabel.setTextSize(12);
        tvLabel.setTextColor(Color.parseColor("#64748B"));
        card.addView(tvLabel);

        TextView tvVal = new TextView(this);
        tvVal.setText("--");
        tvVal.setTextSize(28);
        tvVal.setTypeface(Typeface.DEFAULT_BOLD);
        tvVal.setTextColor(Color.parseColor("#0F172A"));
        tvVal.setPadding(0, dp(4), 0, 0);
        card.addView(tvVal);

        GridLayout.LayoutParams gp = new GridLayout.LayoutParams();
        gp.width = 0;
        gp.height = GridLayout.LayoutParams.WRAP_CONTENT;
        gp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
        gp.setMargins(dp(4), dp(4), dp(4), dp(4));
        grid.addView(card, gp);
        return tvVal;
    }

    private Button makeButton(String text, String hexBg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setBackground(roundBox(hexBg, hexBg, 10));
        return b;
    }

    private GradientDrawable roundBox(String fillHex, String strokeHex, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(fillHex));
        d.setStroke(dp(1), Color.parseColor(strokeHex));
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void requestMissingPermissions() {
        List<String> req = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.BLUETOOTH_SCAN);
            }
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.ACCESS_FINE_LOCATION);
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                req.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (!req.isEmpty()) {
            requestPermissions(req.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    private void startBlackboxService(String action) {
        BootAndBtReceiver.startServiceSafe(this, action);
    }
}

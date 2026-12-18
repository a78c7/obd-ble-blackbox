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

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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
    private Button btnWake;
    private Button btnTestCloud;
    private Button btnBatteryHint;
    private volatile boolean exportingZip = false;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            ObdBlackboxService.LiveState st = ObdBlackboxService.LIVE;
            String burstBadge = st.burstActive ? getString(R.string.badge_burst) : "";
            String suffix = st.recording ? getString(R.string.rows_unit_fmt, st.currentRows, burstBadge) : "";
            tvStatus.setText(st.statusText + suffix);

            boolean active = ObdBlackboxService.isActiveSession();
            if (active) {
                btnWake.setText(getString(R.string.btn_stop_now));
                btnWake.setBackground(roundBox("#DC2626", "#DC2626", 10));
            } else {
                btnWake.setText(getString(R.string.btn_connect_now));
                btnWake.setBackground(roundBox("#0D9488", "#0D9488", 10));
            }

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
        refreshStandbyOnLaunch();
    }

    /** 打开主界面时仅刷新硬件守株待兔状态，不在家强行发起 22 秒空连蓝牙；需要手动连车点击「立即连车」。 */
    private void refreshStandbyOnLaunch() {
        if (ObdBlackboxService.isActiveSession()) return;
        if (!AppConfig.hasBoundAdapter(this)) {
            ObdBlackboxService.LIVE.statusText = getString(R.string.status_unbound);
        } else if (!BleWakeManager.hasBluetoothPermissions(this)) {
            ObdBlackboxService.LIVE.statusText = getString(R.string.status_need_bt_perm);
        } else if (!AppConfig.isAutoWakeEnabled(this)) {
            ObdBlackboxService.LIVE.statusText = getString(R.string.status_standby_manual);
        } else {
            boolean armed = BleWakeManager.armHardwareWatch(this);
            ObdBlackboxService.LIVE.hwArmed = armed;
            String tag = AppConfig.getAdapterName(this);
            String mac = AppConfig.getAdapterMac(this);
            ObdBlackboxService.LIVE.statusText = armed
                    ? getString(R.string.status_standby_armed_fmt, tag.isEmpty() ? mac : tag)
                    : getString(R.string.status_standby_bt_off);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS && BleWakeManager.hasBluetoothPermissions(this)) {
            refreshStandbyOnLaunch();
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

        btnWake = makeButton(getString(R.string.btn_connect_now), "#0D9488");
        btnWake.setOnClickListener(v -> {
            if (ObdBlackboxService.isActiveSession()) {
                Intent stop = new Intent(this, ObdBlackboxService.class);
                stop.setAction(ObdBlackboxService.ACTION_STOP);
                startService(stop);
                return;
            }
            if (!AppConfig.hasBoundAdapter(this)) {
                Toast.makeText(this, getString(R.string.toast_bind_first), Toast.LENGTH_SHORT).show();
                startActivity(new Intent(this, SettingsActivity.class));
                return;
            }
            if (!BleWakeManager.hasBluetoothPermissions(this)) {
                Toast.makeText(this, getString(R.string.toast_grant_bt_first), Toast.LENGTH_SHORT).show();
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
        lpCloud.bottomMargin = dp(8);
        btnTestCloud.setVisibility(View.GONE);
        root.addView(btnTestCloud, lpCloud);

        Button btnDash = makeButton(getString(R.string.btn_open_dashboard), "#0369A1");
        btnDash.setOnClickListener(v -> startActivity(new Intent(this, DashboardActivity.class)));
        LinearLayout.LayoutParams lpDash = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        lpDash.bottomMargin = dp(10);
        root.addView(btnDash, lpDash);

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
        ObdBlackboxService.LIVE.addLog(getString(R.string.ping_loading));
        new Thread(() -> {
            String res = Uploader.checkHealth(this);
            ObdBlackboxService.LIVE.syncStatus = res.startsWith("HTTP 200")
                    ? getString(R.string.sync_cloud_ok)
                    : res;
            ObdBlackboxService.LIVE.addLog(getString(R.string.ping_result_fmt, res));
            File tripsDir = new File(getFilesDir(), "trips");
            int up = Uploader.uploadPendingTrips(this, tripsDir, ObdBlackboxService.getActiveTripFileName());
            if (up > 0) {
                ObdBlackboxService.LIVE.uploadedTrips = Uploader.getUploadedCount(this);
                ObdBlackboxService.LIVE.addLog("Synced pending trips: " + up);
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
            Toast.makeText(this, getString(R.string.toast_no_local_files), Toast.LENGTH_SHORT).show();
            return;
        }

        long totalBytes = 0L;
        for (File f : all) totalBytes += f.length();
        String[] items = new String[all.size() + 1];
        items[0] = getString(R.string.export_item_zip_all_fmt, all.size(), totalBytes / 1024.0);
        for (int i = 0; i < all.size(); i++) {
            File f = all.get(i);
            double kb = f.length() / 1024.0;
            if (isProbe.get(i)) {
                items[i + 1] = getString(R.string.export_item_probe_fmt, f.getName(), kb);
            } else {
                boolean synced = new File(tripsDir, f.getName() + ".synced").exists();
                items[i + 1] = getString(R.string.export_item_trip_fmt,
                        f.getName(), kb, synced ? getString(R.string.export_synced_tag) : "");
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.dlg_export_title))
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        exportAllAsZip(tripsDir, probesDir);
                    } else {
                        shareExportFile(all.get(which - 1), isProbe.get(which - 1));
                    }
                })
                .setNegativeButton(getString(R.string.dlg_close), null)
                .show();
    }

    private void exportAllAsZip(File tripsDir, File probesDir) {
        if (exportingZip) return;
        exportingZip = true;
        Toast.makeText(this, getString(R.string.toast_zipping), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            File tmpFile = null;
            try {
                File outDir = new File(getCacheDir(), "exports");
                if (!outDir.exists() && !outDir.mkdirs()) {
                    throw new IllegalStateException("Cannot create cache/exports directory");
                }
                // 清理超过 1 小时的历史导出压缩包，避免持续占用手机缓存
                long cutoff = System.currentTimeMillis() - 3600_000L;
                File[] stale = outDir.listFiles();
                if (stale != null) {
                    for (File s : stale) {
                        if (s.isFile() && s.getName().startsWith("obd-export-") && s.lastModified() < cutoff) {
                            //noinspection ResultOfMethodCallIgnored
                            s.delete();
                        }
                    }
                }
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                String zipName = "obd-export-" + stamp + ".zip";
                File zipFile = new File(outDir, zipName);
                tmpFile = new File(outDir, "." + zipName + ".tmp");

                byte[] buf = new byte[16 * 1024];
                int added = 0;
                try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(tmpFile)))) {
                    added += addDirToZip(zos, tripsDir, "trips", ".csv", buf);
                    added += addDirToZip(zos, probesDir, "probes", ".json", buf);
                }
                if (added == 0) {
                    throw new IllegalStateException("No exportable CSV/JSON files");
                }
                if (!tmpFile.renameTo(zipFile)) {
                    throw new IllegalStateException("Failed to finalize zip archive");
                }
                tmpFile = null;
                final int count = added;
                uiHandler.post(() -> {
                    exportingZip = false;
                    if (isFinishing() || isDestroyed()) return;
                    shareArchiveFile(zipFile, count);
                });
            } catch (Exception e) {
                if (tmpFile != null && tmpFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                }
                final String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                uiHandler.post(() -> {
                    exportingZip = false;
                    if (!isFinishing() && !isDestroyed()) {
                        Toast.makeText(this, getString(R.string.toast_export_failed_fmt, msg), Toast.LENGTH_LONG).show();
                    }
                });
            }
        }, "ObdZipExport").start();
    }

    private static int addDirToZip(ZipOutputStream zos, File dir, String entryPrefix, String suffix, byte[] buf) throws Exception {
        if (dir == null || !dir.isDirectory()) return 0;
        File[] files = dir.listFiles((d, n) -> n != null && n.toLowerCase(Locale.US).endsWith(suffix));
        if (files == null || files.length == 0) return 0;
        Arrays.sort(files);
        int count = 0;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (!ConfigValidator.isSafeExportFileName(name)) continue;
            ZipEntry entry = new ZipEntry(entryPrefix + "/" + name);
            entry.setTime(f.lastModified());
            zos.putNextEntry(entry);
            try (FileInputStream fis = new FileInputStream(f)) {
                int n;
                while ((n = fis.read(buf)) > 0) {
                    zos.write(buf, 0, n);
                }
            }
            zos.closeEntry();
            count++;
        }
        return count;
    }

    private void shareArchiveFile(File zipFile, int count) {
        try {
            Uri uri = TripExportProvider.buildArchiveUri(zipFile.getName());
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType("application/zip");
            share.putExtra(Intent.EXTRA_STREAM, uri);
            share.putExtra(Intent.EXTRA_SUBJECT, zipFile.getName());
            share.setClipData(ClipData.newRawUri(zipFile.getName(), uri));
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(share, getString(R.string.share_zip_chooser_fmt, count, zipFile.getName()));
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(chooser);
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.toast_export_failed_fmt, e.getMessage()), Toast.LENGTH_LONG).show();
        }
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
            Intent chooser = Intent.createChooser(share, getString(R.string.share_chooser_fmt, file.getName()));
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(chooser);
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.toast_export_failed_fmt, e.getMessage()), Toast.LENGTH_LONG).show();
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

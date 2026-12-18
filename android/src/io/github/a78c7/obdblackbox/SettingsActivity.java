package io.github.a78c7.obdblackbox;

import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;

/**
 * 极简明亮浅色设置页：
 * 1) 扫描并绑定 BLE / 经典蓝牙 SPP OBD 适配器（零硬编码 MAC）；
 * 2) 自由切换「纯本地模式」或填写自己的私有云 HTTPS 地址与 Token；
 * 3) 管理硬件级 BLE 自动唤醒、大油门/正增压提频采样与电池白名单。
 */
public class SettingsActivity extends Activity {

    private TextView tvBoundInfo;
    private RadioGroup rgTransport;
    private RadioButton rbAuto, rbBle, rbSpp;
    private Switch swCloud;
    private LinearLayout cloudFieldsBox;
    private EditText etServerUrl;
    private EditText etToken;
    private EditText etDeviceTag;
    private TextView tvHealthResult;
    private Switch swAutoWake;
    private Switch swBurst;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        loadValues();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#F4F7FB"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, dp(40), pad, dp(32));
        scroll.addView(root);

        // 顶部栏
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(top);

        Button btnBack = makeButton(getString(R.string.btn_back), "#64748B");
        btnBack.setPadding(dp(12), dp(6), dp(12), dp(6));
        btnBack.setOnClickListener(v -> finish());
        top.addView(btnBack, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)));

        TextView title = new TextView(this);
        title.setText(getString(R.string.settings_title));
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.parseColor("#0F172A"));
        title.setPadding(dp(12), 0, 0, 0);
        top.addView(title);

        // 卡片 1：BLE / SPP 适配器扫描绑定
        LinearLayout cardAdapter = makeCard(root, getString(R.string.card_adapter));
        tvBoundInfo = new TextView(this);
        tvBoundInfo.setTextSize(13);
        tvBoundInfo.setTextColor(Color.parseColor("#334155"));
        tvBoundInfo.setPadding(0, 0, 0, dp(10));
        cardAdapter.addView(tvBoundInfo);

        LinearLayout scanRow = new LinearLayout(this);
        scanRow.setOrientation(LinearLayout.HORIZONTAL);
        cardAdapter.addView(scanRow);

        Button btnScan = makeButton(getString(R.string.btn_scan_bind), "#0284C7");
        btnScan.setOnClickListener(v -> startAdapterScan());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        slp.rightMargin = dp(8);
        scanRow.addView(btnScan, slp);

        Button btnClear = makeButton(getString(R.string.btn_unbind), "#94A3B8");
        btnClear.setOnClickListener(v -> {
            AppConfig.clearBoundAdapter(this);
            BleWakeManager.disarmHardwareWatch(this);
            refreshBoundLabel();
            Toast.makeText(this, getString(R.string.toast_unbound), Toast.LENGTH_SHORT).show();
        });
        scanRow.addView(btnClear, new LinearLayout.LayoutParams(dp(76), dp(44)));

        TextView tvModeLabel = new TextView(this);
        tvModeLabel.setText(getString(R.string.transport_pref));
        tvModeLabel.setTextSize(13);
        tvModeLabel.setTextColor(Color.parseColor("#475569"));
        tvModeLabel.setPadding(0, dp(12), 0, dp(4));
        cardAdapter.addView(tvModeLabel);

        rgTransport = new RadioGroup(this);
        rgTransport.setOrientation(RadioGroup.VERTICAL);
        rbAuto = makeRadio(getString(R.string.radio_auto));
        rbBle = makeRadio(getString(R.string.radio_ble));
        rbSpp = makeRadio(getString(R.string.radio_spp));
        rgTransport.addView(rbAuto);
        rgTransport.addView(rbBle);
        rgTransport.addView(rbSpp);
        cardAdapter.addView(rgTransport);

        // 卡片 2：纯本地模式 / 私有云同步
        LinearLayout cardCloud = makeCard(root, getString(R.string.card_cloud));
        swCloud = new Switch(this);
        swCloud.setText(getString(R.string.switch_cloud));
        swCloud.setTextSize(14);
        swCloud.setTextColor(Color.parseColor("#0F172A"));
        swCloud.setOnCheckedChangeListener((b, checked) ->
                cloudFieldsBox.setVisibility(checked ? View.VISIBLE : View.GONE));
        cardCloud.addView(swCloud);

        TextView tvLocalHint = new TextView(this);
        tvLocalHint.setText(getString(R.string.local_hint));
        tvLocalHint.setTextSize(12);
        tvLocalHint.setTextColor(Color.parseColor("#64748B"));
        tvLocalHint.setPadding(0, dp(4), 0, dp(8));
        cardCloud.addView(tvLocalHint);

        cloudFieldsBox = new LinearLayout(this);
        cloudFieldsBox.setOrientation(LinearLayout.VERTICAL);
        cardCloud.addView(cloudFieldsBox);

        etServerUrl = addLabeledInput(cloudFieldsBox, getString(R.string.label_server_url),
                "https://your-domain.example.com/obd", InputType.TYPE_TEXT_VARIATION_URI);
        etToken = addLabeledInput(cloudFieldsBox, getString(R.string.label_token),
                "OBD_AUTH_TOKEN",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etDeviceTag = addLabeledInput(cloudFieldsBox, getString(R.string.label_device_tag),
                "MyCar_Phone", InputType.TYPE_CLASS_TEXT);

        Button btnPing = makeButton(getString(R.string.btn_save_ping), "#0D9488");
        btnPing.setOnClickListener(v -> {
            if (!saveFieldsOnly()) return;
            tvHealthResult.setText(getString(R.string.ping_loading));
            new Thread(() -> {
                String res = Uploader.checkHealth(this);
                runOnUiThread(() -> tvHealthResult.setText(getString(R.string.ping_result_fmt, res)));
            }).start();
        });
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42));
        plp.topMargin = dp(8);
        cloudFieldsBox.addView(btnPing, plp);

        tvHealthResult = new TextView(this);
        tvHealthResult.setTextSize(12);
        tvHealthResult.setTextColor(Color.parseColor("#0369A1"));
        tvHealthResult.setPadding(0, dp(6), 0, 0);
        cloudFieldsBox.addView(tvHealthResult);

        // 卡片 3：零耗电与采样策略
        LinearLayout cardPower = makeCard(root, getString(R.string.card_power));
        swAutoWake = new Switch(this);
        swAutoWake.setText(getString(R.string.switch_autowake));
        swAutoWake.setTextSize(14);
        swAutoWake.setTextColor(Color.parseColor("#0F172A"));
        cardPower.addView(swAutoWake);

        swBurst = new Switch(this);
        swBurst.setText(getString(R.string.switch_burst));
        swBurst.setTextSize(14);
        swBurst.setTextColor(Color.parseColor("#0F172A"));
        swBurst.setPadding(0, dp(10), 0, dp(10));
        cardPower.addView(swBurst);

        Button btnWhitelist = makeButton(getString(R.string.btn_whitelist), "#475569");
        btnWhitelist.setOnClickListener(v -> openBatteryWhitelist());
        cardPower.addView(btnWhitelist, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));

        // 安全声明徽章
        TextView tvSafety = new TextView(this);
        tvSafety.setText(getString(R.string.safety_badge));
        tvSafety.setTextSize(12);
        tvSafety.setTextColor(Color.parseColor("#065F46"));
        tvSafety.setPadding(dp(12), dp(10), dp(12), dp(10));
        tvSafety.setBackground(roundBox("#ECFDF5", "#A7F3D0", 12));
        LinearLayout.LayoutParams safeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        safeLp.topMargin = dp(12);
        root.addView(tvSafety, safeLp);

        Button btnSave = makeButton(getString(R.string.btn_save_apply), "#0284C7");
        btnSave.setTextSize(15);
        btnSave.setOnClickListener(v -> {
            if (!saveFieldsOnly()) return;
            // 直接在当前进程刷新硬件过滤状态，无需启动 connectedDevice 前台服务
            BleWakeManager.clearWakeCooldown(this);
            boolean armed = AppConfig.hasBoundAdapter(this) && BleWakeManager.armHardwareWatch(this);
            ObdBlackboxService.LIVE.hwArmed = armed;
            if (!ObdBlackboxService.isActiveSession()) {
                ObdBlackboxService.LIVE.statusText = armed
                        ? getString(R.string.status_standby_armed_fmt, AppConfig.getAdapterMac(this))
                        : getString(R.string.status_saved);
            }
            Toast.makeText(this, getString(R.string.toast_saved), Toast.LENGTH_SHORT).show();
            finish();
        });
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        saveLp.topMargin = dp(16);
        root.addView(btnSave, saveLp);

        setContentView(scroll);
    }

    private void loadValues() {
        refreshBoundLabel();
        String mode = AppConfig.getTransportMode(this);
        if (AppConfig.TRANSPORT_BLE.equals(mode)) rbBle.setChecked(true);
        else if (AppConfig.TRANSPORT_SPP.equals(mode)) rbSpp.setChecked(true);
        else rbAuto.setChecked(true);

        boolean cloud = AppConfig.isCloudEnabled(this);
        swCloud.setChecked(cloud);
        cloudFieldsBox.setVisibility(cloud ? View.VISIBLE : View.GONE);
        etServerUrl.setText(AppConfig.getServerUrl(this));
        etToken.setText(AppConfig.getAuthToken(this));
        etDeviceTag.setText(AppConfig.getDeviceTag(this));

        swAutoWake.setChecked(AppConfig.isAutoWakeEnabled(this));
        swBurst.setChecked(AppConfig.isBurstModeEnabled(this));
    }

    private boolean saveFieldsOnly() {
        String mode = rbBle.isChecked() ? AppConfig.TRANSPORT_BLE
                : (rbSpp.isChecked() ? AppConfig.TRANSPORT_SPP : AppConfig.TRANSPORT_AUTO);
        AppConfig.setTransportMode(this, mode);

        boolean cloud = swCloud.isChecked();
        String rawUrl = etServerUrl.getText().toString().trim();
        String token = etToken.getText().toString().trim();
        if (cloud) {
            if (!ConfigValidator.isValidHttpsUrl(rawUrl)) {
                Toast.makeText(this, getString(R.string.toast_invalid_https), Toast.LENGTH_LONG).show();
                return false;
            }
            if (token.isEmpty()) {
                Toast.makeText(this, getString(R.string.toast_empty_token), Toast.LENGTH_LONG).show();
                return false;
            }
        }
        AppConfig.setCloudEnabled(this, cloud);
        AppConfig.setServerUrl(this, rawUrl);
        AppConfig.setAuthToken(this, token);
        AppConfig.setDeviceTag(this, etDeviceTag.getText().toString());
        AppConfig.setAutoWakeEnabled(this, swAutoWake.isChecked());
        AppConfig.setBurstModeEnabled(this, swBurst.isChecked());
        return true;
    }

    private void refreshBoundLabel() {
        String mac = AppConfig.getAdapterMac(this);
        String name = AppConfig.getAdapterName(this);
        if (mac.isEmpty()) {
            tvBoundInfo.setText(getString(R.string.bound_none));
        } else {
            tvBoundInfo.setText(getString(R.string.bound_info_fmt, name.isEmpty() ? "(Unnamed)" : name, mac));
        }
    }

    private void startAdapterScan() {
        if (!BleWakeManager.hasBluetoothPermissions(this)) {
            Toast.makeText(this, getString(R.string.toast_need_bt_scan), Toast.LENGTH_LONG).show();
            return;
        }
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        if (adapter == null || !adapter.isEnabled()) {
            Toast.makeText(this, getString(R.string.toast_enable_bt), Toast.LENGTH_SHORT).show();
            return;
        }
        AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.dlg_scan_title))
                .setMessage(getString(R.string.dlg_scan_msg))
                .setCancelable(false)
                .show();

        new Thread(() -> {
            List<ElmTransport.ScannedDevice> found = ElmTransport.BleTransport.scanNearbyAdapters(adapter, 4000);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                try {
                    progress.dismiss();
                } catch (Exception ignored) {
                }
                if (found.isEmpty()) {
                    new AlertDialog.Builder(this)
                            .setTitle(getString(R.string.dlg_scan_empty_title))
                            .setMessage(getString(R.string.dlg_scan_empty_msg))
                            .setPositiveButton(getString(R.string.dlg_manual_mac), (d, w) -> showManualMacDialog())
                            .setNegativeButton(getString(R.string.dlg_close), null)
                            .show();
                    return;
                }
                String[] labels = new String[found.size()];
                for (int i = 0; i < found.size(); i++) {
                    ElmTransport.ScannedDevice d = found.get(i);
                    String tag = d.likelyObd ? "[OBD] " : "";
                    String sppBadge = d.bondedSpp ? " [SPP]" : "";
                    labels[i] = String.format(Locale.US, "%s%s%s\n%s  |  RSSI %d dBm",
                            tag, d.name, sppBadge, d.mac, d.rssi);
                }
                new AlertDialog.Builder(this)
                        .setTitle(getString(R.string.dlg_scan_pick_title))
                        .setItems(labels, (dlg, which) -> {
                            ElmTransport.ScannedDevice chosen = found.get(which);
                            AppConfig.saveBoundAdapter(this, chosen.mac, chosen.name, chosen.serviceUuid);
                            if (chosen.bondedSpp) {
                                AppConfig.setTransportMode(this, AppConfig.TRANSPORT_SPP);
                                rbSpp.setChecked(true);
                            } else if (AppConfig.TRANSPORT_SPP.equals(AppConfig.getTransportMode(this))) {
                                // 从纯 SPP 换绑 BLE 盒子时自动恢复为自动模式，避免连不上
                                AppConfig.setTransportMode(this, AppConfig.TRANSPORT_AUTO);
                                rbAuto.setChecked(true);
                            }
                            refreshBoundLabel();
                            BleWakeManager.clearWakeCooldown(this);
                            BleWakeManager.armHardwareWatch(this);
                            Toast.makeText(this, getString(R.string.toast_bound_fmt, chosen.name), Toast.LENGTH_SHORT).show();
                        })
                        .setNeutralButton(getString(R.string.dlg_manual_mac), (d, w) -> showManualMacDialog())
                        .setNegativeButton(getString(R.string.dlg_cancel), null)
                        .show();
            });
        }, "BleScanThread").start();
    }

    private void showManualMacDialog() {
        EditText input = new EditText(this);
        input.setHint("AA:BB:CC:DD:EE:FF");
        input.setSingleLine(true);
        input.setText(AppConfig.getAdapterMac(this));
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.dlg_manual_mac_title))
                .setView(input)
                .setPositiveButton(getString(R.string.dlg_bind), (d, w) -> {
                    String norm = ConfigValidator.normalizeMac(input.getText().toString());
                    if (norm.isEmpty()) {
                        Toast.makeText(this, getString(R.string.toast_invalid_mac), Toast.LENGTH_LONG).show();
                        return;
                    }
                    AppConfig.saveBoundAdapter(this, norm, "OBD Adapter", "");
                    refreshBoundLabel();
                    BleWakeManager.armHardwareWatch(this);
                    Toast.makeText(this, getString(R.string.toast_manual_bound_fmt, norm), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(getString(R.string.dlg_cancel), null)
                .show();
    }

    private void openBatteryWhitelist() {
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

    private LinearLayout makeCard(LinearLayout parent, String titleText) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(roundBox("#FFFFFF", "#E2E8F0", 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        parent.addView(card, lp);

        TextView tv = new TextView(this);
        tv.setText(titleText);
        tv.setTextSize(15);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(Color.parseColor("#0F172A"));
        tv.setPadding(0, 0, 0, dp(8));
        card.addView(tv);
        return card;
    }

    private EditText addLabeledInput(LinearLayout parent, String label, String hint, int inputType) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(12);
        tv.setTextColor(Color.parseColor("#475569"));
        tv.setPadding(0, dp(8), 0, dp(4));
        parent.addView(tv);

        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor("#94A3B8"));
        et.setTextColor(Color.parseColor("#0F172A"));
        et.setTextSize(13);
        et.setSingleLine(true);
        et.setInputType(inputType);
        et.setPadding(dp(10), dp(10), dp(10), dp(10));
        et.setBackground(roundBox("#F8FAFC", "#CBD5E1", 8));
        parent.addView(et);
        return et;
    }

    private RadioButton makeRadio(String text) {
        RadioButton rb = new RadioButton(this);
        rb.setText(text);
        rb.setTextSize(13);
        rb.setTextColor(Color.parseColor("#334155"));
        return rb;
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
}

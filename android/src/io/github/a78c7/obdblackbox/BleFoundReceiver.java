package io.github.a78c7.obdblackbox;

import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import java.util.List;

/**
 * 内部非导出 (exported=false) 硬件 BLE 过滤命中回调接收器：
 * - 仅响应系统蓝牙芯片通过 PendingIntent 投递的匹配扫描结果，杜绝外部 App 伪造广播唤醒；
 * - 校验冷却退避窗口与已绑定 MAC；
 * - 不在启动服务前提前撤销硬件监听，若前台服务被系统策略拦截则保留硬件监听不永久失灵。
 */
public class BleFoundReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !BleWakeManager.ACTION_BLE_FOUND.equals(intent.getAction())) return;
        if (ObdBlackboxService.isActiveSession() || !AppConfig.isAutoWakeEnabled(context)) return;
        if (!BleWakeManager.hasBluetoothPermissions(context)) return;
        if (BleWakeManager.isInWakeCooldown(context)) return;

        List<ScanResult> results = extractScanResults(intent);
        if (results == null || results.isEmpty()) return;

        String boundMac = AppConfig.getAdapterMac(context);
        boolean matched = false;
        for (ScanResult r : results) {
            if (r == null || r.getDevice() == null) continue;
            String foundMac = ConfigValidator.normalizeMac(r.getDevice().getAddress());
            if (boundMac.isEmpty() || boundMac.equals(foundMac)) {
                matched = true;
                break;
            }
        }
        if (!matched) return;

        // 仅在服务真正拉起后由 ObdBlackboxService 内部撤掉硬件过滤，防止启动失败导致永久失灵
        BootAndBtReceiver.startServiceSafe(context, ObdBlackboxService.ACTION_WAKE_CONNECT);
    }

    @SuppressWarnings("deprecation")
    private static List<ScanResult> extractScanResults(Intent intent) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return intent.getParcelableArrayListExtra(
                        BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult.class);
            }
            return intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT);
        } catch (Exception e) {
            return null;
        }
    }
}

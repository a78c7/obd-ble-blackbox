package io.github.a78c7.obdblackbox;

import android.Manifest;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 蓝牙芯片硬件级低功耗守株待兔管理器：
 * - 将用户绑定的 BLE OBD 适配器 MAC（或已知专属 OBD 服务 UUID）卸载至蓝牙硬件过滤器；
 * - 离车熄火或连接失败退出后启用冷却退避窗口（默认 90 秒），杜绝盒子尚未休眠时反复唤醒的耗电死循环；
 * - 统一提供 Android 8-15 蓝牙运行时权限检查，避免 Android 14+ 启动前台服务报 SecurityException。
 */
public final class BleWakeManager {

    public static final String ACTION_BLE_FOUND = "io.github.a78c7.obdblackbox.BLE_DEVICE_FOUND";
    public static final long DEFAULT_COOLDOWN_MS = 90_000L;
    private static final int PENDING_REQ_CODE = 20260;
    private static final String KEY_COOLDOWN_UNTIL_MS = "wake_cooldown_until_ms";

    private BleWakeManager() {
    }

    /** 检查当前是否已拥有 BLE 扫描与连接所需运行时权限。 */
    public static boolean hasBluetoothPermissions(Context ctx) {
        if (Build.VERSION.SDK_INT >= 31) {
            return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                    && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
        }
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    public static void setWakeCooldown(Context ctx, long durationMs) {
        long until = System.currentTimeMillis() + Math.max(0L, durationMs);
        ctx.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putLong(KEY_COOLDOWN_UNTIL_MS, until).apply();
    }

    public static void clearWakeCooldown(Context ctx) {
        ctx.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY_COOLDOWN_UNTIL_MS).apply();
    }

    public static boolean isInWakeCooldown(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE);
        long until = sp.getLong(KEY_COOLDOWN_UNTIL_MS, 0L);
        long now = System.currentTimeMillis();
        // 防止系统时钟回调导致超长锁定（超过 10 分钟视为过期）
        if (until - now > 600_000L) {
            clearWakeCooldown(ctx);
            return false;
        }
        return now < until;
    }

    private static PendingIntent buildPendingIntent(Context ctx) {
        Intent i = new Intent(ctx, BleFoundReceiver.class);
        i.setAction(ACTION_BLE_FOUND);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        return PendingIntent.getBroadcast(ctx, PENDING_REQ_CODE, i, flags);
    }

    /** 注册硬件级低功耗过滤（进入零耗电守株待兔态）。未绑定适配器、缺权限或关闭自动唤醒时不会盲扫。 */
    public static boolean armHardwareWatch(Context ctx) {
        if (!AppConfig.isAutoWakeEnabled(ctx) || !hasBluetoothPermissions(ctx)) {
            disarmHardwareWatch(ctx);
            return false;
        }
        String mac = AppConfig.getAdapterMac(ctx);
        String svcUuid = AppConfig.getAdapterServiceUuid(ctx);
        if (mac.isEmpty() && svcUuid.isEmpty()) {
            disarmHardwareWatch(ctx);
            return false;
        }

        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) return false;
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) return false;

            PendingIntent pi = buildPendingIntent(ctx);
            try {
                scanner.stopScan(pi);
            } catch (Exception ignored) {
            }

            List<ScanFilter> filters = new ArrayList<>();
            if (!mac.isEmpty()) {
                filters.add(new ScanFilter.Builder().setDeviceAddress(mac).build());
            } else if (!svcUuid.isEmpty()) {
                filters.add(new ScanFilter.Builder().setServiceUuid(new ParcelUuid(UUID.fromString(svcUuid))).build());
            }

            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                    .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                    .setReportDelay(0)
                    .build();

            int rc = scanner.startScan(filters, settings, pi);
            return rc == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 活跃连车期间或用户关闭自动唤醒时暂停硬件后台过滤。 */
    public static void disarmHardwareWatch(Context ctx) {
        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) return;
            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner != null) {
                scanner.stopScan(buildPendingIntent(ctx));
            }
        } catch (Exception ignored) {
        }
    }
}

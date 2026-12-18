package io.github.a78c7.obdblackbox;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import java.util.Locale;

/**
 * 系统事件总入口：
 * 1) 手机开机 -> 清空历史冷却并向蓝牙芯片注册硬件级 BLE 过滤，按需调度离线补传；
 * 2) 蓝牙开关打开 -> 重新注册硬件级 BLE 过滤；
 * 3) 已绑定经典蓝牙 SPP 适配器建立 ACL 连接 -> 兜底唤醒黑匣子服务。
 */
public class BootAndBtReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String action = intent.getAction();

        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            BleWakeManager.clearWakeCooldown(context);
            BleWakeManager.armHardwareWatch(context);
            UploadRetryJobService.scheduleIfPending(context);
            return;
        }

        if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            if (state == BluetoothAdapter.STATE_ON) {
                BleWakeManager.armHardwareWatch(context);
            }
            return;
        }

        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
            if (ObdBlackboxService.isActiveSession() || !AppConfig.isAutoWakeEnabled(context)) return;
            if (!AppConfig.hasBoundAdapter(context) || !BleWakeManager.hasBluetoothPermissions(context)) return;
            if (BleWakeManager.isInWakeCooldown(context)) return;

            BluetoothDevice dev = extractBluetoothDevice(intent);
            if (dev == null) return;
            String boundMac = AppConfig.getAdapterMac(context);
            String boundName = AppConfig.getAdapterName(context).toLowerCase(Locale.US);
            String devMac = ConfigValidator.normalizeMac(dev.getAddress());
            String devName = "";
            try {
                if (dev.getName() != null) devName = dev.getName().toLowerCase(Locale.US);
            } catch (SecurityException ignored) {
            }

            boolean matched = (!boundMac.isEmpty() && boundMac.equals(devMac))
                    || (!boundName.isEmpty() && !devName.isEmpty() && devName.contains(boundName));
            if (matched) {
                startServiceSafe(context, ObdBlackboxService.ACTION_WAKE_CONNECT);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static BluetoothDevice extractBluetoothDevice(Intent intent) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            }
            return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        } catch (Exception e) {
            return null;
        }
    }

    static boolean startServiceSafe(Context ctx, String action) {
        if (!BleWakeManager.hasBluetoothPermissions(ctx)) return false;
        Intent svc = new Intent(ctx, ObdBlackboxService.class);
        svc.setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(svc);
            } else {
                ctx.startService(svc);
            }
            return true;
        } catch (Exception e) {
            ObdBlackboxService.LIVE.addLog("后台唤醒受限(" + e.getClass().getSimpleName()
                    + "): 请检查系统电池白名单与后台自启动设置");
            return false;
        }
    }
}

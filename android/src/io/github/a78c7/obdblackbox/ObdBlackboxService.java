package io.github.a78c7.obdblackbox;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 零耗电事件驱动 OBD BLE 黑匣子后台服务 (v1.0)：
 * - 离车未连接时：将已绑定适配器 MAC 交给蓝牙芯片硬件级过滤后自动彻底退出（0 进程、0 通知）；
 * - 提前唤醒容错：若上车早于点火启动导致初次位图为空，待检测到 ECU 响应/着车瞬间自动重探测协议与全量通道；
 * - 熄火与自动启停防误断：ECU 断电无响应 15 秒快速封存断连护电瓶；自动启停等红灯期间（ECU 在线回 0 转）保持连接最多 180 秒，重新着车无缝续录同一趟行程；
 * - 加速提频：检测到大油门或正增压时自动切入 Burst Mode，聚焦核心动力通道提升采样率。
 */
public class ObdBlackboxService extends Service {

    public static final String ACTION_START = "io.github.a78c7.obdblackbox.START";
    public static final String ACTION_WAKE_CONNECT = "io.github.a78c7.obdblackbox.WAKE_CONNECT";
    public static final String ACTION_ARM_ONLY = "io.github.a78c7.obdblackbox.ARM_ONLY";
    public static final String ACTION_STOP = "io.github.a78c7.obdblackbox.STOP";

    private static final String CH_ID = "obd_blackbox_channel";
    private static final int NOTIF_ID = 1001;
    private static final long BURST_HOLD_MS = 4000L;
    private static final long IDLE_DISCONNECT_MS = 60_000L;

    public static final class LiveState {
        public volatile String statusText = "等待绑定 BLE OBD 适配器";
        public volatile String syncStatus = "纯本地模式";
        public volatile boolean connected = false;
        public volatile boolean recording = false;
        public volatile boolean burstActive = false;
        public volatile boolean hwArmed = false;
        public volatile String rpm = "--";
        public volatile String boost = "--";
        public volatile String timing = "--";
        public volatile String iat = "--";
        public volatile String coolant = "--";
        public volatile String lambda = "--";
        public volatile int currentRows = 0;
        public volatile int uploadedTrips = 0;
        public final Deque<String> logs = new ArrayDeque<>();

        public synchronized void addLog(String msg) {
            String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            logs.addFirst(ts + " " + msg);
            while (logs.size() > 40) logs.removeLast();
        }

        public synchronized String dumpLogs() {
            StringBuilder sb = new StringBuilder();
            for (String s : logs) sb.append(s).append('\n');
            return sb.toString();
        }
    }

    public static final LiveState LIVE = new LiveState();
    private static volatile boolean sRunning = false;
    private static volatile String sActiveTripFileName = "";

    public static boolean isActiveSession() {
        return sRunning;
    }

    public static String getActiveTripFileName() {
        return sActiveTripFileName;
    }

    private volatile boolean running = false;
    private Thread workerThread;
    private File tripsDir;
    private File probesDir;

    @Override
    public void onCreate() {
        super.onCreate();
        tripsDir = new File(getFilesDir(), "trips");
        probesDir = new File(getFilesDir(), "probes");
        if (!tripsDir.exists()) tripsDir.mkdirs();
        if (!probesDir.exists()) probesDir.mkdirs();
        LIVE.uploadedTrips = Uploader.getUploadedCount(this);
        LIVE.syncStatus = AppConfig.isCloudReady(this)
                ? getString(R.string.sync_cloud_pending)
                : getString(R.string.sync_local_ready);
        createNotifChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;

        if (ACTION_STOP.equals(action)) {
            running = false;
            sRunning = false;
            sActiveTripFileName = "";
            BleWakeManager.disarmHardwareWatch(this);
            LIVE.hwArmed = false;
            LIVE.connected = false;
            LIVE.recording = false;
            LIVE.burstActive = false;
            LIVE.statusText = getString(R.string.status_stopped);
            LIVE.addLog(getString(R.string.status_stopped));
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        // ACTION_ARM_ONLY 不依赖 connectedDevice 前台服务，避免 Android 14+ 未授蓝牙权限时抛 SecurityException
        if (ACTION_ARM_ONLY.equals(action)) {
            if (!running) {
                refreshStandbyStateOnly("已更新配置并刷新硬件守株待兔状态", false);
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        if (!BleWakeManager.hasBluetoothPermissions(this)) {
            LIVE.statusText = getString(R.string.status_need_bt_perm);
            LIVE.addLog(getString(R.string.status_need_bt_perm));
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!startAsForegroundSafe(getString(R.string.notif_init))) {
            LIVE.addLog("系统限制前台服务启动，保留硬件过滤待机");
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!running) {
            running = true;
            sRunning = true;
            workerThread = new Thread(this::runOnceAndSleep, "ObdWorker");
            workerThread.start();
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        running = false;
        sRunning = false;
        sActiveTripFileName = "";
        if (workerThread != null) workerThread.interrupt();
        super.onDestroy();
    }

    private void refreshStandbyStateOnly(String reason, boolean setCooldown) {
        running = false;
        sRunning = false;
        sActiveTripFileName = "";
        LIVE.connected = false;
        LIVE.recording = false;
        LIVE.burstActive = false;

        if (setCooldown) {
            BleWakeManager.setWakeCooldown(this, BleWakeManager.DEFAULT_COOLDOWN_MS);
        }

        boolean hasAdapter = AppConfig.hasBoundAdapter(this);
        boolean armed = hasAdapter && BleWakeManager.armHardwareWatch(this);
        LIVE.hwArmed = armed;
        UploadRetryJobService.scheduleIfPending(this);

        if (!hasAdapter) {
            LIVE.statusText = getString(R.string.status_unbound);
        } else if (!BleWakeManager.hasBluetoothPermissions(this)) {
            LIVE.statusText = getString(R.string.status_need_bt_perm);
        } else if (!AppConfig.isAutoWakeEnabled(this)) {
            LIVE.statusText = getString(R.string.status_standby_manual);
        } else if (armed) {
            String tag = AppConfig.getAdapterName(this);
            String mac = AppConfig.getAdapterMac(this);
            LIVE.statusText = getString(R.string.status_standby_armed_fmt, tag.isEmpty() ? mac : tag);
        } else {
            LIVE.statusText = getString(R.string.status_standby_bt_off);
        }

        LIVE.addLog(reason + (armed ? " | HW Watch Armed" : ""));
    }

    private void enterZeroPowerStandby(String reason, boolean setCooldown) {
        refreshStandbyStateOnly(reason, setCooldown);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void createNotifChannel() {
        NotificationChannel ch = new NotificationChannel(
                CH_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(getString(R.string.notif_channel_desc));
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.createNotificationChannel(ch);
    }

    private boolean startAsForegroundSafe(String text) {
        try {
            Notification n = buildNotification(text);
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIF_ID, n);
            }
            return true;
        } catch (Exception e) {
            LIVE.addLog("前台服务启动受限: " + e.getMessage());
            return false;
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        Intent launch = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, launch, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, CH_ID);
        return b.setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private BluetoothAdapter getBtAdapter() {
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        return bm != null ? bm.getAdapter() : null;
    }

    private ElmTransport connectBoundAdapter() {
        BluetoothAdapter adapter = getBtAdapter();
        if (adapter == null || !adapter.isEnabled()) return null;

        String mac = AppConfig.getAdapterMac(this);
        if (mac.isEmpty()) return null;
        String mode = AppConfig.getTransportMode(this);

        BluetoothDevice targetDev;
        try {
            targetDev = adapter.getRemoteDevice(mac);
        } catch (Exception e) {
            return null;
        }

        if (AppConfig.TRANSPORT_SPP.equals(mode)) {
            LIVE.statusText = "正在通过经典蓝牙 SPP 连接 " + mac + "...";
            return ElmTransport.RfcommTransport.connect(targetDev);
        }

        LIVE.statusText = "正在通过 BLE 直连 " + mac + "...";
        ElmTransport ble = ElmTransport.BleTransport.connect(this, targetDev);
        if (ble != null) return ble;

        if (AppConfig.TRANSPORT_AUTO.equals(mode)) {
            LIVE.statusText = "BLE 未响应，尝试 SPP 回退连接...";
            ElmTransport spp = ElmTransport.RfcommTransport.connect(targetDev);
            if (spp != null) return spp;

            String boundName = AppConfig.getAdapterName(this).toLowerCase(Locale.US);
            try {
                Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                if (bonded != null && !boundName.isEmpty()) {
                    String prefix = boundName.split("[\\s-]")[0];
                    for (BluetoothDevice d : bonded) {
                        String n = ElmTransport.safeName(d).toLowerCase(Locale.US);
                        if (!prefix.isEmpty() && n.contains(prefix) && ElmTransport.BleTransport.isLikelyObd(n, "")) {
                            ElmTransport fallbackSpp = ElmTransport.RfcommTransport.connect(d);
                            if (fallbackSpp != null) return fallbackSpp;
                        }
                    }
                }
            } catch (SecurityException ignored) {
            }
        }
        return null;
    }

    private void runOnceAndSleep() {
        if (!AppConfig.hasBoundAdapter(this)) {
            enterZeroPowerStandby("尚未绑定 OBD 适配器", false);
            return;
        }

        LIVE.addLog("黑匣子已唤醒，正在探测已绑定适配器...");
        // 仅在服务成功进入工作态后才撤除硬件过滤
        BleWakeManager.disarmHardwareWatch(this);

        if (AppConfig.isCloudReady(this)) {
            String initHealth = Uploader.checkHealth(this);
            LIVE.syncStatus = initHealth.startsWith("HTTP 200")
                    ? getString(R.string.sync_cloud_ok)
                    : getString(R.string.sync_cloud_offline);
            int initUp = Uploader.uploadPendingTrips(this, tripsDir, "");
            if (initUp > 0) LIVE.uploadedTrips = Uploader.getUploadedCount(this);
        } else {
            LIVE.syncStatus = getString(R.string.sync_local_ready);
        }

        try {
            ElmTransport transport = connectBoundAdapter();
            if (transport == null && running) {
                Thread.sleep(2000);
                transport = connectBoundAdapter();
            }

            if (transport == null) {
                enterZeroPowerStandby("附近未检测到已绑定适配器，退回零耗电待机", true);
                return;
            }

            try {
                runConnectedSession(transport);
            } finally {
                transport.close();
                LIVE.connected = false;
                LIVE.recording = false;
                LIVE.burstActive = false;
                if (AppConfig.isCloudReady(this)) {
                    LIVE.statusText = "已离车断开，正在同步数据至私有云...";
                    int up = Uploader.uploadPendingTrips(this, tripsDir, "");
                    if (up > 0) {
                        LIVE.uploadedTrips = Uploader.getUploadedCount(this);
                        LIVE.addLog("行程结束后自动同步云端成功 (" + up + " 趟)");
                    }
                }
            }
            enterZeroPowerStandby("本次行车结束并释放蓝牙，退出后台归零耗电", true);
        } catch (SecurityException se) {
            LIVE.addLog("缺少蓝牙权限: " + se.getMessage());
            enterZeroPowerStandby("权限不足，退出待机", false);
        } catch (Exception e) {
            LIVE.addLog("会话结束: " + e.getMessage());
            enterZeroPowerStandby("连接断开，交回硬件待机", true);
        }
    }

    private static final class BusDiscovery {
        final boolean is11BitDirect;
        final String expectedHdr;
        final ObdProtocol.PollingPlan plan;
        final ObdProtocol.BatchPlan fastBatch;
        final ObdProtocol.BatchPlan burstBatch;
        final ObdProtocol.BatchPlan slowBatch;
        final boolean multiPidBatch;
        final boolean discovered;

        BusDiscovery(boolean is11BitDirect, String expectedHdr, ObdProtocol.PollingPlan plan,
                     boolean multiPidBatch, boolean discovered) {
            this.is11BitDirect = is11BitDirect;
            this.expectedHdr = expectedHdr;
            this.plan = plan;
            this.fastBatch = ObdProtocol.partitionBatchablePids(plan.fastPids);
            this.burstBatch = ObdProtocol.partitionBatchablePids(plan.burstPids);
            this.slowBatch = ObdProtocol.partitionBatchablePids(plan.slowPids);
            this.multiPidBatch = multiPidBatch;
            this.discovered = discovered;
        }
    }

    /** 探测车辆总线协议、ECU 身份证、Mode 01 支持位图与多 PID 合并批查能力（支持早唤醒延迟补探）。 */
    private BusDiscovery runBusDiscovery(ElmTransport elm, String volt, boolean logIfEmpty) throws Exception {
        elm.send("ATSP6", 1200);
        elm.send("ATSH 7DF", 600);
        elm.send("ATCRA", 600);

        boolean is11BitDirect = true;
        String probe0100 = elm.send("0100", 1800);
        if (ObdProtocol.parseIsoTp(probe0100, "7E8").length < 6) {
            elm.send("ATSP0", 1200);
            probe0100 = elm.send("0100", 2500);
            is11BitDirect = (ObdProtocol.parseIsoTp(probe0100, "7E8").length >= 6);
        }

        if (is11BitDirect) {
            probeAndSaveFullId(elm, volt);
            elm.send("ATSH 7E0", 600);
            elm.send("ATCRA 7E8", 600);
        }

        String expectedHdr = is11BitDirect ? "7E8" : "";
        Set<Integer> supported = discoverSupportedPids(elm, expectedHdr);
        ObdProtocol.PollingPlan plan = ObdProtocol.selectPollingPlan(supported);
        boolean ok = !supported.isEmpty();
        if (!ok) {
            // ECU 尚未上电响应：先切回 ATSP6，避免后续等待点火轮询滞留在慢扫描 ATSP0 下被短超时截断
            try { elm.send("ATSP6", 800); } catch (Exception ignored) {}
            is11BitDirect = false;
        }

        // 自动试探 ECU 是否支持 SAE J1979 Mode 01 多 PID 单包合并查询（兼容则 2~4x 提速，不支持自动退回单查）
        boolean multiPidOk = false;
        if (ok) {
            ObdProtocol.BatchPlan testPlan = ObdProtocol.partitionBatchablePids(plan.fastPids);
            if (!testPlan.batches.isEmpty()) {
                try {
                    String batchCmd = ObdProtocol.buildMultiMode01Command(testPlan.batches.get(0));
                    String rawBatch = elm.send(batchCmd, 900);
                    Map<Integer, Double> parsed = ObdProtocol.parseMultiMode01(
                            ObdProtocol.parseIsoTp(rawBatch, expectedHdr));
                    multiPidOk = parsed.size() >= 2;
                } catch (Exception ignored) {
                    multiPidOk = false;
                }
            }
            LIVE.addLog("总线识别完成 (" + (is11BitDirect ? "11-bit" : "Auto")
                    + (multiPidOk ? " · 多PID合包提速" : " · 单PID兼容") + "): 高频 "
                    + plan.fastPids.size() + " | 提频 " + plan.burstPids.size() + " | 低频 " + plan.slowPids.size());
        } else if (logIfEmpty) {
            LIVE.addLog("ECU 尚未上电响应（等待点火启动后自动补全全量通道）");
        }
        return new BusDiscovery(is11BitDirect, expectedHdr, plan, multiPidOk, ok);
    }

    private void runConnectedSession(ElmTransport elm) throws Exception {
        LIVE.connected = true;
        LIVE.statusText = getString(R.string.notif_connected_fmt, elm.label());
        LIVE.addLog(getString(R.string.notif_connected_fmt, elm.label()));
        updateNotification(getString(R.string.notif_connected_fmt, elm.label()));

        String atz = elm.send("ATZ", 2500);
        Thread.sleep(250);
        for (String c : new String[]{"ATE0", "ATL0", "ATS0", "ATH1", "ATCAF1", "ATAT2", "ATSP6"}) {
            elm.send(c, 1200);
        }
        String volt = elm.send("ATRV", 1200);
        LIVE.addLog("初始化完成 (" + atz.replace("\n", " ") + ") 电压=" + volt);

        List<ObdProtocol.UdsChannel> udsChannels = Uploader.syncUdsConfig(this);
        BusDiscovery bus = runBusDiscovery(elm, volt, true);

        File currentCsv = null;
        BufferedWriter writer = null;
        long tripStartMs = 0;
        long lastRowMs = 0;
        long lastUploadMs = 0;
        long zeroRpmSinceMs = 0;
        long ecuOfflineSinceMs = 0;
        boolean inAutoStopPause = false;
        long idleWithoutStartSinceMs = System.currentTimeMillis();
        int idleProbeCycle = 0;
        String activeIdleProto = "ATSP6";
        long burstUntilMs = 0;
        int emptyReplies = 0;
        int cycle = 0;
        double tripMaxRpm = 0.0;
        double tripMaxBoost = -9.9;
        double tripMaxCoolant = -99.0;
        double tripMaxIat = -99.0;
        Map<Integer, Double> slowCache = new HashMap<>();

        try {
            while (running && elm.isConnected()) {
                long nowLoop = System.currentTimeMillis();
                boolean inBurst = AppConfig.isBurstModeEnabled(this) && nowLoop < burstUntilMs;
                LIVE.burstActive = inBurst;

                Map<Integer, Double> snap = new HashMap<>();
                ObdProtocol.Pid70Boost pid70 = null;
                int gotAny = 0;

                if (bus.multiPidBatch) {
                    ObdProtocol.BatchPlan bp = inBurst ? bus.burstBatch : bus.fastBatch;
                    for (List<Integer> batch : bp.batches) {
                        String raw = elm.send(ObdProtocol.buildMultiMode01Command(batch), 800);
                        if (!raw.isEmpty()) gotAny++;
                        snap.putAll(ObdProtocol.parseMultiMode01(ObdProtocol.parseIsoTp(raw, bus.expectedHdr)));
                    }
                    for (int p : bp.singles) {
                        String raw = elm.send(ObdProtocol.buildMode01Command(p), 650);
                        if (!raw.isEmpty()) gotAny++;
                        int[] payload = ObdProtocol.parseIsoTp(raw, bus.expectedHdr);
                        if (p == 0x70) {
                            pid70 = ObdProtocol.decodePid70(payload);
                            if (pid70 != null && pid70.actualKpa != null) snap.put(0x70, pid70.actualKpa);
                        } else {
                            Double v = ObdProtocol.decodeStdPid(p, payload);
                            if (v != null) snap.put(p, v);
                        }
                    }
                } else {
                    int singleTimeoutMs = 650;
                    if (!bus.discovered) {
                        ObdProtocol.IdleProbePlan probePlan = ObdProtocol.selectIdleProbePlan(idleProbeCycle++);
                        singleTimeoutMs = probePlan.timeoutMs;
                        if (!probePlan.protocolCmd.equals(activeIdleProto)) {
                            try { elm.send(probePlan.protocolCmd, 800); } catch (Exception ignored) {}
                            activeIdleProto = probePlan.protocolCmd;
                        }
                    }
                    List<Integer> loopPids = inBurst ? bus.plan.burstPids : bus.plan.fastPids;
                    for (int p : loopPids) {
                        String cmd = ObdProtocol.buildMode01Command(p);
                        String raw = elm.send(cmd, singleTimeoutMs);
                        if (!raw.isEmpty()) gotAny++;
                        int[] payload = ObdProtocol.parseIsoTp(raw, bus.expectedHdr);
                        if (p == 0x70) {
                            pid70 = ObdProtocol.decodePid70(payload);
                            if (pid70 != null && pid70.actualKpa != null) {
                                snap.put(0x70, pid70.actualKpa);
                            }
                        } else {
                            Double v = ObdProtocol.decodeStdPid(p, payload);
                            if (v != null) snap.put(p, v);
                        }
                    }
                }

                // 连续 6 轮无任何回传 -> 盒子休眠或远离，安全退出
                if (gotAny == 0) {
                    emptyReplies++;
                    if (emptyReplies >= 6) {
                        LIVE.addLog("适配器已休眠或超出蓝牙范围，安全断开");
                        break;
                    }
                } else {
                    emptyReplies = 0;
                }

                // 若上车早于点火导致此前位图为空，一旦检测到转速 > 100（ECU 刚唤醒着车），立刻补做完整协议与通道探测！
                Double preRpm = snap.get(0x0C);
                if (!bus.discovered && preRpm != null && preRpm > 100.0) {
                    LIVE.addLog("检测到车辆已着车，正在补全 ECU 协议与全量通道位图...");
                    bus = runBusDiscovery(elm, volt, false);
                    activeIdleProto = "ATSP6";
                    idleProbeCycle = 0;
                    slowCache.clear();
                    cycle = 0;
                    continue;
                }

                int slowPeriod = inBurst ? 25 : 5;
                if (cycle % slowPeriod == 0) {
                    if (bus.multiPidBatch) {
                        for (List<Integer> batch : bus.slowBatch.batches) {
                            String raw = elm.send(ObdProtocol.buildMultiMode01Command(batch), 800);
                            slowCache.putAll(ObdProtocol.parseMultiMode01(ObdProtocol.parseIsoTp(raw, bus.expectedHdr)));
                        }
                        for (int p : bus.slowBatch.singles) {
                            String raw = elm.send(ObdProtocol.buildMode01Command(p), 650);
                            Double v = ObdProtocol.decodeStdPid(p, ObdProtocol.parseIsoTp(raw, bus.expectedHdr));
                            if (v != null) slowCache.put(p, v);
                        }
                    } else {
                        for (int p : bus.plan.slowPids) {
                            String cmd = ObdProtocol.buildMode01Command(p);
                            String raw = elm.send(cmd, 650);
                            Double v = ObdProtocol.decodeStdPid(p, ObdProtocol.parseIsoTp(raw, bus.expectedHdr));
                            if (v != null) slowCache.put(p, v);
                        }
                    }
                }
                snap.putAll(slowCache);

                Map<String, Double> udsSnap = new HashMap<>();
                if (!udsChannels.isEmpty() && !inBurst && bus.discovered) {
                    String defaultTx = bus.is11BitDirect ? "7E0" : "";
                    String defaultRx = bus.is11BitDirect ? "7E8" : "";
                    String curTx = defaultTx;
                    String curRx = defaultRx;
                    boolean touchedHdr = false;
                    for (ObdProtocol.UdsChannel ch : udsChannels) {
                        // 仅在位宽匹配的总线上轮询对应帧头（11-bit=3 hex, 29-bit=8 hex）
                        boolean chIs11 = (ch.txHeader.length() == 3 && ch.rxHeader.length() == 3);
                        boolean chIs29 = (ch.txHeader.length() == 8 && ch.rxHeader.length() == 8);
                        if (bus.is11BitDirect ? !chIs11 : !chIs29) {
                            continue;
                        }
                        try {
                            if (!curTx.equals(ch.txHeader)) {
                                elm.send("ATSH " + ch.txHeader, 500);
                                curTx = ch.txHeader;
                                touchedHdr = true;
                            }
                            if (!curRx.equals(ch.rxHeader)) {
                                elm.send("ATCRA " + ch.rxHeader, 500);
                                curRx = ch.rxHeader;
                                touchedHdr = true;
                            }
                            String raw = elm.send("22" + ch.did, 550);
                            Double v = ObdProtocol.decodeUdsDid(ch, ObdProtocol.parseIsoTp(raw, curRx));
                            if (v != null) udsSnap.put(ch.id, v);
                        } catch (Exception ignored) {
                            // 单条动态 UDS 通道异常绝不影响主录数循环
                        }
                    }
                    if (touchedHdr) {
                        if (bus.is11BitDirect) {
                            if (!"7E0".equals(curTx)) {
                                try { elm.send("ATSH 7E0", 500); } catch (Exception ignored) {}
                            }
                            if (!"7E8".equals(curRx)) {
                                try { elm.send("ATCRA 7E8", 500); } catch (Exception ignored) {}
                            }
                        } else {
                            // 29-bit 车型恢复功能寻址广播帧头与默认接收过滤
                            try { elm.send("ATSH 18DB33F1", 500); } catch (Exception ignored) {}
                            try { elm.send("ATCRA", 500); } catch (Exception ignored) {}
                        }
                    }
                }

                Double rpm = snap.get(0x0C);
                Double map = firstNonNull(snap.get(0x87), snap.get(0x70), snap.get(0x0B));
                Double baro = snap.containsKey(0x33) ? snap.get(0x33) : 101.3;
                Double boostBar = (map != null && baro != null) ? (map - baro) / 100.0 : null;
                Double boostTargetBar = (pid70 != null && pid70.targetKpa != null && baro != null)
                        ? (pid70.targetKpa - baro) / 100.0 : null;
                Double iat = firstNonNull(snap.get(0x77), snap.get(0x68), snap.get(0x0F));
                Double lambda = firstNonNull(snap.get(0x34), snap.get(0x24), snap.get(0x44));
                Double rail = firstNonNull(snap.get(0x6D), snap.get(0x23), snap.get(0x59));
                Double throttle = firstNonNull(snap.get(0x11), snap.get(0x45));
                Double pedal = snap.get(0x49);
                Double load = firstNonNull(snap.get(0x04), snap.get(0x43));
                Double egt = firstNonNull(snap.get(0x3C), snap.get(0x78), snap.get(0x3D));
                Double tqPct = snap.get(0x62);
                Double tqRef = snap.get(0x63);
                Double tqNm = (tqPct != null && tqRef != null) ? (tqPct * tqRef / 100.0) : null;

                long now = System.currentTimeMillis();
                if (AppConfig.isBurstModeEnabled(this)
                        && ObdProtocol.isBurstTrigger(throttle, pedal, boostBar, load)) {
                    if (now >= burstUntilMs) {
                        LIVE.addLog("检测到高负荷/正增压，进入加速提频采样模式");
                    }
                    burstUntilMs = now + BURST_HOLD_MS;
                    inBurst = true;
                    LIVE.burstActive = true;
                }

                LIVE.rpm = rpm != null ? String.format(Locale.US, "%.0f", rpm) : "--";
                LIVE.boost = boostBar != null ? String.format(Locale.US, "%.2f", boostBar) : "--";
                LIVE.timing = snap.get(0x0E) != null ? String.format(Locale.US, "%.1f", snap.get(0x0E)) : "--";
                LIVE.iat = iat != null ? String.format(Locale.US, "%.0f", iat) : "--";
                LIVE.coolant = snap.get(0x05) != null ? String.format(Locale.US, "%.0f", snap.get(0x05)) : "--";
                LIVE.lambda = lambda != null ? String.format(Locale.US, "%.3f", lambda) : "--";

                Double speedKmh = snap.get(0x0D);
                boolean tripActive = ObdProtocol.isTripActive(rpm, speedKmh);

                if (tripActive) {
                    if (inAutoStopPause && writer != null) {
                        LIVE.addLog("检测到重新着车/行驶，无缝继续当前行程记录");
                        updateNotification(getString(R.string.notif_recording_fmt,
                                inBurst ? getString(R.string.badge_burst) : "",
                                LIVE.currentRows, LIVE.rpm, LIVE.boost));
                    }
                    zeroRpmSinceMs = 0;
                    ecuOfflineSinceMs = 0;
                    inAutoStopPause = false;
                    idleWithoutStartSinceMs = now;
                    if (writer == null) {
                        String tripId = "trip_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                        currentCsv = new File(tripsDir, tripId + ".csv");
                        sActiveTripFileName = currentCsv.getName();
                        writer = new BufferedWriter(new OutputStreamWriter(
                                new FileOutputStream(currentCsv, false), StandardCharsets.UTF_8));
                        StringBuilder hdr = new StringBuilder(
                                "t_sec,timestamp,rpm,map_kpa,baro_kpa,boost_bar,boost_target_bar,timing_deg,"
                                        + "iat_c,coolant_c,oil_c,egt_c,throttle_pct,pedal_pct,load_pct,"
                                        + "speed_kmh,lambda1,rail_kpa,tq_nm,stft_b1,ltft_b1,burst_mode");
                        for (ObdProtocol.UdsChannel ch : udsChannels) hdr.append(',').append(ch.id);
                        writer.write(hdr.toString());
                        writer.newLine();
                        tripStartMs = now;
                        lastRowMs = now;
                        lastUploadMs = now;
                        tripMaxRpm = 0.0;
                        tripMaxBoost = -9.9;
                        tripMaxCoolant = -99.0;
                        tripMaxIat = -99.0;
                        LIVE.currentRows = 0;
                        LIVE.recording = true;
                        LIVE.statusText = "REC: " + tripId;
                        LIVE.addLog("Engine ON -> " + tripId);
                        updateNotification(getString(R.string.notif_recording_fmt, "", 0, LIVE.rpm, LIVE.boost));
                    }

                    double tSec = (now - tripStartMs) / 1000.0;
                    String isoTs = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).format(new Date(now));
                    StringBuilder line = new StringBuilder();
                    line.append(String.format(Locale.US, "%.3f", tSec)).append(',').append(isoTs);
                    appendNum(line, rpm, 1);
                    appendNum(line, map, 1);
                    appendNum(line, baro, 1);
                    appendNum(line, boostBar, 3);
                    appendNum(line, boostTargetBar, 3);
                    appendNum(line, snap.get(0x0E), 2);
                    appendNum(line, iat, 1);
                    appendNum(line, snap.get(0x05), 1);
                    appendNum(line, snap.get(0x5C), 1);
                    appendNum(line, egt, 1);
                    appendNum(line, throttle, 1);
                    appendNum(line, pedal, 1);
                    appendNum(line, load, 1);
                    appendNum(line, snap.get(0x0D), 0);
                    appendNum(line, lambda, 4);
                    appendNum(line, rail, 0);
                    appendNum(line, tqNm, 1);
                    appendNum(line, snap.get(0x06), 2);
                    appendNum(line, snap.get(0x07), 2);
                    line.append(',').append(inBurst ? '1' : '0');
                    for (ObdProtocol.UdsChannel ch : udsChannels) {
                        appendNum(line, udsSnap.get(ch.id), 3);
                    }
                    writer.write(line.toString());
                    writer.newLine();
                    lastRowMs = now;
                    LIVE.currentRows++;
                    if (rpm != null && rpm > tripMaxRpm) tripMaxRpm = rpm;
                    if (boostBar != null && boostBar > tripMaxBoost) tripMaxBoost = boostBar;
                    Double coolNow = snap.get(0x05);
                    if (coolNow != null && coolNow > tripMaxCoolant) tripMaxCoolant = coolNow;
                    if (iat != null && iat > tripMaxIat) tripMaxIat = iat;

                    if (LIVE.currentRows % 10 == 0) {
                        writer.flush();
                        String modeTag = inBurst ? getString(R.string.badge_burst) : "";
                        updateNotification(getString(R.string.notif_recording_fmt,
                                modeTag, LIVE.currentRows, LIVE.rpm, LIVE.boost));
                    }

                    long intervalMs = (LIVE.currentRows <= 20) ? 20000 : 60000;
                    if (!inBurst && AppConfig.isCloudReady(this) && (now - lastUploadMs >= intervalMs)) {
                        writer.flush();
                        lastUploadMs = now;
                        final String activeName = currentCsv.getName();
                        new Thread(() -> Uploader.uploadPendingTrips(this, tripsDir, activeName)).start();
                    }
                } else {
                    if (writer != null) {
                        if (zeroRpmSinceMs == 0) zeroRpmSinceMs = now;
                        if (rpm == null) {
                            if (ecuOfflineSinceMs == 0) ecuOfflineSinceMs = now;
                        } else {
                            ecuOfflineSinceMs = 0;
                        }
                        ObdProtocol.StopSealDecision dec = ObdProtocol.evaluateTripStop(
                                rpm, speedKmh, now, ecuOfflineSinceMs, zeroRpmSinceMs);
                        if (dec == ObdProtocol.StopSealDecision.SEAL_ECU_OFFLINE
                                || dec == ObdProtocol.StopSealDecision.SEAL_AUTO_STOP_TIMEOUT) {
                            writer.flush();
                            writer.close();
                            writer = null;
                            sActiveTripFileName = "";
                            LIVE.recording = false;
                            LIVE.burstActive = false;
                            inAutoStopPause = false;
                            String sealMsg = (dec == ObdProtocol.StopSealDecision.SEAL_ECU_OFFLINE)
                                    ? "ECU 断电无响应满 15 秒，封存行程 " + currentCsv.getName() + " 并释放蓝牙省电"
                                    : "连续 3 分钟转速为 0，封存行程 " + currentCsv.getName() + " 并释放蓝牙省电";
                            LIVE.addLog(sealMsg);
                            currentCsv = null;
                            // 熄火封存后立即跳出循环断开蓝牙，既归零手机耗电也让 OBD 盒子快速休眠护电瓶
                            break;
                        } else if (dec == ObdProtocol.StopSealDecision.WAIT_AUTO_STOP) {
                            if (!inAutoStopPause) {
                                inAutoStopPause = true;
                                LIVE.burstActive = false;
                                LIVE.statusText = getString(R.string.notif_auto_stop_fmt, LIVE.currentRows);
                                LIVE.addLog("转速归零（自动启停或临停），保持连接等待复燃（最长 3 分钟）");
                                updateNotification(getString(R.string.notif_auto_stop_fmt, LIVE.currentRows));
                            }
                            Thread.sleep(1000);
                        } else {
                            // WAIT_ECU_OFFLINE：ECU 刚停止响应，低频观察 15 秒确认真正熄火
                            Thread.sleep(1000);
                        }
                    } else {
                        LIVE.statusText = "已连车，等待点火（60 秒未着车自动释放省电）";
                        if (now - idleWithoutStartSinceMs >= IDLE_DISCONNECT_MS) {
                            LIVE.addLog("连续 60 秒未着车，主动断开释放蓝牙并让盒子休眠");
                            break;
                        }
                        Thread.sleep(2500);
                    }
                }
                cycle++;
            }
        } finally {
            sActiveTripFileName = "";
            if (tripStartMs > 0 && LIVE.currentRows >= 2) {
                long endMs = (lastRowMs >= tripStartMs) ? lastRowMs : System.currentTimeMillis();
                long durSec = Math.max(1L, (endMs - tripStartMs) / 1000L);
                String summary = formatTripSummary(durSec, LIVE.currentRows, tripMaxRpm, tripMaxBoost, tripMaxCoolant, tripMaxIat, volt);
                AppConfig.saveLastTripSummary(this, summary);
            }
            if (writer != null) {
                try {
                    writer.flush();
                    writer.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String formatTripSummary(long durSec, int rows, double maxRpm, double maxBoost,
                                            double maxCoolant, double maxIat, String volt) {
        StringBuilder sb = new StringBuilder();
        sb.append(new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date()))
                .append("  |  ").append(durSec).append("s (").append(rows).append(" rows)");
        if (maxRpm > 0) sb.append(String.format(Locale.US, "  |  RPM %.0f", maxRpm));
        if (maxBoost > -5.0) sb.append(String.format(Locale.US, "  |  Boost %+.2f bar", maxBoost));
        if (maxCoolant > -50.0) sb.append(String.format(Locale.US, "  |  Coolant %.0f°C", maxCoolant));
        if (maxIat > -50.0) sb.append(String.format(Locale.US, "  |  IAT %.0f°C", maxIat));
        if (volt != null && !volt.trim().isEmpty()) sb.append("  |  ").append(volt.trim());
        return sb.toString();
    }

    private Set<Integer> discoverSupportedPids(ElmTransport elm, String expectedHdr) throws Exception {
        Set<Integer> res = new HashSet<>();
        int[] bases = new int[]{0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0};
        for (int base : bases) {
            String raw = elm.send(String.format(Locale.US, "01%02X", base), 1500);
            int[] p = ObdProtocol.parseIsoTp(raw, expectedHdr);
            Set<Integer> part = ObdProtocol.decodeSupportedPids(base, p);
            if (part.isEmpty()) break;
            res.addAll(part);
            if (!res.contains(base + 0x20)) break;
        }
        return res;
    }

    private static Double firstNonNull(Double... vals) {
        for (Double v : vals) if (v != null) return v;
        return null;
    }

    private JSONObject readEcuUds(ElmTransport elm, String tx, String rx) throws Exception {
        JSONObject ecu = new JSONObject();
        elm.send("ATSH " + tx, 800);
        elm.send("ATCRA " + rx, 800);
        String[][] dids = new String[][]{
                {"F187", "part_no"},
                {"F189", "sw_ver"},
                {"F191", "hw_no"},
                {"F19E", "odx_name"}
        };
        for (String[] pair : dids) {
            String raw = elm.send("22" + pair[0], 2200);
            int[] p = ObdProtocol.parseIsoTp(raw, rx);
            if (p.length >= 4 && p[0] == 0x62) {
                ecu.put(pair[1], ObdProtocol.bytesToAsciiOrHex(p, 3));
            }
        }
        ecu.put("uds_active_dtc_raw", elm.send("19020D", 2000));
        return ecu;
    }

    private void probeAndSaveFullId(ElmTransport elm, String volt) {
        try {
            elm.send("ATSTFF", 600);
            elm.send("ATAT0", 600);

            JSONObject obj = new JSONObject();
            obj.put("ts", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date()));
            obj.put("transport", elm.label());
            obj.put("voltage", volt);
            obj.put("engine_7E0", readEcuUds(elm, "7E0", "7E8"));
            obj.put("tcu_7E1", readEcuUds(elm, "7E1", "7E9"));
            elm.send("ATSH 7DF", 800);
            elm.send("ATCRA", 800);
            obj.put("obd_03_raw", elm.send("03", 1200));

            elm.send("ATAT2", 600);
            elm.send("ATST19", 600);

            String probeId = "probe_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            final String json = obj.toString(2);
            File outFile = new File(probesDir, probeId + ".json");
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                fos.write(json.getBytes(StandardCharsets.UTF_8));
            }
            if (AppConfig.isCloudReady(this)) {
                new Thread(() -> Uploader.uploadProbe(this, probeId, json)).start();
            }
        } catch (Exception ignored) {
            try {
                elm.send("ATAT2", 500);
            } catch (Exception ignored2) {
            }
        }
    }

    private static void appendNum(StringBuilder sb, Double v, int decimals) {
        sb.append(',');
        if (v != null && !v.isNaN() && !v.isInfinite()) {
            sb.append(String.format(Locale.US, "%." + decimals + "f", v));
        }
    }
}

package io.github.a78c7.obdblackbox;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.ParcelUuid;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 统一 ELM327 / STN 只读传输层：
 * - 支持低功耗蓝牙 BLE GATT（兼容 18F0/2AF0/2AF1、FFF0/FFF1/FFF2、Nordic UART、Microchip 及动态特征回退）；
 * - 支持经典蓝牙 RFCOMM SPP 双模回退；
 * - 所有 send() 指令发送前强制经由 ReadOnlyGuard.assertReadOnly() 硬校验，确保全程 100% 纯只读。
 */
public interface ElmTransport {

    String send(String cmd, int timeoutMs) throws Exception;

    boolean isConnected();

    String label();

    void close();

    /** 扫描发现的 BLE / SPP 适配器条目（供设置页扫描绑定展示）。 */
    final class ScannedDevice {
        public final String mac;
        public final String name;
        public final int rssi;
        public final String serviceUuid;
        public final boolean likelyObd;
        public final boolean bondedSpp;

        public ScannedDevice(String mac, String name, int rssi, String serviceUuid,
                             boolean likelyObd, boolean bondedSpp) {
            this.mac = mac;
            this.name = name;
            this.rssi = rssi;
            this.serviceUuid = serviceUuid;
            this.likelyObd = likelyObd;
            this.bondedSpp = bondedSpp;
        }
    }

    /* ==================== 经典蓝牙 RFCOMM SPP 实现 ==================== */
    final class RfcommTransport implements ElmTransport {
        private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
        private final BluetoothSocket sock;
        private final InputStream is;
        private final OutputStream os;
        private final String name;
        private volatile boolean needsRxDrain = false;

        private RfcommTransport(BluetoothSocket sock, String name) throws Exception {
            this.sock = sock;
            this.is = sock.getInputStream();
            this.os = sock.getOutputStream();
            this.name = name;
        }

        public static RfcommTransport connect(BluetoothDevice dev) {
            String n = safeName(dev);
            BluetoothSocket s = null;
            try {
                s = dev.createRfcommSocketToServiceRecord(SPP_UUID);
                s.connect();
                return new RfcommTransport(s, n + " (SPP)");
            } catch (Exception e1) {
                closeQuietly(s);
                BluetoothSocket s2 = null;
                try {
                    s2 = dev.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                    s2.connect();
                    return new RfcommTransport(s2, n + " (SPP)");
                } catch (Exception e2) {
                    closeQuietly(s2);
                    return null;
                }
            }
        }

        private static void closeQuietly(BluetoothSocket sock) {
            if (sock != null) {
                try {
                    sock.close();
                } catch (Exception ignored) {
                }
            }
        }

        private void drainLateResponse(long maxWaitMs) {
            long deadline = System.currentTimeMillis() + maxWaitMs;
            long stableSince = System.currentTimeMillis();
            byte[] drop = new byte[256];
            try {
                while (System.currentTimeMillis() < deadline) {
                    int avail = is.available();
                    if (avail > 0) {
                        int n = is.read(drop, 0, Math.min(avail, drop.length));
                        if (n > 0) {
                            for (int i = 0; i < n; i++) {
                                if (drop[i] == '>') return;
                            }
                            stableSince = System.currentTimeMillis();
                        }
                    } else {
                        if (System.currentTimeMillis() - stableSince >= 35) return;
                        Thread.sleep(10);
                    }
                }
            } catch (Exception ignored) {
            }
        }

        @Override
        public String send(String cmd, int timeoutMs) throws Exception {
            String safeCmd = ReadOnlyGuard.assertReadOnly(cmd);
            // 若上一条命令超时未等到 '>'，先排空迟到残留字节避免串包错配（对齐 BleTransport，OBD#2）
            if (needsRxDrain) {
                needsRxDrain = false;
                drainLateResponse(120);
            }
            while (is.available() > 0) is.read();
            os.write((safeCmd + "\r").getBytes(StandardCharsets.US_ASCII));
            os.flush();
            StringBuilder sb = new StringBuilder();
            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[256];
            boolean gotPrompt = false;
            while (System.currentTimeMillis() < deadline) {
                if (is.available() > 0) {
                    int n = is.read(buf);
                    if (n > 0) {
                        String chunk = new String(buf, 0, n, StandardCharsets.ISO_8859_1);
                        sb.append(chunk);
                        if (chunk.indexOf('>') >= 0) {
                            gotPrompt = true;
                            break;
                        }
                    }
                } else {
                    Thread.sleep(8);
                }
            }
            if (!gotPrompt) {
                needsRxDrain = true;
            }
            return sb.toString().replace(">", "").trim();
        }

        @Override
        public boolean isConnected() {
            return sock != null && sock.isConnected();
        }

        @Override
        public String label() {
            return name;
        }

        @Override
        public void close() {
            try {
                sock.close();
            } catch (Exception ignored) {
            }
        }
    }

    /* ==================== 低功耗蓝牙 BLE GATT 实现 ==================== */
    final class BleTransport implements ElmTransport {
        private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

        // 按主流程度排序的 BLE 透明串口 UUID 三元组: {service, notify, write}
        public static final String[][] KNOWN_UUIDS = new String[][]{
                // Vgate vLinker MC+ / FD+ / BM+ 标准 18F0 通道
                {"000018f0-0000-1000-8000-00805f9b34fb", "00002af0-0000-1000-8000-00805f9b34fb", "00002af1-0000-1000-8000-00805f9b34fb"},
                // 通用 ELM327 / Vgate BLE FFF0 通道
                {"0000fff0-0000-1000-8000-00805f9b34fb", "0000fff1-0000-1000-8000-00805f9b34fb", "0000fff2-0000-1000-8000-00805f9b34fb"},
                // Nordic UART Service (NUS)
                {"6e400001-b5a3-f393-e0a9-e50e24dcca9e", "6e400003-b5a3-f393-e0a9-e50e24dcca9e", "6e400002-b5a3-f393-e0a9-e50e24dcca9e"},
                // Microchip / ISSC 透传
                {"49535343-fe7d-4ae5-8fa9-9fafd205e455", "49535343-1e4d-4bd9-ba61-23c647249616", "49535343-8841-43f4-a8d4-ecbe34729bb3"},
                // STN / 通用单特征双向透传
                {"e7810a71-73ae-499d-8c15-faa9aef0c3f2", "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f", "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f"}
        };

        private final String name;
        private BluetoothGatt gatt;
        private BluetoothGattCharacteristic notifyChar;
        private BluetoothGattCharacteristic writeChar;
        private boolean writeWithResponse = false;
        private volatile boolean connected = false;
        private volatile boolean ready = false;
        private volatile boolean discoveryStarted = false;
        private volatile int writeChunkSize = 20;
        private volatile boolean needsRxDrain = false;

        private final Object rxLock = new Object();
        private final StringBuilder rxBuf = new StringBuilder();
        private volatile CountDownLatch rxLatch = null;
        private volatile CountDownLatch writeLatch = null;
        private final CountDownLatch readyLatch = new CountDownLatch(1);

        private BleTransport(String name) {
            this.name = name;
        }

        /** 扫描周围 BLE 适配器（按 OBD 匹配度与信号强度排序），供设置页扫码绑定。 */
        public static List<ScannedDevice> scanNearbyAdapters(BluetoothAdapter adapter, long scanMs) {
            Map<String, ScannedDevice> map = new LinkedHashMap<>();
            if (adapter == null || !adapter.isEnabled()) return Collections.emptyList();

            BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
            if (scanner != null) {
                ScanCallback cb = new ScanCallback() {
                    @Override
                    public void onScanResult(int callbackType, ScanResult result) {
                        if (result == null || result.getDevice() == null) return;
                        String mac = ConfigValidator.normalizeMac(result.getDevice().getAddress());
                        if (mac.isEmpty()) return;
                        String devName = safeName(result.getDevice());
                        ScanRecord rec = result.getScanRecord();
                        if ((devName.isEmpty() || devName.equals(mac)) && rec != null && rec.getDeviceName() != null) {
                            devName = rec.getDeviceName().trim();
                        }
                        String matchedUuid = extractKnownServiceUuid(rec);
                        boolean likely = isLikelyObd(devName, matchedUuid);
                        // 忽略无名且无已知 OBD UUID 的杂项广播，避免列表刷屏
                        if (devName.isEmpty() && !likely) return;
                        synchronized (map) {
                            ScannedDevice prev = map.get(mac);
                            if (prev == null || result.getRssi() > prev.rssi || (prev.serviceUuid.isEmpty() && !matchedUuid.isEmpty())) {
                                map.put(mac, new ScannedDevice(
                                        mac,
                                        devName.isEmpty() ? "(BLE OBD Device)" : devName,
                                        result.getRssi(),
                                        matchedUuid,
                                        likely,
                                        false
                                ));
                            }
                        }
                    }
                };
                try {
                    ScanSettings settings = new ScanSettings.Builder()
                            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                            .build();
                    scanner.startScan(null, settings, cb);
                    Thread.sleep(scanMs);
                } catch (Exception ignored) {
                } finally {
                    try {
                        scanner.stopScan(cb);
                    } catch (Exception ignored) {
                    }
                }
            }

            // 附带本机已配对的经典蓝牙 OBD 适配器（支持 SPP 双模用户）
            try {
                if (adapter.getBondedDevices() != null) {
                    for (BluetoothDevice d : adapter.getBondedDevices()) {
                        String mac = ConfigValidator.normalizeMac(d.getAddress());
                        String n = safeName(d);
                        if (!mac.isEmpty() && isLikelyObd(n, "") && !map.containsKey(mac)) {
                            map.put(mac, new ScannedDevice(mac, n, -50, "", true, true));
                        }
                    }
                }
            } catch (SecurityException ignored) {
            }

            List<ScannedDevice> list = new ArrayList<>(map.values());
            Collections.sort(list, (a, b) -> {
                if (a.likelyObd != b.likelyObd) return a.likelyObd ? -1 : 1;
                return Integer.compare(b.rssi, a.rssi);
            });
            return list;
        }

        private static String extractKnownServiceUuid(ScanRecord rec) {
            if (rec == null || rec.getServiceUuids() == null) return "";
            for (ParcelUuid pu : rec.getServiceUuids()) {
                if (pu == null || pu.getUuid() == null) continue;
                String u = pu.getUuid().toString().toLowerCase(Locale.US);
                for (String[] triplet : KNOWN_UUIDS) {
                    if (triplet[0].equals(u)) return u;
                }
            }
            return "";
        }

        public static boolean isLikelyObd(String name, String matchedUuid) {
            if (matchedUuid != null && !matchedUuid.isEmpty()) return true;
            if (name == null) return false;
            String low = name.toLowerCase(Locale.US);
            return low.contains("vlinker") || low.contains("vgate") || low.contains("obd")
                    || low.contains("elm327") || low.contains("ios-vlink")
                    || low.contains("obdlink") || low.contains("veepeak") || low.contains("carista");
        }

        public static BleTransport connect(Context ctx, BluetoothDevice dev) {
            String n = safeName(dev) + " (BLE)";
            BleTransport t = new BleTransport(n);
            BluetoothGattCallback cb = new BluetoothGattCallback() {
                private void startDiscoveryOnce(BluetoothGatt g) {
                    if (!t.discoveryStarted) {
                        t.discoveryStarted = true;
                        g.discoverServices();
                    }
                }

                @Override
                public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        t.connected = true;
                        // 优先协商更大 MTU（提升多 PID 批查与多帧 ISO-TP 吞吐），若底层不支持则立刻回退默认 20B
                        boolean mtuRequested = false;
                        try {
                            mtuRequested = g.requestMtu(247);
                        } catch (Exception ignored) {
                        }
                        if (!mtuRequested) {
                            startDiscoveryOnce(g);
                        } else {
                            // 兜底：若极少数设备忽略 MTU 请求不触发回调，800ms 后自动发起服务发现
                            new Thread(() -> {
                                try {
                                    Thread.sleep(800);
                                } catch (InterruptedException ignored) {
                                }
                                if (t.connected && !t.discoveryStarted) {
                                    startDiscoveryOnce(g);
                                }
                            }, "BleMtuFallback").start();
                        }
                    } else {
                        t.connected = false;
                        t.ready = false;
                        t.readyLatch.countDown();
                        if (t.rxLatch != null) t.rxLatch.countDown();
                        if (t.writeLatch != null) t.writeLatch.countDown();
                    }
                }

                @Override
                public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
                    if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                        t.writeChunkSize = Math.max(20, Math.min(mtu - 3, 244));
                    }
                    startDiscoveryOnce(g);
                }

                @Override
                public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
                    CountDownLatch wl = t.writeLatch;
                    if (wl != null) wl.countDown();
                }

                @Override
                public void onServicesDiscovered(BluetoothGatt g, int status) {
                    if (status != BluetoothGatt.GATT_SUCCESS || !t.resolveChars(g)) {
                        t.readyLatch.countDown();
                        return;
                    }
                    g.setCharacteristicNotification(t.notifyChar, true);
                    BluetoothGattDescriptor desc = t.notifyChar.getDescriptor(CCCD_UUID);
                    if (desc != null) {
                        byte[] enableVal = (t.notifyChar.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                                ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
                        writeDescriptorCompat(g, desc, enableVal);
                    } else {
                        t.ready = true;
                        t.readyLatch.countDown();
                    }
                }

                @Override
                public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
                    t.ready = (status == BluetoothGatt.GATT_SUCCESS);
                    t.readyLatch.countDown();
                }

                @Override
                public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
                    t.onNotifyBytes(value);
                }

                @Override
                @SuppressWarnings("deprecation")
                public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
                    if (Build.VERSION.SDK_INT < 33) {
                        t.onNotifyBytes(c.getValue());
                    }
                }
            };

            try {
                t.gatt = dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE);
                if (t.gatt == null) return null;
                boolean ok = t.readyLatch.await(10, TimeUnit.SECONDS);
                if (ok && t.connected && t.ready) {
                    return t;
                }
                t.close();
                return null;
            } catch (Exception e) {
                t.close();
                return null;
            }
        }

        private boolean resolveChars(BluetoothGatt g) {
            for (String[] triplet : KNOWN_UUIDS) {
                BluetoothGattService svc = g.getService(UUID.fromString(triplet[0]));
                if (svc == null) continue;
                BluetoothGattCharacteristic n = svc.getCharacteristic(UUID.fromString(triplet[1]));
                BluetoothGattCharacteristic w = svc.getCharacteristic(UUID.fromString(triplet[2]));
                if (n != null && w != null) {
                    notifyChar = n;
                    writeChar = w;
                    writeWithResponse = (w.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0;
                    return true;
                }
            }
            // 动态兜底：任意非系统服务内的 notify/indicate + write 特征对
            for (BluetoothGattService svc : g.getServices()) {
                String su = svc.getUuid().toString().toLowerCase(Locale.US);
                if (su.startsWith("00001800") || su.startsWith("00001801")
                        || su.startsWith("0000180a") || su.startsWith("0000180f")) {
                    continue;
                }
                BluetoothGattCharacteristic n = null, w = null;
                for (BluetoothGattCharacteristic c : svc.getCharacteristics()) {
                    int p = c.getProperties();
                    if (n == null && (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) {
                        n = c;
                    }
                    if (w == null && (p & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) {
                        w = c;
                    }
                }
                if (n != null && w != null) {
                    notifyChar = n;
                    writeChar = w;
                    writeWithResponse = (w.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0;
                    return true;
                }
            }
            return false;
        }

        private void onNotifyBytes(byte[] value) {
            if (value == null || value.length == 0) return;
            String chunk = new String(value, StandardCharsets.ISO_8859_1);
            synchronized (rxLock) {
                rxBuf.append(chunk);
                if (rxBuf.indexOf(">") >= 0 && rxLatch != null) {
                    rxLatch.countDown();
                }
            }
        }

        @Override
        public String send(String cmd, int timeoutMs) throws Exception {
            String safeCmd = ReadOnlyGuard.assertReadOnly(cmd);
            if (!connected || gatt == null || writeChar == null) {
                throw new IllegalStateException("BLE disconnected");
            }
            // 若上一条命令因超时未等到 '>'，短暂排空晚到残留字节，防止串包错配到当前命令
            if (needsRxDrain) {
                needsRxDrain = false;
                drainLateResponse(120);
            }
            CountDownLatch latch = new CountDownLatch(1);
            synchronized (rxLock) {
                rxBuf.setLength(0);
                rxLatch = latch;
            }
            byte[] payload = (safeCmd + "\r").getBytes(StandardCharsets.US_ASCII);
            int writeType = writeWithResponse
                    ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            int step = Math.max(20, writeChunkSize);
            for (int off = 0; off < payload.length; off += step) {
                int len = Math.min(step, payload.length - off);
                byte[] chunk = new byte[len];
                System.arraycopy(payload, off, chunk, 0, len);
                boolean hasMore = (off + step < payload.length);
                CountDownLatch wl = (writeWithResponse && hasMore) ? new CountDownLatch(1) : null;
                writeLatch = wl;
                writeCharacteristicCompat(gatt, writeChar, chunk, writeType);
                if (wl != null) {
                    wl.await(300, TimeUnit.MILLISECONDS);
                    writeLatch = null;
                } else if (hasMore) {
                    Thread.sleep(15);
                }
            }
            boolean gotPrompt = latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            synchronized (rxLock) {
                rxLatch = null;
                if (!gotPrompt) {
                    needsRxDrain = true;
                }
                return rxBuf.toString().replace(">", "").trim();
            }
        }

        private void drainLateResponse(long maxWaitMs) {
            long deadline = System.currentTimeMillis() + maxWaitMs;
            int prevLen = -1;
            long stableSince = System.currentTimeMillis();
            while (connected && System.currentTimeMillis() < deadline) {
                synchronized (rxLock) {
                    if (rxBuf.indexOf(">") >= 0) {
                        rxBuf.setLength(0);
                        return;
                    }
                    int curLen = rxBuf.length();
                    if (curLen != prevLen) {
                        prevLen = curLen;
                        stableSince = System.currentTimeMillis();
                    } else if (System.currentTimeMillis() - stableSince >= 35) {
                        rxBuf.setLength(0);
                        return;
                    }
                }
                try {
                    Thread.sleep(15);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            synchronized (rxLock) {
                rxBuf.setLength(0);
            }
        }

        @SuppressWarnings("deprecation")
        private static void writeDescriptorCompat(BluetoothGatt g, BluetoothGattDescriptor desc, byte[] val) {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(desc, val);
            } else {
                desc.setValue(val);
                g.writeDescriptor(desc);
            }
        }

        @SuppressWarnings("deprecation")
        private static void writeCharacteristicCompat(
                BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] chunk, int writeType) {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(ch, chunk, writeType);
            } else {
                ch.setWriteType(writeType);
                ch.setValue(chunk);
                g.writeCharacteristic(ch);
            }
        }

        @Override
        public boolean isConnected() {
            return connected && ready;
        }

        @Override
        public String label() {
            return name;
        }

        @Override
        public void close() {
            boolean wasConnected = connected;
            connected = false;
            ready = false;
            if (rxLatch != null) rxLatch.countDown();
            if (writeLatch != null) writeLatch.countDown();
            if (gatt != null) {
                try {
                    gatt.disconnect();
                    if (wasConnected) Thread.sleep(60);
                } catch (Exception ignored) {
                }
                try {
                    gatt.close();
                } catch (Exception ignored) {
                }
                gatt = null;
            }
        }
    }

    static String safeName(BluetoothDevice dev) {
        if (dev == null) return "";
        try {
            if (dev.getName() != null && !dev.getName().trim().isEmpty()) {
                return dev.getName().trim();
            }
        } catch (SecurityException ignored) {
        }
        return dev.getAddress() != null ? dev.getAddress() : "";
    }
}
